package share

import (
	"context"
	"encoding/binary"
	"errors"
	"io/fs"
	"os"
	"sync"
	"sync/atomic"

	"golang.org/x/sys/windows"
)

// outgoing is one file on its way to the phone.
type outgoing struct {
	item  *Item
	stop  context.CancelFunc
	acked atomic.Int64
	wake  chan struct{}
}

// accept starts or resumes a file from the phone.
func (h *Hub) accept(c *client, m *fromPhone) error {
	h.mu.Lock()
	defer h.mu.Unlock()
	if c.phase != connected {
		if c.phase == leaving {
			return nil
		}
		return errProtocol
	}
	if in := h.incoming[m.ID]; in != nil {
		if in.size != m.Size {
			h.fail(in.item, "The file changed on the phone. Send it again.")
			return nil
		}
		if in.item.Status == Held {
			c.say(itemMessage{Type: "item", Item: in.item})
			return nil
		}
		h.proceed(c, in)
		return nil
	}
	if known := h.find(m.ID); known != nil {
		c.say(itemMessage{Type: "item", Item: known})
		return nil
	}
	if m.Size < 0 {
		return errProtocol
	}

	item := &Item{ID: m.ID, Kind: File, From: Phone, Status: Moving, Name: cleanName(m.Name), Size: m.Size}
	h.add(item)
	if len(h.incoming) >= maxIncoming {
		h.fail(item, "Too many files are paused. Finish or cancel some first.")
		return nil
	}
	in, err := openIncoming(h.settings.SaveFolder, item)
	if err != nil {
		logError("open a file for the phone", err)
		h.fail(item, explain(err))
		return nil
	}
	h.incoming[item.ID] = in
	c.say(idMessage{Type: "next", ID: item.ID})
	if item.Size == 0 {
		h.finish(in)
	}
	return nil
}

// proceed asks the phone for the rest of a file.
func (h *Hub) proceed(c *client, in *incoming) {
	in.acked = in.progress()
	in.item.Status, in.item.Done = Moving, in.acked
	c.say(idMessage{Type: "next", ID: in.item.ID, Offset: in.acked})
	h.update(in.item)
}

// store writes one chunk from the phone to disk.
func (h *Hub) store(c *client, frame []byte) error {
	id, offset, chunk, err := parseData(frame)
	if err != nil {
		return err
	}
	h.mu.Lock()
	in, live := h.incoming[id], h.phone == c
	h.mu.Unlock()
	if !live || in == nil {
		return nil // stopped while this chunk was on its way
	}

	received, err := in.write(offset, chunk)

	h.mu.Lock()
	defer h.mu.Unlock()
	if h.incoming[id] != in || h.phone != c {
		return nil
	}
	if err != nil {
		logError("write a file from the phone", err)
		h.fail(in.item, explain(err))
		return nil
	}
	in.item.Done = received
	h.touch(in.item)
	if received-in.acked >= ackEvery || received == in.size || in.item.Status == Held {
		in.acked = received
		c.say(idMessage{Type: "ack", ID: id, Offset: received})
	}
	if received == in.size {
		h.finish(in)
	}
	return nil
}

// finish puts a complete file in its place. Flushing a big file can take a
// while, so it happens on the side.
func (h *Hub) finish(in *incoming) {
	delete(h.incoming, in.item.ID)
	h.work.Go(func() {
		path, err := in.finish()
		h.mu.Lock()
		defer h.mu.Unlock()
		if err != nil {
			logError("save a file from the phone", err)
			h.fail(in.item, explain(err))
			return
		}
		in.item.path, in.item.Status = path, Done
		h.update(in.item)
	})
}

// fetch starts sending a PC file to the phone from offset on.
func (h *Hub) fetch(ctx context.Context, helpers *sync.WaitGroup, c *client, item *Item, offset int64) error {
	if item.From != PC || item.Kind != File || offset < 0 || offset > item.Size {
		return errProtocol
	}
	if item.Status == Stopped || item.Status == Held {
		c.say(itemMessage{Type: "item", Item: item})
		return nil
	}
	if old := h.outgoing[item.ID]; old != nil {
		old.stop()
	}
	streaming, stop := context.WithCancel(ctx)
	out := &outgoing{item: item, stop: stop, wake: make(chan struct{}, 1)}
	out.acked.Store(offset)
	h.outgoing[item.ID] = out
	item.Status, item.Done, item.Error = Moving, offset, ""
	h.update(item)

	id, path, size, modified := item.ID, item.path, item.Size, item.modified
	helpers.Go(func() {
		defer stop()
		err := func() error {
			file, err := os.Open(path)
			if err != nil {
				return err
			}
			defer file.Close()
			info, err := file.Stat()
			if err != nil {
				return err
			}
			if info.Size() != size || !info.ModTime().Equal(modified) {
				return errFileChanged
			}
			return h.stream(ctx, streaming, c, out, file, dataFrame(id), offset, size)
		}()
		if err == nil || streaming.Err() != nil || errors.Is(err, errDisconnected) {
			return // sent, stopped, or waiting for the phone to come back
		}
		h.mu.Lock()
		defer h.mu.Unlock()
		if h.outgoing[id] == out {
			logError("send a file to the phone", err)
			h.fail(item, explain(err))
		}
	})
	return nil
}

// stream sends file chunks and never runs further ahead of the phone than one
// window. Stopping one file is checked between chunks: a half-written message
// would break the whole connection.
func (h *Hub) stream(ctx, streaming context.Context, c *client, out *outgoing, file *os.File, frame []byte, offset, size int64) error {
	for offset < size {
		for offset-out.acked.Load() >= window {
			select {
			case <-out.wake:
			case <-streaming.Done():
				return streaming.Err()
			}
		}
		if streaming.Err() != nil {
			return streaming.Err()
		}
		n := min(chunkSize, size-offset)
		if _, err := file.ReadAt(frame[dataHeader:dataHeader+n], offset); err != nil {
			return errors.Join(errFileChanged, err)
		}
		binary.BigEndian.PutUint64(frame[17:], uint64(offset))
		if err := c.channel.Send(ctx, frame[:dataHeader+n]); err != nil {
			return errors.Join(errDisconnected, err)
		}
		offset += n
	}
	return nil
}

// got notes how much of a file the phone holds.
func (h *Hub) got(item *Item, offset int64) {
	if offset < item.Done || offset > item.Size {
		return
	}
	out := h.outgoing[item.ID]
	if out == nil {
		if item.From == PC && item.Status == Held {
			item.Done = offset
			h.touch(item)
		}
		return
	}
	out.acked.Store(offset)
	select {
	case out.wake <- struct{}{}:
	default:
	}
	item.Done = offset
	h.touch(item)
}

func (h *Hub) saved(item *Item) {
	// It may have been paused while its last bytes were on their way.
	if item.From != PC || !item.active() {
		return
	}
	h.halt(item)
	item.Status, item.Done = Done, item.Size
	h.update(item)
}

// halt stops sending a file to the phone.
func (h *Hub) halt(item *Item) {
	if out := h.outgoing[item.ID]; out != nil {
		out.stop()
		delete(h.outgoing, item.ID)
	}
}

// arrived reports whether every byte of a file from the phone is here, so that
// it can only be finished.
func (h *Hub) arrived(item *Item) bool {
	return item.From == Phone && h.incoming[item.ID] == nil
}

// hold pauses a file. Bytes that are already on their way still count.
func (h *Hub) hold(item *Item) {
	if !item.active() || item.Status == Held || h.arrived(item) {
		return
	}
	h.halt(item)
	item.Status = Held
	h.update(item)
	if in := h.incoming[item.ID]; in != nil && h.phone != nil {
		in.acked = in.progress()
		h.phone.say(idMessage{Type: "ack", ID: item.ID, Offset: in.acked})
	}
}

// resume lets a held file go on, or wait for the phone if that is away.
func (h *Hub) resume(item *Item) {
	if item.Status != Held || h.arrived(item) {
		return
	}
	if in := h.incoming[item.ID]; in != nil && h.phone != nil {
		h.proceed(h.phone, in)
		return
	}
	item.Status = Paused
	h.update(item)
	if h.phone != nil {
		h.phone.say(idMessage{Type: "resume", ID: item.ID})
	}
}

// stop cancels an unfinished file. One whose last byte is already here is past
// stopping.
func (h *Hub) stop(item *Item) {
	if item.finished() || h.arrived(item) {
		return
	}
	if in := h.incoming[item.ID]; in != nil {
		h.discard(in)
	}
	h.halt(item)
	item.Status, item.Done = Stopped, 0
	h.update(item)
}

func (h *Hub) fail(item *Item, reason string) {
	if in := h.incoming[item.ID]; in != nil {
		h.discard(in)
	}
	h.halt(item)
	item.Status, item.Error = Failed, reason
	h.update(item)
}

func (h *Hub) discard(in *incoming) {
	delete(h.incoming, in.item.ID)
	h.work.Go(func() { logError("remove an unfinished file", in.discard()) })
}

var (
	errFileChanged  = errors.New("the file changed on the PC")
	errDisconnected = errors.New("the phone disconnected")
)

// explain turns an error into words for the people using Glide.
func explain(err error) string {
	switch {
	case errors.Is(err, errNoSpace):
		return "There is not enough free space on the PC."
	case errors.Is(err, errFileChanged):
		return "The file changed on the PC. Add it again."
	case errors.Is(err, fs.ErrNotExist):
		return "The file or folder is no longer there."
	case errors.Is(err, fs.ErrPermission):
		return "Windows did not allow it. Pick another save folder in Settings."
	case errors.Is(err, windows.ERROR_SHARING_VIOLATION):
		return "Another app is using this file."
	case errors.Is(err, errOutOfOrder):
		return "Part of the file got lost. Send it again."
	}
	return "Windows could not finish it: " + err.Error()
}
