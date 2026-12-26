package share

import (
	"context"
	"encoding/json/v2"
	"errors"
	"log/slog"
	"maps"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"

	"github.com/Vorpilo/glide/internal/secure"
)

const (
	maxText     = 200_000 // bytes in one text
	maxFeed     = 2000    // items kept before the oldest finished ones go
	maxIncoming = 100     // unfinished files from the phone, most of them paused
	pairingTime = 3 * time.Minute
	awayTime    = 10 * time.Minute // how long a phone may be gone and come back
)

// Problem is an error whose words are meant for the person using Glide.
type Problem string

func (p Problem) Error() string { return string(p) }

// Settings are the choices the hub follows.
type Settings struct {
	SaveFolder  string `json:"saveFolder"`
	AskPIN      bool   `json:"askPin"`
	AskApproval bool   `json:"askApproval"`
}

// PhoneInfo describes the paired phone.
type PhoneInfo struct {
	Name   string `json:"name"`
	Online bool   `json:"online"`
}

// State is everything about the connection that the PC window shows.
type State struct {
	PIN      string     `json:"pin"`
	Phone    *PhoneInfo `json:"phone"`
	Asking   string     `json:"asking"` // name of a phone waiting for approval
	Settings Settings   `json:"settings"`
}

// Changes is what happened since the last call to Hub.Changes.
type Changes struct {
	State   *State `json:"state"`
	Items   []Item `json:"items"`
	Removed []ID   `json:"removed"`
}

// Hub holds the shared feed and the one phone that may use it.
type Hub struct {
	pcName  string
	changed func()
	work    sync.WaitGroup

	mu       sync.Mutex
	closed   bool
	settings Settings
	pairing  pairing
	phone    *client // connected and approved
	guest    *client // waiting for approval
	paired   *PhoneInfo
	oldKey   [secure.KeySize]byte // the used code, only good for the paired phone
	token    string               // lets the paired phone come back
	away     *time.Timer          // forgets the paired phone, nil while it is here
	items    []*Item
	incoming map[ID]*incoming
	outgoing map[ID]*outgoing

	stateChanged bool
	itemsChanged map[ID]struct{}
	itemsRemoved []ID
}

// NewHub returns a hub with a fresh pairing code. changed is called whenever
// Changes has something new. It must not block or call back into the hub.
func NewHub(pcName string, settings Settings, changed func()) *Hub {
	return &Hub{
		pcName:       pcName,
		changed:      changed,
		settings:     settings,
		pairing:      newPairing(),
		incoming:     make(map[ID]*incoming),
		outgoing:     make(map[ID]*outgoing),
		itemsChanged: make(map[ID]struct{}),
	}
}

// Key returns the pairing key that goes into the QR code.
func (h *Hub) Key() [secure.KeySize]byte {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.pairing.key
}

// State returns the current connection state.
func (h *Hub) State() State {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.state()
}

func (h *Hub) state() State {
	s := State{PIN: h.pairing.pin, Settings: h.settings}
	if h.paired != nil {
		s.Phone = &PhoneInfo{Name: h.paired.Name, Online: h.phone != nil}
	}
	if h.guest != nil {
		s.Asking = h.guest.name
	}
	return s
}

// Items returns the whole feed, oldest first.
func (h *Hub) Items() []Item {
	h.mu.Lock()
	defer h.mu.Unlock()
	items := make([]Item, len(h.items))
	for i, item := range h.items {
		items[i] = *item
	}
	return items
}

// Changes returns what is new since the last call.
func (h *Hub) Changes() Changes {
	h.mu.Lock()
	defer h.mu.Unlock()
	var c Changes
	if h.stateChanged {
		c.State = new(h.state())
	}
	for _, item := range h.items {
		if _, ok := h.itemsChanged[item.ID]; ok {
			c.Items = append(c.Items, *item)
		}
	}
	c.Removed = h.itemsRemoved
	h.stateChanged, h.itemsRemoved = false, nil
	clear(h.itemsChanged)
	return c
}

func (h *Hub) touchState() {
	h.stateChanged = true
	h.changed()
}

func (h *Hub) touch(item *Item) {
	h.itemsChanged[item.ID] = struct{}{}
	h.changed()
}

// update tells both the PC window and the phone about an item.
func (h *Hub) update(item *Item) {
	h.touch(item)
	if h.phone != nil {
		h.phone.say(itemMessage{Type: "item", Item: item})
	}
}

func (h *Hub) find(id ID) *Item {
	i := slices.IndexFunc(h.items, func(item *Item) bool { return item.ID == id })
	if i < 0 {
		return nil
	}
	return h.items[i]
}

func (h *Hub) add(item *Item) {
	item.Time = time.Now()
	item.offered = h.paired != nil
	h.items = append(h.items, item)
	if len(h.items) > maxFeed {
		if oldest := slices.IndexFunc(h.items, func(i *Item) bool { return !i.active() }); oldest >= 0 {
			h.remove(h.items[oldest])
		}
	}
	h.update(item)
}

func (h *Hub) remove(item *Item) {
	h.items = slices.DeleteFunc(h.items, func(i *Item) bool { return i == item })
	delete(h.itemsChanged, item.ID)
	h.itemsRemoved = append(h.itemsRemoved, item.ID)
	h.changed()
	if h.phone != nil {
		h.phone.say(idMessage{Type: "remove", ID: item.ID})
	}
}

// SendText adds a text from the PC to the feed.
func (h *Hub) SendText(text string) error {
	text, err := cleanText(text)
	if err != nil {
		return err
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	h.add(&Item{ID: NewID(), Kind: Text, From: PC, Status: Done, Text: text})
	return nil
}

// SendFiles offers files on the PC to the phone. Files that cannot be offered
// are named in the returned error, the others are added.
func (h *Hub) SendFiles(paths []string) error {
	var refused []error
	for _, path := range paths {
		item, err := offer(path)
		if err != nil {
			refused = append(refused, err)
			continue
		}
		h.mu.Lock()
		h.add(item)
		h.mu.Unlock()
	}
	return errors.Join(refused...)
}

func offer(path string) (*Item, error) {
	name := filepath.Base(path)
	info, err := os.Stat(path)
	switch {
	case err != nil:
		return nil, Problem(name + ": " + explain(err))
	case info.IsDir():
		return nil, Problem(name + " is a folder. Open it and pick the files inside.")
	case !info.Mode().IsRegular():
		return nil, Problem(name + " is not a normal file.")
	}
	return &Item{
		ID: NewID(), Kind: File, From: PC, Status: Ready,
		Name: name, Size: info.Size(), path: path, modified: info.ModTime(),
	}, nil
}

// Path returns where a file is on the PC, if it is there.
func (h *Hub) Path(id ID) (string, bool) {
	h.mu.Lock()
	defer h.mu.Unlock()
	item := h.find(id)
	if item == nil || item.path == "" {
		return "", false
	}
	return item.path, true
}

// Hold pauses a file on both sides until someone resumes it.
func (h *Hub) Hold(id ID) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if item := h.find(id); item != nil {
		h.hold(item)
	}
}

// Resume lets a held file go on from where it was.
func (h *Hub) Resume(id ID) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if item := h.find(id); item != nil {
		h.resume(item)
	}
}

// Stop cancels an unfinished file on both sides.
func (h *Hub) Stop(id ID) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if item := h.find(id); item != nil {
		h.stop(item)
	}
}

// Remove takes one item off the feed. Files on disk stay.
func (h *Hub) Remove(id ID) {
	h.mu.Lock()
	defer h.mu.Unlock()
	if item := h.find(id); item != nil {
		h.stop(item)
		if !item.active() {
			h.remove(item)
		}
	}
}

// Clear takes every finished item off the feed. Files on disk stay.
func (h *Hub) Clear() {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.clear()
}

func (h *Hub) clear() {
	for _, item := range slices.Clone(h.items) {
		if item.finished() {
			h.remove(item)
		}
	}
}

// Busy reports whether closing Glide now would cut off a file.
func (h *Hub) Busy() bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	return slices.ContainsFunc(h.items, func(i *Item) bool { return i.Status == Moving || i.Status == Held })
}

// Change replaces the settings.
func (h *Hub) Change(settings Settings) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.settings = settings
	h.touchState()
}

// Close says goodbye to the phone, drops unfinished files and waits for
// everything the hub started.
func (h *Hub) Close() {
	h.mu.Lock()
	h.closed = true
	h.forgetPhone("Glide was closed on the PC")
	h.mu.Unlock()
	h.work.Wait()
}

// Serve runs one connection from a phone until it ends. address is where the
// phone connects from.
func (h *Hub) Serve(ctx context.Context, link secure.Link, address string) error {
	h.mu.Lock()
	keys, closed := [][secure.KeySize]byte{h.pairing.key}, h.closed
	if h.paired != nil {
		keys = append(keys, h.oldKey)
	}
	if !closed {
		h.work.Add(1)
	}
	h.mu.Unlock()
	if closed {
		return errors.New("Glide is closing")
	}
	defer h.work.Done()

	ctx, end := context.WithCancelCause(ctx)
	defer end(nil)
	late := time.AfterFunc(pairingTime, func() { end(errors.New("pairing took too long")) })
	defer late.Stop()

	channel, err := secure.Accept(ctx, link, keys...)
	if err != nil {
		return err
	}
	c := &client{channel: channel, address: address, outbox: outbox{wake: make(chan struct{}, 1)}}
	defer h.left(c)

	var helpers sync.WaitGroup
	defer helpers.Wait()
	defer end(nil)
	helpers.Go(func() { end(c.write(ctx)) })

	for {
		message, err := channel.Receive(ctx)
		if err != nil {
			return errors.Join(err, context.Cause(ctx))
		}
		if err := h.receive(ctx, &helpers, c, message); err != nil {
			return err
		}
		h.mu.Lock()
		if c.phase == connected {
			late.Stop()
		}
		h.mu.Unlock()
	}
}

func (h *Hub) receive(ctx context.Context, helpers *sync.WaitGroup, c *client, message []byte) error {
	if len(message) == 0 {
		return errProtocol
	}
	switch message[0] {
	case frameData:
		return h.store(c, message)
	case frameJSON:
		var m fromPhone
		if err := json.Unmarshal(message[1:], &m); err != nil {
			return errors.Join(errProtocol, err)
		}
		return h.handle(ctx, helpers, c, &m)
	}
	return errProtocol
}

func (h *Hub) handle(ctx context.Context, helpers *sync.WaitGroup, c *client, m *fromPhone) error {
	if m.Type == "send" {
		return h.accept(c, m)
	}
	h.mu.Lock()
	defer h.mu.Unlock()
	switch {
	case c.phase == leaving:
		return nil
	case c.phase != connected && !h.welcome(c, m):
		c.leave(stateEnded)
		return nil
	case m.Type == "ping":
		c.say(plainMessage{Type: "pong"})
		return nil
	case m.Type == "hello" && c.phase == greeting:
		h.hello(c, m)
		return nil
	case m.Type == "pin" && c.phase == typingPIN:
		h.checkPIN(c, m.PIN)
		return nil
	case c.phase != connected:
		return errProtocol
	}

	switch m.Type {
	case "text":
		return h.textFromPhone(c, m)
	case "clear":
		h.clear()
		return nil
	case "bye":
		h.forgetPhone("The phone disconnected")
		return nil
	}
	item := h.find(m.ID)
	if item == nil {
		// The PC removed it while this message was on its way.
		c.say(idMessage{Type: "remove", ID: m.ID})
		return nil
	}
	switch m.Type {
	case "fetch":
		return h.fetch(ctx, helpers, c, item, m.Offset)
	case "got":
		h.got(item, m.Offset)
	case "saved":
		h.saved(item)
	case "hold":
		h.hold(item)
	case "resume":
		h.resume(item)
	case "stop":
		h.stop(item)
	case "remove":
		if !item.active() {
			h.remove(item)
		}
	default:
		return errProtocol
	}
	return nil
}

func (h *Hub) textFromPhone(c *client, m *fromPhone) error {
	if known := h.find(m.ID); known != nil {
		// Sent again after a reconnect. Show the phone that it arrived.
		c.say(itemMessage{Type: "item", Item: known})
		return nil
	}
	text, err := cleanText(m.Text)
	if err != nil {
		return errors.Join(errProtocol, err)
	}
	h.add(&Item{ID: m.ID, Kind: Text, From: Phone, Status: Done, Text: text})
	return nil
}

// cleanText keeps a text as typed apart from line endings and invisible
// control characters.
func cleanText(text string) (string, error) {
	text = strings.ToValidUTF8(strings.ReplaceAll(text, "\r\n", "\n"), "")
	text = strings.Map(func(r rune) rune {
		if unicode.IsControl(r) && r != '\n' && r != '\t' {
			return -1
		}
		return r
	}, text)
	switch {
	case strings.TrimSpace(text) == "":
		return "", Problem("There is no text to send.")
	case len(text) > maxText:
		return "", Problem("This text is too long. Send it as a file instead.")
	}
	return text, nil
}

// left cleans up after a connection ends. The phone may come back, so files on
// their way are only paused.
func (h *Hub) left(c *client) {
	h.mu.Lock()
	defer h.mu.Unlock()
	c.phase = leaving
	if h.guest == c {
		h.guest = nil
		h.touchState()
	}
	if h.phone != c {
		return
	}
	h.phone = nil
	h.pause()
	h.away = time.AfterFunc(awayTime, h.giveUp)
	h.touchState()
}

// giveUp forgets a phone that stayed away too long.
func (h *Hub) giveUp() {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.phone == nil && h.paired != nil {
		h.away, h.paired, h.token = nil, nil, ""
		h.dropUnfinished("The phone did not come back")
		h.touchState()
	}
}

// pause marks everything that was moving as waiting for the phone.
func (h *Hub) pause() {
	for in := range maps.Values(h.incoming) {
		if in.item.Status == Moving {
			in.item.Status = Paused
			h.touch(in.item)
		}
	}
	for out := range maps.Values(h.outgoing) {
		out.stop()
		out.item.Status = Paused
		h.touch(out.item)
	}
	clear(h.outgoing)
}

func logError(doing string, err error) {
	if err != nil {
		slog.Error(doing, "error", err)
	}
}
