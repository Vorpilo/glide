// Package secure carries encrypted messages between the PC and one phone.
//
// Both sides know a 256-bit pairing key from the QR code. Every connection
// starts with a fresh X25519 public key from each side. HKDF-SHA512 turns the
// pairing key and the secret those two agree on into two one-time keys, one per
// direction, and each message is sealed under a message counter. The Android app
// uses ChaCha20-Poly1305, which Android does natively, and the phone page uses
// XSalsa20-Poly1305 (NaCl secretbox). Both have keys of their own. A copied,
// reordered, altered or replayed message fails to open and ends the connection.
// The private halves are never stored, so the pairing key alone cannot open a
// recorded connection later.
package secure

import (
	"context"
	"crypto/cipher"
	"crypto/ecdh"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha512"
	"encoding/binary"
	"errors"
	"fmt"
	"slices"
	"sync"

	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/nacl/secretbox"
)

const (
	// KeySize is the length of the pairing key in bytes.
	KeySize = 32
	// MaxMessage is the largest message a channel accepts before sealing.
	MaxMessage = 512 << 10
	// MaxFrame is the largest sealed message seen by a Link.
	MaxFrame = MaxMessage + secretbox.Overhead
)

// Suite is the way a phone seals messages.
type Suite int

const (
	Page Suite = iota // NaCl secretbox
	App               // ChaCha20-Poly1305
)

// labels keep the keys of the suites and directions apart.
var labels = map[Suite]struct{ toPhone, toPC string }{
	Page: {"glide/2 pc to phone", "glide/2 phone to pc"},
	App:  {"glide/2 app pc to phone", "glide/2 app phone to pc"},
}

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

// streams are both directions of a channel under one pairing key and suite.
type streams struct {
	key     [KeySize]byte
	in, out stream
}

type stream struct {
	aead cipher.AEAD
	next uint64
}

func (s *stream) nonce() []byte {
	nonce := make([]byte, s.aead.NonceSize())
	binary.BigEndian.PutUint64(nonce[len(nonce)-8:], s.next)
	s.next++
	return nonce
}

func (s *stream) seal(message []byte) []byte {
	return s.aead.Seal(nil, s.nonce(), message, nil)
}

func (s *stream) open(sealed []byte) ([]byte, error) {
	message, err := s.aead.Open(nil, s.nonce(), sealed, nil)
	if err != nil {
		return nil, ErrTampered
	}
	return message, nil
}

// box is a NaCl secretbox. It has no room for additional data.
type box [KeySize]byte

func (*box) NonceSize() int { return 24 }
func (*box) Overhead() int  { return secretbox.Overhead }

func (b *box) Seal(dst, nonce, message, _ []byte) []byte {
	return secretbox.Seal(dst, message, (*[24]byte)(nonce), (*[KeySize]byte)(b))
}

func (b *box) Open(dst, nonce, sealed, _ []byte) ([]byte, error) {
	message, ok := secretbox.Open(dst, sealed, (*[24]byte)(nonce), (*[KeySize]byte)(b))
	if !ok {
		return nil, ErrTampered
	}
	return message, nil
}

// Accept opens the PC side of a channel with a phone that holds one of keys.
// The first message from the phone settles which one and how it seals, and
// nothing can be sent before that.
func Accept(ctx context.Context, link Link, keys ...[KeySize]byte) (*Channel, error) {
	private, err := sendPublic(ctx, link)
	if err != nil {
		return nil, err
	}
	theirs, err := readPublic(ctx, link)
	if err != nil {
		return nil, err
	}
	shared, err := private.ECDH(theirs)
	if err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	salt := slices.Concat(private.PublicKey().Bytes(), theirs.Bytes())
	c := &Channel{link: link}
	for _, key := range keys {
		for suite, label := range labels {
			s, err := derive(suite, key, shared, salt, label.toPC, label.toPhone)
			if err != nil {
				return nil, err
			}
			c.trials = append(c.trials, s)
		}
	}
	return c, nil
}

// Dial opens the phone side of a channel. The Android app and the phone page do
// the same.
func Dial(ctx context.Context, link Link, key [KeySize]byte, suite Suite) (*Channel, error) {
	theirs, err := readPublic(ctx, link)
	if err != nil {
		return nil, err
	}
	private, err := sendPublic(ctx, link)
	if err != nil {
		return nil, err
	}
	shared, err := private.ECDH(theirs)
	if err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	salt := slices.Concat(theirs.Bytes(), private.PublicKey().Bytes())
	s, err := derive(suite, key, shared, salt, labels[suite].toPhone, labels[suite].toPC)
	if err != nil {
		return nil, err
	}
	return &Channel{link: link, key: key, in: s.in, out: s.out}, nil
}

// sendPublic makes a key pair for one connection and sends the public half.
func sendPublic(ctx context.Context, link Link) (*ecdh.PrivateKey, error) {
	private, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	if err := link.Write(ctx, private.PublicKey().Bytes()); err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	return private, nil
}

func readPublic(ctx context.Context, link Link) (*ecdh.PublicKey, error) {
	message, err := link.Read(ctx)
	if err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	public, err := ecdh.X25519().NewPublicKey(message)
	if err != nil {
		return nil, fmt.Errorf("start channel: %w", err)
	}
	return public, nil
}

func derive(suite Suite, key [KeySize]byte, shared, salt []byte, in, out string) (streams, error) {
	secret := slices.Concat(key[:], shared)
	both := streams{key: key}
	for direction, s := range map[string]*stream{in: &both.in, out: &both.out} {
		derived, err := hkdf.Key(sha512.New, secret, salt, direction, KeySize)
		if err != nil {
			return streams{}, fmt.Errorf("derive channel key: %w", err)
		}
		if suite == Page {
			s.aead = (*box)(derived)
			continue
		}
		if s.aead, err = chacha20poly1305.New(derived); err != nil {
			return streams{}, fmt.Errorf("derive channel key: %w", err)
		}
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
	return c.link.Write(ctx, c.out.seal(message))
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
	return c.in.open(sealed)
}

// settle opens the first message and keeps the key and suite that fit.
func (c *Channel) settle(sealed []byte) ([]byte, error) {
	for _, s := range c.trials {
		if message, err := s.in.open(sealed); err == nil {
			c.sending.Lock()
			defer c.sending.Unlock()
			c.trials, c.key, c.in, c.out = nil, s.key, s.in, s.out
			return message, nil
		}
	}
	return nil, ErrTampered
}
