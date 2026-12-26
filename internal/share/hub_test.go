package share

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json/v2"
	"errors"
	"io/fs"
	"math/rand/v2"
	"os"
	"path/filepath"
	"strings"
	"syscall"
	"testing"
	"testing/synctest"
	"time"

	"github.com/Vorpilo/glide/internal/secure"
)

const testDevice = "0123456789abcdef0123456789abcdef"

func testHub(t *testing.T, settings Settings) *Hub {
	t.Helper()
	settings.SaveFolder = filepath.Join(t.TempDir(), "Glide")
	h := NewHub("Test PC", settings, func() {})
	t.Cleanup(h.Close)
	return h
}

// heard is any message from the PC.
type heard struct {
	Type   string `json:"type"`
	State  string `json:"state"`
	Token  string `json:"token"`
	Left   int    `json:"left"`
	Item   Item   `json:"item"`
	ID     ID     `json:"id"`
	Offset int64  `json:"offset"`
	data   []byte
}

// testPhone plays the phone page.
type testPhone struct {
	t       *testing.T
	channel *secure.Channel
	inbox   chan heard
	hangUp  func()
	key     [secure.KeySize]byte
	ended   chan struct{}
}

func dial(t *testing.T, h *Hub, address string) *testPhone {
	t.Helper()
	return dialWith(t, h, address, h.Key())
}

func dialWith(t *testing.T, h *Hub, address string, key [secure.KeySize]byte) *testPhone {
	t.Helper()
	pcLink, phoneLink, closeLinks := secure.Pipe()
	p := &testPhone{t: t, key: key, inbox: make(chan heard, 10_000), hangUp: closeLinks, ended: make(chan struct{})}
	t.Cleanup(closeLinks)
	go func() {
		defer close(p.ended)
		defer closeLinks()
		h.Serve(context.Background(), pcLink, address)
	}()
	channel, err := secure.Dial(t.Context(), phoneLink, key, secure.App)
	if err != nil {
		t.Fatalf("dial: %v", err)
	}
	p.channel = channel
	go func() {
		defer close(p.inbox)
		for {
			message, err := channel.Receive(context.Background())
			if err != nil {
				return
			}
			var m heard
			if message[0] == frameData {
				id, offset, chunk, err := parseData(message)
				if err != nil {
					t.Errorf("bad data frame: %v", err)
				}
				m = heard{Type: "data", ID: id, Offset: offset, data: chunk}
			} else if err := json.Unmarshal(message[1:], &m); err != nil {
				t.Errorf("bad message %s: %v", message[1:], err)
			}
			p.inbox <- m
		}
	}()
	return p
}

func (p *testPhone) say(m fromPhone) {
	p.t.Helper()
	body, err := json.Marshal(m)
	if err != nil {
		p.t.Fatal(err)
	}
	if err := p.channel.Send(p.t.Context(), append([]byte{frameJSON}, body...)); err != nil {
		p.t.Logf("say %s: %v", m.Type, err)
	}
}

func (p *testPhone) hello(device, token string) {
	p.t.Helper()
	p.say(fromPhone{Type: "hello", Version: protocolVersion, Device: device, Name: "Pixel", Token: token})
}

// expect skips messages until one fits.
func (p *testPhone) expect(what string, fits func(heard) bool) heard {
	p.t.Helper()
	timeout := time.After(10 * time.Second)
	for {
		select {
		case m, ok := <-p.inbox:
			if !ok {
				p.t.Fatalf("connection ended while waiting for %s", what)
			}
			if fits(m) {
				return m
			}
		case <-timeout:
			p.t.Fatalf("no %s", what)
		}
	}
}

func (p *testPhone) state(want string) heard {
	p.t.Helper()
	m := p.expect("state "+want, func(m heard) bool { return m.Type == "state" })
	if m.State != want {
		p.t.Fatalf("state is %q, want %q", m.State, want)
	}
	return m
}

func (p *testPhone) item(id ID, want Status) Item {
	p.t.Helper()
	return p.expect(string(want)+" item", func(m heard) bool {
		return m.Type == "item" && m.Item.ID == id && m.Item.Status == want
	}).Item
}

func (p *testPhone) next(id ID) int64 {
	p.t.Helper()
	return p.expect("next", func(m heard) bool { return m.Type == "next" && m.ID == id }).Offset
}

func (p *testPhone) upload(id ID, content []byte, from, to int64) {
	p.t.Helper()
	for offset := from; offset < to; {
		n := min(chunkSize, to-offset)
		frame := dataFrame(id)
		binary.BigEndian.PutUint64(frame[17:], uint64(offset))
		copy(frame[dataHeader:], content[offset:offset+n])
		if err := p.channel.Send(p.t.Context(), frame[:dataHeader+n]); err != nil {
			p.t.Fatalf("upload: %v", err)
		}
		offset += n
	}
}

func connect(t *testing.T, h *Hub) (*testPhone, string) {
	t.Helper()
	p := dial(t, h, "10.0.0.2")
	p.hello(testDevice, "")
	return p, p.state(stateReady).Token
}

func randomBytes(size int) []byte {
	content := make([]byte, size)
	rand.NewChaCha8([32]byte{7}).Read(content)
	return content
}

func TestPairingNeedsPINThenApproval(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{AskPIN: true, AskApproval: true})
		p := dial(t, h, "10.0.0.2")
		p.hello(testDevice, "")
		p.state(statePIN)
		p.say(fromPhone{Type: "pin", PIN: "nope"})
		if left := p.state(statePIN).Left; left != 4 {
			t.Fatalf("%d tries left, want 4", left)
		}
		p.say(fromPhone{Type: "pin", PIN: h.State().PIN})
		p.state(stateWait)
		if h.State().Asking != "Pixel" || h.State().Phone != nil {
			t.Fatalf("PC shows %+v", h.State())
		}
		h.Allow()
		p.state(stateReady)
		if phone := h.State().Phone; phone == nil || !phone.Online {
			t.Fatalf("PC shows %+v", h.State())
		}
	})
}

func TestNothingWorksBeforeApproval(t *testing.T) {
	for _, m := range []fromPhone{
		{Type: "text", ID: NewID(), Text: "hi"},
		{Type: "send", ID: NewID(), Name: "a.txt", Size: 1},
		{Type: "fetch"},
		{Type: "remove"},
		{Type: "hello", Version: 1, Device: testDevice},
	} {
		t.Run(m.Type, func(t *testing.T) {
			synctest.Test(t, func(t *testing.T) {
				h := testHub(t, Settings{AskPIN: true, AskApproval: true})
				if err := h.SendText("private"); err != nil {
					t.Fatal(err)
				}
				p := dial(t, h, "10.0.0.2")
				p.hello(testDevice, "")
				p.state(statePIN)
				p.say(m)
				<-p.ended
				for m := range p.inbox {
					t.Errorf("an unpaired phone was told %+v", m)
				}
				if len(h.Items()) != 1 {
					t.Error("an unpaired phone changed the feed")
				}
			})
		})
	}
}

func TestWrongPINsBlockTheDevice(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{AskPIN: true})
		p := dial(t, h, "10.0.0.2")
		p.hello(testDevice, "")
		p.state(statePIN)
		for range pinTries - 1 {
			p.say(fromPhone{Type: "pin", PIN: "x"})
			p.state(statePIN)
		}
		p.say(fromPhone{Type: "pin", PIN: "x"})
		p.state(stateDenied)

		again := dial(t, h, "10.0.0.2")
		again.hello(strings.Repeat("f", 32), "")
		again.state(stateDenied)

		h.NewCode()
		welcome := dial(t, h, "10.0.0.2")
		welcome.hello(testDevice, "")
		welcome.state(statePIN)
	})
}

func TestGuessingFromManyDevicesReplacesTheCode(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{AskPIN: true})
		key := h.Key()
		for i := range allPINTries {
			p := dial(t, h, "10.0.0."+string(rune('a'+i)))
			p.hello(strings.Repeat(string(rune('a'+i)), 32), "")
			p.state(statePIN)
			p.say(fromPhone{Type: "pin", PIN: "x"})
			p.expect("answer", func(m heard) bool { return m.Type == "state" })
			p.hangUp()
			<-p.ended
		}
		if h.Key() == key {
			t.Fatal("the code was not replaced")
		}
	})
}

func TestDenyKeepsThePhoneOut(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{AskApproval: true})
		p := dial(t, h, "10.0.0.2")
		p.hello(testDevice, "")
		p.state(stateWait)
		h.Deny()
		p.state(stateDenied)
		again := dial(t, h, "10.0.0.3")
		again.hello(testDevice, "")
		again.state(stateDenied)
	})
}

func TestSecondPhoneIsTurnedAway(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		connect(t, h)
		other := dial(t, h, "10.0.0.3")
		other.hello(strings.Repeat("a", 32), "made-up token")
		other.state(stateBusy)
	})
}

func TestTextArrivesOnce(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		id := NewID()
		for range 2 {
			p.say(fromPhone{Type: "text", ID: id, Text: "வணக்கம்\r\n<b>hi</b>\a"})
			p.item(id, Done)
		}
		if items := h.Items(); len(items) != 1 || items[0].Text != "வணக்கம்\n<b>hi</b>" {
			t.Fatalf("feed is %+v", items)
		}
		if err := h.SendText("from the PC"); err != nil {
			t.Fatal(err)
		}
		p.expect("PC text", func(m heard) bool { return m.Item.Text == "from the PC" })
	})
}

func TestFilesFromThePhone(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		content := randomBytes(3<<20 + 17)
		for _, want := range []string{"a.jpg", "a (2).jpg", "a (3).jpg"} {
			id := NewID()
			p.say(fromPhone{Type: "send", ID: id, Name: "../a.jpg", Size: int64(len(content))})
			p.upload(id, content, p.next(id), int64(len(content)))
			p.item(id, Done)
			path, _ := h.Path(id)
			got, err := os.ReadFile(path)
			if err != nil || !bytes.Equal(got, content) {
				t.Fatalf("%s: %d bytes, %v", path, len(got), err)
			}
			if filepath.Base(path) != want || filepath.Base(filepath.Dir(path)) != "Photos" {
				t.Fatalf("saved as %s, want Photos/%s", path, want)
			}
		}
		empty := NewID()
		p.say(fromPhone{Type: "send", ID: empty, Name: "empty.txt"})
		p.item(empty, Done)
	})
}

func TestUploadCarriesOnAfterReconnect(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{AskPIN: false})
		p, token := connect(t, h)
		content, id := randomBytes(5<<20), NewID()
		size := int64(len(content))
		p.say(fromPhone{Type: "send", ID: id, Name: "film.mp4", Size: size})
		p.upload(id, content, p.next(id), 2<<20)
		p.hangUp()
		<-p.ended
		if got := h.Items()[0]; got.Status != Paused {
			t.Fatalf("after the drop the file is %s", got.Status)
		}

		time.Sleep(awayTime - time.Second)
		p = dialWith(t, h, "10.0.0.9", p.key)
		p.hello(testDevice, token)
		p.state(stateReady)
		p.say(fromPhone{Type: "send", ID: id, Name: "film.mp4", Size: size})
		from := p.next(id)
		if from != 2<<20 {
			t.Fatalf("resumes at %d", from)
		}
		p.upload(id, content, from-1000, size) // repeats a little on purpose
		p.item(id, Done)
		path, _ := h.Path(id)
		if got, err := os.ReadFile(path); err != nil || !bytes.Equal(got, content) {
			t.Fatalf("resumed file differs: %d bytes, %v", len(got), err)
		}
	})
}

func TestStoppedUploadLeavesNothingBehind(t *testing.T) {
	h := testHub(t, Settings{})
	folder := h.State().Settings.SaveFolder
	p, _ := connect(t, h)
	content, id := randomBytes(1<<20), NewID()
	p.say(fromPhone{Type: "send", ID: id, Name: "a.zip", Size: int64(len(content))})
	p.upload(id, content, p.next(id), 512<<10)
	h.Stop(id)
	p.item(id, Stopped)
	p.upload(id, content, 512<<10, int64(len(content))) // already on its way
	h.Close()
	err := filepath.WalkDir(folder, func(path string, entry fs.DirEntry, err error) error {
		if err == nil && !entry.IsDir() {
			t.Errorf("%s was left behind", path)
		}
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
}

func TestStoppingWhileTheLastChunkIsWritten(t *testing.T) {
	h := testHub(t, Settings{})
	p, _ := connect(t, h)
	id := NewID()
	p.say(fromPhone{Type: "send", ID: id, Name: "a.zip", Size: chunkSize})
	p.next(id)

	h.mu.Lock()
	in := h.incoming[id]
	h.mu.Unlock()
	in.mu.Lock() // hold the disk write back
	p.upload(id, make([]byte, chunkSize), 0, chunkSize)
	time.Sleep(50 * time.Millisecond)
	h.Stop(id)
	in.mu.Unlock()
	p.item(id, Stopped)

	h.Close()
	if item := h.Items()[0]; item.Status != Stopped || item.Done != 0 || item.path != "" {
		t.Fatalf("a stopped file is %+v", item)
	}
}

func TestPhoneHearsAboutFailedSaves(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		blocked := filepath.Join(t.TempDir(), "file")
		if err := os.WriteFile(blocked, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		h.Change(Settings{SaveFolder: blocked})
		p, _ := connect(t, h)
		id := NewID()
		p.say(fromPhone{Type: "send", ID: id, Name: "a.jpg", Size: 10})
		if p.item(id, Failed).Error == "" {
			t.Fatal("no reason was given")
		}
		huge := NewID()
		h.Change(Settings{SaveFolder: t.TempDir()})
		p.say(fromPhone{Type: "send", ID: huge, Name: "a.jpg", Size: 1 << 60})
		if reason := p.item(huge, Failed).Error; reason != explain(errNoSpace) {
			t.Fatalf("reason is %q", reason)
		}
	})
}

func TestUploadBeyondItsSizeFails(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		id := NewID()
		p.say(fromPhone{Type: "send", ID: id, Name: "a.jpg", Size: 10})
		p.upload(id, make([]byte, 11), p.next(id), 11)
		p.item(id, Failed)
	})
}

func offerFile(t *testing.T, h *Hub, content []byte) (ID, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "report.pdf")
	if err := os.WriteFile(path, content, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := h.SendFiles([]string{path}); err != nil {
		t.Fatal(err)
	}
	items := h.Items()
	return items[len(items)-1].ID, path
}

func (p *testPhone) download(id ID, got []byte, until int) []byte {
	p.t.Helper()
	p.say(fromPhone{Type: "fetch", ID: id, Offset: int64(len(got))})
	for len(got) < until {
		m := p.expect("data", func(m heard) bool { return m.Type == "data" && m.ID == id })
		if m.Offset != int64(len(got)) {
			p.t.Fatalf("data at %d, want %d", m.Offset, len(got))
		}
		got = append(got, m.data...)
		p.say(fromPhone{Type: "got", ID: id, Offset: int64(len(got))})
	}
	return got
}

func TestFilesToThePhone(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		content := randomBytes(9<<20 + 5)
		id, _ := offerFile(t, h, content)
		p, token := connect(t, h)
		p.item(id, Ready)

		got := p.download(id, nil, 3<<20)
		p.hangUp()
		<-p.ended
		p = dialWith(t, h, "10.0.0.2", p.key)
		p.hello(testDevice, token)
		p.item(id, Paused)

		got = p.download(id, got, len(content))
		p.say(fromPhone{Type: "saved", ID: id})
		p.item(id, Done)
		if !bytes.Equal(got, content) {
			t.Fatal("the phone got a different file")
		}
	})
}

func TestPCWaitsForASlowPhone(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		id, _ := offerFile(t, h, randomBytes(3*window))
		p, _ := connect(t, h)
		p.say(fromPhone{Type: "fetch", ID: id})
		synctest.Wait()
		sent := 0
		for len(p.inbox) > 0 {
			sent += len((<-p.inbox).data)
		}
		if sent != window {
			t.Fatalf("%d bytes were sent without an answer, want %d", sent, window)
		}
	})
}

func TestChangedFileIsNotSent(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		id, path := offerFile(t, h, []byte("before"))
		if err := os.WriteFile(path, []byte("after!!"), 0o600); err != nil {
			t.Fatal(err)
		}
		p, _ := connect(t, h)
		p.say(fromPhone{Type: "fetch", ID: id})
		if reason := p.item(id, Failed).Error; reason != explain(errFileChanged) {
			t.Fatalf("reason is %q", reason)
		}
	})
}

func TestPhoneCannotReadOtherFiles(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		unknown := NewID()
		p.say(fromPhone{Type: "fetch", ID: unknown, Name: `C:\Windows\win.ini`})
		p.expect("remove", func(m heard) bool { return m.Type == "remove" && m.ID == unknown })
	})
}

func TestFoldersAndMissingFilesAreRefused(t *testing.T) {
	h := testHub(t, Settings{})
	err := h.SendFiles([]string{t.TempDir(), filepath.Join(t.TempDir(), "gone.txt")})
	if _, ok := errors.AsType[Problem](err); !ok || len(h.Items()) != 0 {
		t.Fatalf("got %v and %d items", err, len(h.Items()))
	}
}

func TestNewPhoneEndsTheOldOnesFiles(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		id := NewID()
		p.say(fromPhone{Type: "send", ID: id, Name: "a.jpg", Size: 100})
		p.next(id)
		p.hangUp()
		<-p.ended
		other := dial(t, h, "10.0.0.3")
		other.hello(strings.Repeat("a", 32), "")
		other.state(stateReady)
		other.item(id, Failed)
		old := dialWith(t, h, "10.0.0.2", p.key)
		old.hello(testDevice, token)
		<-old.ended
		for m := range old.inbox {
			t.Errorf("the replaced phone was told %+v", m)
		}
	})
}

func TestUnfinishedFilesStayOutOfSight(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		second := t.TempDir()
		h := testHub(t, Settings{})
		first := h.State().Settings.SaveFolder
		p, _ := connect(t, h)
		hidden := func(folder string) bool {
			info, err := os.Stat(filepath.Join(folder, partsFolder))
			if err != nil {
				t.Fatal(err)
			}
			return info.Sys().(*syscall.Win32FileAttributeData).FileAttributes&syscall.FILE_ATTRIBUTE_HIDDEN != 0
		}
		gone := func(folder string) bool {
			_, err := os.Stat(filepath.Join(folder, partsFolder))
			return errors.Is(err, fs.ErrNotExist)
		}
		start := func() ID {
			id := NewID()
			p.say(fromPhone{Type: "send", ID: id, Name: "a.jpg", Size: 10})
			p.next(id)
			return id
		}

		one, two := start(), start()
		h.Change(Settings{SaveFolder: second})
		three := start()
		if !hidden(first) || !hidden(second) {
			t.Fatal("the folder for unfinished files can be seen")
		}
		p.upload(one, make([]byte, 10), 0, 10)
		p.item(one, Done)
		if gone(first) {
			t.Fatal("the folder went away while a file still needed it")
		}
		h.Stop(two)
		p.upload(three, make([]byte, 10), 0, 10)
		p.item(three, Done)
		synctest.Wait()
		if !gone(first) || !gone(second) {
			t.Fatal("the folder for unfinished files was left behind")
		}
	})
}

func TestSweepRemovesOnlyPartFiles(t *testing.T) {
	folder := t.TempDir()
	parts := filepath.Join(folder, partsFolder)
	if err := os.Mkdir(parts, 0o700); err != nil {
		t.Fatal(err)
	}
	for _, name := range []string{"x.part", "mine.txt"} {
		if err := os.WriteFile(filepath.Join(parts, name), nil, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	if err := errors.Join(SweepParts(folder), SweepParts(filepath.Join(folder, "missing"))); err != nil {
		t.Fatal(err)
	}
	left, err := os.ReadDir(parts)
	if err != nil || len(left) != 1 || left[0].Name() != "mine.txt" {
		t.Fatalf("left %v, %v", left, err)
	}
}

func TestCodeWorksForOnePhoneOnly(t *testing.T) {
	for _, away := range []bool{false, true} {
		synctest.Test(t, func(t *testing.T) {
			h := testHub(t, Settings{})
			pin := h.State().PIN
			first, token := connect(t, h)
			if h.Key() == first.key || h.State().PIN == pin {
				t.Fatal("the code is still the same after a phone used it")
			}
			if away {
				first.hangUp()
				<-first.ended
			}

			thief := dialWith(t, h, "10.0.0.7", first.key)
			thief.hello(strings.Repeat("b", 32), "")
			thief.state(stateEnded)
			if phone := h.State().Phone; phone == nil || phone.Online == away {
				t.Fatalf("the paired phone was disturbed: %+v", phone)
			}

			back := dialWith(t, h, "10.0.0.2", first.key)
			back.hello(testDevice, token)
			back.state(stateReady)
		})
	}
}

func TestUsedCodeCannotBorrowTheNewPIN(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{AskPIN: true})
		early := dial(t, h, "10.0.0.7")
		early.hello(strings.Repeat("b", 32), "")
		early.state(statePIN)

		p := dial(t, h, "10.0.0.2")
		p.hello(testDevice, "")
		p.state(statePIN)
		p.say(fromPhone{Type: "pin", PIN: h.State().PIN})
		p.state(stateReady)
		p.hangUp()
		<-p.ended

		early.say(fromPhone{Type: "pin", PIN: h.State().PIN})
		early.state(stateEnded)
	})
}

func TestPhoneThatStaysAwayIsForgotten(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		p.hangUp()
		<-p.ended
		code := h.Key()
		time.Sleep(awayTime + time.Second)
		synctest.Wait()
		if h.State().Phone != nil {
			t.Fatal("the phone is still remembered")
		}
		if h.Key() != code {
			t.Fatal("an unused code was replaced")
		}
		late := dialWith(t, h, "10.0.0.2", p.key)
		late.hello(testDevice, token)
		<-late.ended
		next, _ := connect(t, h)
		next.hangUp()
	})
}

func TestPhoneThatSaysGoodbyeIsForgotten(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		id := NewID()
		p.say(fromPhone{Type: "send", ID: id, Name: "a.bin", Size: 10})
		p.next(id)
		p.say(fromPhone{Type: "bye"})
		p.state(stateEnded)
		<-p.ended
		if s := h.State(); s.Phone != nil {
			t.Fatalf("the phone is still there: %+v", s)
		}
		if got := h.Items()[0].Status; got != Failed {
			t.Fatalf("the unfinished file is %q", got)
		}

		// Neither its code nor its token opens the door again.
		back := dialWith(t, h, "10.0.0.2", p.key)
		back.hello(testDevice, token)
		<-back.ended
		next := dial(t, h, "10.0.0.7")
		next.hello(strings.Repeat("b", 32), "")
		next.state(stateReady)
	})
}

func TestReturningInTimeStopsTheClock(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		p.hangUp()
		<-p.ended
		time.Sleep(awayTime / 2)
		p = dialWith(t, h, "10.0.0.2", p.key)
		p.hello(testDevice, token)
		p.state(stateReady)
		time.Sleep(2 * awayTime)
		if phone := h.State().Phone; phone == nil || !phone.Online {
			t.Fatalf("a connected phone was forgotten: %+v", phone)
		}
	})
}

func TestWaitingPhoneLosesAUsedCode(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		p.hangUp()
		<-p.ended
		h.Change(Settings{AskApproval: true})
		guest := dial(t, h, "10.0.0.7")
		guest.hello(strings.Repeat("b", 32), "")
		guest.state(stateWait)

		back := dial(t, h, "10.0.0.2")
		back.hello(testDevice, token)
		back.state(stateReady)
		guest.state(stateEnded)
		h.Allow()
		if phone := h.State().Phone; phone == nil || !phone.Online || h.State().Asking != "" {
			t.Fatalf("the paired phone was replaced: %+v", h.State())
		}
	})
}

func TestWaitingPhoneOutlastsTheOneThatLeft(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		p.hangUp()
		<-p.ended
		h.Change(Settings{AskApproval: true})
		time.Sleep(awayTime - time.Second)
		guest := dial(t, h, "10.0.0.7")
		guest.hello(strings.Repeat("b", 32), "")
		guest.state(stateWait)
		time.Sleep(2 * time.Second)
		synctest.Wait()
		if h.State().Phone != nil || h.State().Asking == "" {
			t.Fatalf("want only the waiting phone: %+v", h.State())
		}
		h.Allow()
		guest.state(stateReady)
	})
}

func TestSavedCountsOnlyForThePhoneThatSaved(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		path := filepath.Join(t.TempDir(), "a.txt")
		if err := os.WriteFile(path, nil, 0o600); err != nil {
			t.Fatal(err)
		}
		if err := h.SendFiles([]string{path}); err != nil {
			t.Fatal(err)
		}
		id := h.Items()[0].ID
		p.say(fromPhone{Type: "fetch", ID: id})
		p.say(fromPhone{Type: "saved", ID: id})
		p.item(id, Done)
		p.hangUp()
		<-p.ended

		p = dialWith(t, h, "10.0.0.2", p.key)
		p.hello(testDevice, token)
		p.item(id, Done)
		later, _ := offerFile(t, h, []byte("for the first phone"))
		if p.item(later, Ready).Ask {
			t.Fatal("the first phone has to ask for its own file")
		}
		p.hangUp()
		<-p.ended

		other := dial(t, h, "10.0.0.3")
		other.hello(strings.Repeat("a", 32), "")
		for _, old := range []ID{id, later} {
			if !other.item(old, Ready).Ask {
				t.Fatal("another phone gets files that were not meant for it")
			}
		}
		fresh, _ := offerFile(t, h, []byte("for the other phone"))
		if other.item(fresh, Ready).Ask {
			t.Fatal("the other phone has to ask for its own file")
		}
	})
}

func TestFilesAddedBeforeThePhoneAreMeantForIt(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		id, _ := offerFile(t, h, []byte("early"))
		p, _ := connect(t, h)
		if p.item(id, Ready).Ask {
			t.Fatal("the phone has to ask for a file that waited for it")
		}
	})
}

func TestThePhoneRemovesWhatIsNotOnItsWay(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		if err := h.SendText("from the PC"); err != nil {
			t.Fatal(err)
		}
		text, moving := h.Items()[0].ID, NewID()
		p.say(fromPhone{Type: "send", ID: moving, Name: "a.jpg", Size: 100})
		p.next(moving)
		p.say(fromPhone{Type: "remove", ID: moving})
		p.say(fromPhone{Type: "remove", ID: text})
		p.expect("remove", func(m heard) bool { return m.Type == "remove" && m.ID == text })
		if left := h.Items(); len(left) != 1 || left[0].ID != moving {
			t.Fatalf("%d items are left", len(left))
		}
	})
}

func TestClearKeepsWhatIsNotFinished(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		waiting, _ := offerFile(t, h, []byte("waiting"))
		cancelled, _ := offerFile(t, h, []byte("cancelled"))
		p.say(fromPhone{Type: "stop", ID: cancelled}) // before its turn came
		p.item(cancelled, Stopped)
		moving, text := NewID(), NewID()
		p.say(fromPhone{Type: "send", ID: moving, Name: "a.jpg", Size: 100})
		p.say(fromPhone{Type: "text", ID: text, Text: "hello"})
		p.item(text, Done)
		p.say(fromPhone{Type: "clear"})
		for range 2 {
			p.expect("remove", func(m heard) bool { return m.Type == "remove" && (m.ID == cancelled || m.ID == text) })
		}
		h.Clear()
		left := h.Items()
		if len(left) != 2 || left[0].ID != waiting || left[1].ID != moving {
			t.Fatalf("%d items are left", len(left))
		}
	})
}

func TestHoldingAnUpload(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, token := connect(t, h)
		id, content := NewID(), randomBytes(3<<20)
		send := fromPhone{Type: "send", ID: id, Name: "film.mp4", Size: int64(len(content))}
		p.say(send)
		p.upload(id, content, p.next(id), 1<<20)
		p.upload(id, content, 1<<20, 1<<20+chunkSize) // too little to be told about
		synctest.Wait()
		h.Hold(id)
		p.item(id, Held)
		p.expect("the exact amount", func(m heard) bool { return m.Type == "ack" && m.Offset == 1<<20+chunkSize })
		p.upload(id, content, 1<<20+chunkSize, 2<<20) // already on its way
		synctest.Wait()

		p.say(send) // asking again does not wake it up
		p.item(id, Held)
		p.hangUp()
		<-p.ended
		if got := h.Items()[0]; got.Status != Held || got.Done != 2<<20 {
			t.Fatalf("after the drop the file is %s at %d", got.Status, got.Done)
		}
		p = dialWith(t, h, "10.0.0.9", p.key)
		p.hello(testDevice, token)
		p.item(id, Held)

		p.say(fromPhone{Type: "resume", ID: id})
		p.upload(id, content, p.next(id), 2<<20+chunkSize)
		p.say(fromPhone{Type: "hold", ID: id})
		p.item(id, Held)
		h.Resume(id)
		from := p.next(id)
		if from != 2<<20+chunkSize {
			t.Fatalf("goes on at %d", from)
		}
		p.upload(id, content, from, int64(len(content)))
		p.item(id, Done)
		path, _ := h.Path(id)
		if got, err := os.ReadFile(path); err != nil || !bytes.Equal(got, content) {
			t.Fatalf("the file differs: %d bytes, %v", len(got), err)
		}
	})
}

func TestHoldingADownload(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		content := randomBytes(3 * window)
		id, _ := offerFile(t, h, content)
		p, token := connect(t, h)
		got := p.download(id, nil, 1<<20)
		h.Hold(id)
		p.item(id, Held)
		p.say(fromPhone{Type: "fetch", ID: id}) // sent before the phone knew
		p.item(id, Held)
		got = append(got, content[len(got):len(got)+chunkSize]...) // was on its way
		p.say(fromPhone{Type: "got", ID: id, Offset: int64(len(got))})
		synctest.Wait()
		if done := h.Items()[0].Done; done != int64(len(got)) {
			t.Fatalf("the PC shows %d bytes, the phone %d", done, len(got))
		}

		p.say(fromPhone{Type: "resume", ID: id})
		p.expect("resume", func(m heard) bool { return m.Type == "resume" && m.ID == id })
		got = p.download(id, got, 2<<20)
		p.say(fromPhone{Type: "hold", ID: id})
		p.item(id, Held)
		p.hangUp()
		<-p.ended
		h.Resume(id)
		if status := h.Items()[0].Status; status != Paused {
			t.Fatalf("resumed without a phone it is %s", status)
		}

		p = dialWith(t, h, "10.0.0.9", p.key)
		p.hello(testDevice, token)
		p.item(id, Paused)
		got = p.download(id, got, len(content))
		h.Hold(id) // too late, the phone has it all
		p.say(fromPhone{Type: "saved", ID: id})
		p.item(id, Done)
		if !bytes.Equal(got, content) {
			t.Fatal("the phone got a different file")
		}
	})
}

func TestCancellingFromEitherSide(t *testing.T) {
	synctest.Test(t, func(t *testing.T) {
		h := testHub(t, Settings{})
		p, _ := connect(t, h)
		for _, held := range []bool{false, true} {
			for _, fromPC := range []bool{false, true} {
				down, _ := offerFile(t, h, randomBytes(2*window))
				p.download(down, nil, 1<<20)
				up := NewID()
				p.say(fromPhone{Type: "send", ID: up, Name: "film.mp4", Size: 1 << 20})
				p.next(up)
				for _, id := range []ID{down, up} {
					if held {
						h.Hold(id)
						p.item(id, Held)
					}
					if fromPC {
						h.Stop(id)
					} else {
						p.say(fromPhone{Type: "stop", ID: id})
					}
					p.item(id, Stopped)
					h.Resume(id)
				}
				synctest.Wait()
				for _, item := range h.Items() {
					if item.Status != Stopped {
						t.Fatalf("%s is %s, held %v, from the PC %v", item.Name, item.Status, held, fromPC)
					}
				}
			}
		}
	})
}
