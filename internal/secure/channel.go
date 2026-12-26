// Package secure carries encrypted messages between the PC and one phone.
//
// Both sides know a 256-bit pairing key from the QR code. Every connection
// starts with 32 fresh random bytes from each side. HKDF-SHA512 turns the
// pairing key and those bytes into two one-time keys, one per direction, and
// each message is sealed with XSalsa20-Poly1305 (NaCl secretbox) under a
// message counter. A copied, reordered, altered or replayed message fails to
// open and ends the connection.
package secure

import (
	"context"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha512"
	"encoding/binary"
	"errors"
	"fmt"
	"slices"
	"sync"

	"golang.org/x/crypto/nacl/secretbox"
)

const (
	// KeySize is the length of the pairing key in bytes.
	KeySize = 32
	// MaxMessage is the largest message a channel accepts before sealing.
	MaxMessage = 512 << 10
	// MaxFrame is the largest sealed message seen by a Link.
	MaxFrame = MaxMessage + secretbox.Overhead

	randomSize = 32
	toPhone    = "glide/1 pc to phone"
	toPC       = "glide/1 phone to pc"
)

// ErrTampered means a message was not sealed by the other side in this
// connection and at this position.
var ErrTampered = errors.New("message failed its security check")

// Link moves whole binary messages in order. A WebSocket is one.
type Link interface {
	Read(ctx context.Context) ([]byte, error)
	Write(ctx context.Context, message []byte) error
}

// Channel is an encrypted connection on top of a Link. Send is safe for
// concurrent use. Receive must be called from one goroutine.
type Channel struct {
	link    Link
	trials  []streams // until the first message shows which key fits
	key     [KeySize]byte
	in      stream
	sending sync.Mutex
	out     stream
}

// streams are both directions of a channel under one pairing key.
type streams struct {
	key     [KeySize]byte
	in, out stream
}

type stream struct {
	key  [KeySize]byte
	next uint64
}

func (s *stream) nonce() *[24]byte {
	var nonce [24]byte
	binary.BigEndian.PutUint64(nonce[16:], s.next)
	s.next++
	return &nonce
}

// Accept opens the PC side of a channel with a phone that holds one of keys.
// The first message from the phone settles which one, and nothing can be sent
// before that.
func Accept(ctx context.Context, link Link, keys ...[KeySize]byte) (*Channel, error) {
	ours := make([]byte, randomSize)
	rand.Read(ours)
	if err := link.Write(ctx, ours); err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	theirs, err := readRandom(ctx, link)
	if err != nil {
		return nil, err
	}
	c := &Channel{link: link}
	for _, key := range keys {
		s, err := derive(key, slices.Concat(ours, theirs), toPC, toPhone)
		if err != nil {
			return nil, err
		}
		c.trials = append(c.trials, s)
	}
	return c, nil
}

// Dial opens the phone side of a channel. The phone page does the same in
// JavaScript.
func Dial(ctx context.Context, link Link, key [KeySize]byte) (*Channel, error) {
	theirs, err := readRandom(ctx, link)
	if err != nil {
		return nil, err
	}
	ours := make([]byte, randomSize)
	rand.Read(ours)
	if err := link.Write(ctx, ours); err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	s, err := derive(key, slices.Concat(theirs, ours), toPhone, toPC)
	if err != nil {
		return nil, err
	}
	return &Channel{link: link, key: key, in: s.in, out: s.out}, nil
}

func readRandom(ctx context.Context, link Link) ([]byte, error) {
	random, err := link.Read(ctx)
	if err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	if len(random) != randomSize {
		return nil, fmt.Errorf("start channel: got %d random bytes, want %d", len(random), randomSize)
	}
	return random, nil
}

func derive(key [KeySize]byte, salt []byte, in, out string) (streams, error) {
	both := streams{key: key}
	for direction, s := range map[string]*stream{in: &both.in, out: &both.out} {
		derived, err := hkdf.Key(sha512.New, key[:], salt, direction, KeySize)
		if err != nil {
			return streams{}, fmt.Errorf("derive channel key: %w", err)
		}
		copy(s.key[:], derived)
	}
	return both, nil
}

// Key returns the pairing key the phone holds, known after the first message.
func (c *Channel) Key() [KeySize]byte { return c.key }

// Send seals one message and writes it to the link.
func (c *Channel) Send(ctx context.Context, message []byte) error {
	if len(message) > MaxMessage {
		return fmt.Errorf("message of %d bytes is over the limit", len(message))
	}
	c.sending.Lock()
	defer c.sending.Unlock()
	if c.trials != nil {
		return errors.New("nothing can be sent before the phone's first message")
	}
	return c.link.Write(ctx, secretbox.Seal(nil, message, c.out.nonce(), &c.out.key))
}

// Receive reads the next message and opens it.
func (c *Channel) Receive(ctx context.Context) ([]byte, error) {
	sealed, err := c.link.Read(ctx)
	if err != nil {
		return nil, err
	}
	if c.trials != nil {
		return c.settle(sealed)
	}
	message, ok := secretbox.Open(nil, sealed, c.in.nonce(), &c.in.key)
	if !ok {
		return nil, ErrTampered
	}
	return message, nil
}

// settle opens the first message and keeps the key that fits.
func (c *Channel) settle(sealed []byte) ([]byte, error) {
	for _, s := range c.trials {
		if message, ok := secretbox.Open(nil, sealed, s.in.nonce(), &s.in.key); ok {
			c.sending.Lock()
			defer c.sending.Unlock()
			c.trials, c.key, c.in, c.out = nil, s.key, s.in, s.out
			return message, nil
		}
	}
	return nil, ErrTampered
}
