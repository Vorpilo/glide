package main

import (
	"context"
	"encoding/base64"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"reflect"
	"slices"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"github.com/boombuler/barcode/qr"
	"github.com/wailsapp/wails/v3/pkg/application"

	"github.com/Vorpilo/glide/internal/config"
	"github.com/Vorpilo/glide/internal/lan"
	"github.com/Vorpilo/glide/internal/share"
	"github.com/Vorpilo/glide/web"
)

const (
	refreshEvery = 80 * time.Millisecond // at most, while files move
	networkEvery = 3 * time.Second
	goodbyeTime  = 3 * time.Second

	sourceCode = "https://github.com/Vorpilo/glide"
)

// Glide is what the PC window can ask for.
type Glide struct {
	folder  string
	page    http.Handler
	hub     *share.Hub
	server  *lan.Server
	host    string // fixed address to show, empty to follow the network
	news    chan struct{}
	leaving atomic.Bool

	app    *application.App
	window *application.WebviewWindow

	mu     sync.Mutex
	chosen string // address picked by hand
	link   Link
}

// Link is how a phone finds this PC.
type Link struct {
	Address string        `json:"address"` // without the secret key
	Code    Code          `json:"code"`
	Chosen  string        `json:"chosen"`
	Options []lan.Address `json:"options"`
}

// Code is a QR code as an SVG path on a grid of size by size.
type Code struct {
	Size int    `json:"size"`
	Path string `json:"path"`
}

// Start is everything the window needs when it opens.
type Start struct {
	State share.State  `json:"state"`
	Items []share.Item `json:"items"`
	Link  Link         `json:"link"`
}

func newGlide(folder string, page http.Handler) (*Glide, error) {
	settings, err := config.Load(folder)
	if err != nil {
		if settings.SaveFolder == "" {
			return nil, err
		}
		slog.Warn("using the default settings", "error", err)
	}
	pcName, err := os.Hostname()
	if err != nil {
		return nil, err
	}

	g := &Glide{folder: folder, page: page, news: make(chan struct{}, 1)}
	g.hub = share.NewHub(pcName, settings, g.changed)
	return g, nil
}

// withRuntime adds the script that connects the window to this program.
func withRuntime(page http.Handler) http.Handler {
	runtime := application.BundledAssetFileServer(web.Files)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if strings.HasPrefix(r.URL.Path, "/wails/") {
			runtime.ServeHTTP(w, r)
			return
		}
		page.ServeHTTP(w, r)
	})
}

// ServiceStartup runs the phone server and keeps the window up to date. By now
// it is certain that no other Glide is running.
func (g *Glide) ServiceStartup(ctx context.Context, _ application.ServiceOptions) error {
	if err := share.SweepParts(g.hub.State().Settings.SaveFolder); err != nil {
		slog.Warn("could not clean up old parts", "error", err)
	}

	// GLIDE_LISTEN=127.0.0.1:0 keeps Glide off the network, for testing.
	listen := os.Getenv("GLIDE_LISTEN")
	if listen == "" {
		listen = net.JoinHostPort("", strconv.Itoa(lan.DefaultPort))
	}
	var err error
	if g.host, _, err = net.SplitHostPort(listen); err != nil {
		return fmt.Errorf("read GLIDE_LISTEN: %w", err)
	}
	if g.server, err = lan.Listen(listen, g.page, g.hub.Serve); err != nil {
		return err
	}
	go func() {
		if err := g.server.Run(); err != nil {
			slog.Error("the phone server stopped", "error", err)
		}
	}()
	g.refreshLink()
	go g.follow(ctx)
	return nil
}

// ServiceShutdown says goodbye to the phone and drops unfinished files.
func (g *Glide) ServiceShutdown() error {
	cut := time.AfterFunc(goodbyeTime, func() { g.server.Close() })
	defer cut.Stop()
	g.hub.Close()
	return g.server.Close()
}

func (g *Glide) changed() {
	select {
	case g.news <- struct{}{}:
	default:
	}
}

func (g *Glide) follow(ctx context.Context) {
	network := time.NewTicker(networkEvery)
	defer network.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-network.C:
			g.refreshLink()
		case <-g.news:
			changes := g.hub.Changes()
			if changes.State != nil {
				g.refreshLink()
				if changes.State.Asking != "" && !g.window.IsFocused() {
					g.window.Flash(true)
				}
			}
			g.app.Event.Emit("changes", changes)
			time.Sleep(refreshEvery)
		}
	}
}

// refreshLink rebuilds the QR code when the network or the key changed.
func (g *Glide) refreshLink() {
	options := []lan.Address{{IP: g.host}}
	if g.host == "" {
		var err error
		if options, err = lan.Addresses(); err != nil {
			slog.Error("could not read the network", "error", err)
		}
	}

	g.mu.Lock()
	defer g.mu.Unlock()
	link := Link{Options: options}
	if len(options) > 0 {
		link.Chosen = options[0].IP
		if slices.ContainsFunc(options, func(a lan.Address) bool { return a.IP == g.chosen }) {
			link.Chosen = g.chosen
		}
		link.Address = "http://" + net.JoinHostPort(link.Chosen, strconv.Itoa(g.server.Port()))
		key := g.hub.Key()
		code, err := drawCode(link.Address + "/#" + base64.RawURLEncoding.EncodeToString(key[:]))
		if err != nil {
			slog.Error("could not draw the QR code", "error", err)
		}
		link.Code = code
	}
	if !reflect.DeepEqual(link, g.link) {
		g.link = link
		if g.app != nil {
			g.app.Event.Emit("link", link)
		}
	}
}

func drawCode(content string) (Code, error) {
	// A code on a screen is clean. The lowest correction gives the largest
	// squares, which a phone can read from further away.
	image, err := qr.Encode(content, qr.L, qr.Auto)
	if err != nil {
		return Code{}, err
	}
	size := image.Bounds().Dx()
	dark := func(x, y int) bool {
		level, _, _, _ := image.At(x, y).RGBA()
		return level == 0
	}
	var path strings.Builder
	for y := range size {
		for x := 0; x < size; x++ {
			from := x
			for x < size && dark(x, y) {
				x++
			}
			if x > from {
				fmt.Fprintf(&path, "M%d %dh%dv1h-%dz", from, y, x-from, x-from)
			}
		}
	}
	return Code{Size: size, Path: path.String()}, nil
}

func (g *Glide) show() {
	g.window.UnMinimise()
	g.window.Show()
	g.window.Focus()
}

func (g *Glide) dropped(event *application.WindowEvent) {
	if err := g.hub.SendFiles(event.Context().DroppedFiles()); err != nil {
		g.app.Event.Emit("problem", err.Error())
	}
}

// closing asks first when a file would be cut off.
func (g *Glide) closing(event *application.WindowEvent) {
	if g.hub.Busy() && !g.leaving.Load() {
		event.Cancel()
		g.app.Event.Emit("closing")
	}
}

// Open returns what the window shows first.
func (g *Glide) Open() Start {
	g.mu.Lock()
	defer g.mu.Unlock()
	return Start{State: g.hub.State(), Items: g.hub.Items(), Link: g.link}
}

// Quit closes Glide even while files are moving.
func (g *Glide) Quit() {
	g.leaving.Store(true)
	g.app.Quit()
}

// ChooseAddress shows the QR code for another network of this PC.
func (g *Glide) ChooseAddress(ip string) {
	g.mu.Lock()
	g.chosen = ip
	g.mu.Unlock()
	g.refreshLink()
}

// Allow lets the waiting phone in.
func (g *Glide) Allow() { g.hub.Allow() }

// Deny turns the waiting phone away.
func (g *Glide) Deny() { g.hub.Deny() }

// NewCode disconnects the phone and makes a new QR code and PIN.
func (g *Glide) NewCode() { g.hub.NewCode() }

// SendText sends a text to the phone.
func (g *Glide) SendText(text string) error { return g.hub.SendText(text) }

// PickFiles lets the user pick files for the phone.
func (g *Glide) PickFiles() error {
	paths, err := g.app.Dialog.OpenFile().SetTitle("Send files to the phone").AttachToWindow(g.window).PromptForMultipleSelection()
	if err != nil {
		return err
	}
	return g.hub.SendFiles(paths)
}

// Hold pauses a file on both sides.
func (g *Glide) Hold(id share.ID) { g.hub.Hold(id) }

// Resume lets a paused file go on.
func (g *Glide) Resume(id share.ID) { g.hub.Resume(id) }

// Stop cancels a file that is on its way.
func (g *Glide) Stop(id share.ID) { g.hub.Stop(id) }

// Remove takes an item off the list. Files stay where they are.
func (g *Glide) Remove(id share.ID) { g.hub.Remove(id) }

// Clear takes every finished item off the list.
func (g *Glide) Clear() { g.hub.Clear() }

// ShowFile opens the folder of a file with the file selected.
func (g *Glide) ShowFile(id share.ID) error {
	path, err := g.existing(id)
	if err != nil {
		return err
	}
	return g.app.Env.OpenFileManager(path, true)
}

// OpenFile opens a file in its usual app.
func (g *Glide) OpenFile(id share.ID) error {
	path, err := g.existing(id)
	if err != nil {
		return err
	}
	return g.app.Browser.OpenFile(path)
}

func (g *Glide) existing(id share.ID) (string, error) {
	path, ok := g.hub.Path(id)
	if !ok {
		return "", share.Problem("This file is no longer in the list.")
	}
	if _, err := os.Stat(path); err != nil {
		return "", share.Problem("The file was moved or deleted.")
	}
	return path, nil
}

// OpenSaveFolder shows where files from the phone go.
func (g *Glide) OpenSaveFolder() error {
	folder := g.hub.State().Settings.SaveFolder
	if err := os.MkdirAll(folder, 0o755); err != nil {
		return err
	}
	return g.app.Env.OpenFileManager(folder, false)
}

// PickSaveFolder lets the user pick where files from the phone go.
func (g *Glide) PickSaveFolder() error {
	settings := g.hub.State().Settings
	folder, err := g.app.Dialog.OpenFile().SetTitle("Save files from the phone in").
		CanChooseDirectories(true).CanChooseFiles(false).AttachToWindow(g.window).PromptForSingleSelection()
	if err != nil || folder == "" {
		return err
	}
	settings.SaveFolder = filepath.Clean(folder)
	return g.change(settings)
}

// SetChecks turns the PIN and the approval question on or off.
func (g *Glide) SetChecks(askPIN, askApproval bool) error {
	settings := g.hub.State().Settings
	settings.AskPIN, settings.AskApproval = askPIN, askApproval
	return g.change(settings)
}

func (g *Glide) change(settings share.Settings) error {
	if err := config.Save(g.folder, settings); err != nil {
		return err
	}
	g.hub.Change(settings)
	return nil
}

// Copy puts a text on the Windows clipboard.
func (g *Glide) Copy(text string) error {
	if !g.app.Clipboard.SetText(text) {
		return errors.New("Windows did not allow copying. Try again.")
	}
	return nil
}

// OpenLink opens a web link in the browser. Texts come from the phone, so
// nothing but web addresses is opened.
func (g *Glide) OpenLink(link string) error {
	address, err := url.Parse(link)
	if err != nil || address.Host == "" || (address.Scheme != "https" && address.Scheme != "http") {
		return share.Problem("This is not a web link.")
	}
	return g.app.Browser.OpenURL(address.String())
}

// OpenSourceCode opens the project page.
func (g *Glide) OpenSourceCode() error { return g.app.Browser.OpenURL(sourceCode) }
