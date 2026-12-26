package share

import (
	"context"
	"encoding/binary"
	"encoding/json/v2"
	"errors"
	"slices"
	"sync"
	"time"

	"github.com/Vorpilo/glide/internal/secure"
)

// Every message starts with one byte that says what follows.
const (
	frameJSON = 1 // a JSON object with a "type"
	frameData = 2 // 16 bytes ID, 8 bytes big-endian offset, then file bytes

	dataHeader = 1 + 16 + 8
	chunkSize  = 256 << 10
	window     = 4 << 20 // bytes on their way before waiting for the phone
	ackEvery   = 1 << 20

	protocolVersion = 1
)

var errProtocol = errors.New("the phone sent something Glide does not understand")

// fromPhone is any JSON message sent by the phone page.
type fromPhone struct {
	Type    string `json:"type"`
	Version int    `json:"version"`
	Device  string `json:"device"`
	Token   string `json:"token"`
	PIN     string `json:"pin"`
	ID      ID     `json:"id"`
	Name    string `json:"name"`
	Text    string `json:"text"`
	Size    int64  `json:"size"`
	Offset  int64  `json:"offset"`
}

// The states a phone page can be told to show.
const (
	stateReady    = "ready"
	statePIN      = "pin"
	stateWait     = "wait"
	stateBusy     = "busy"
	stateDenied   = "denied"
	stateEnded    = "ended"
	stateMoved    = "moved"
	stateOutdated = "outdated"
)

type stateMessage struct {
	Type  string `json:"type"`
	State string `json:"state"`
	PC    string `json:"pc,omitzero"`
	Token string `json:"token,omitzero"`
	Left  int    `json:"left,omitzero"` // PIN tries left after a wrong one
}

type itemMessage struct {
	Type string `json:"type"`
	Item *Item  `json:"item"`
}

type idMessage struct {
	Type   string `json:"type"`
	ID     ID     `json:"id"`
	Offset int64  `json:"offset"`
}

type plainMessage struct {
	Type string `json:"type"`
}

func dataFrame(id ID) []byte {
	frame := make([]byte, dataHeader+chunkSize)
	frame[0] = frameData
	copy(frame[1:], id[:])
	return frame
}

func parseData(frame []byte) (id ID, offset int64, chunk []byte, err error) {
	if len(frame) <= dataHeader {
		return id, 0, nil, errProtocol
	}
	position := binary.BigEndian.Uint64(frame[17:])
	if position > 1<<62 {
		return id, 0, nil, errProtocol
	}
	return ID(frame[1:17]), int64(position), frame[dataHeader:], nil
}

type phase int

const (
	greeting phase = iota
	typingPIN
	waiting
	connected
	leaving
)

// client is one connection from a phone. The hub's lock guards its fields.
type client struct {
	channel *secure.Channel
	address string
	device  string
	name    string
	phase   phase
	outbox  outbox
}

// say queues a message for the phone. It never blocks.
func (c *client) say(message any) {
	c.outbox.add(message, false)
}

// leave queues a last state for the phone and ends the connection after it.
func (c *client) leave(state string) {
	c.phase = leaving
	c.outbox.add(stateMessage{Type: "state", State: state}, true)
}

// outbox holds messages in order until the connection can take them.
type outbox struct {
	mu     sync.Mutex
	queue  []any
	closed bool
	wake   chan struct{}
}

func (o *outbox) add(message any, last bool) {
	o.mu.Lock()
	defer o.mu.Unlock()
	if o.closed {
		return
	}
	if item, ok := message.(itemMessage); ok {
		// The hub keeps changing its items, so queue what it looks like now.
		copied := *item.Item
		message = itemMessage{Type: item.Type, Item: &copied}
	}
	o.queue = append(o.queue, message)
	o.closed = last
	select {
	case o.wake <- struct{}{}:
	default:
	}
}

func (o *outbox) take() (messages []any, last bool) {
	o.mu.Lock()
	defer o.mu.Unlock()
	messages, o.queue = o.queue, nil
	return messages, o.closed
}

// goodbyeTime is how long the phone gets to read a last message and hang up.
const goodbyeTime = 2 * time.Second

var errGoodbye = errors.New("the connection was ended by the PC")

// write sends queued messages until the connection ends.
func (c *client) write(ctx context.Context) error {
	for {
		messages, last := c.outbox.take()
		for _, message := range messages {
			body, err := json.Marshal(message)
			if err != nil {
				return err
			}
			if err := c.channel.Send(ctx, slices.Concat([]byte{frameJSON}, body)); err != nil {
				return err
			}
		}
		if last {
			select {
			case <-ctx.Done():
			case <-time.After(goodbyeTime):
			}
			return errGoodbye
		}
		select {
		case <-c.outbox.wake:
		case <-ctx.Done():
			return context.Cause(ctx)
		}
	}
}
