// Package share is the heart of Glide: pairing with a phone, the shared feed
// of texts and files, and moving files in both directions.
package share

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"time"
)

// ID names one item in the feed. The side that adds the item picks it.
type ID [16]byte

// NewID returns a random ID.
func NewID() (id ID) {
	rand.Read(id[:])
	return id
}

func (id ID) String() string { return hex.EncodeToString(id[:]) }

// MarshalText writes the ID as 32 hex digits.
func (id ID) MarshalText() ([]byte, error) { return hex.AppendEncode(nil, id[:]), nil }

// UnmarshalText reads an ID written by MarshalText.
func (id *ID) UnmarshalText(text []byte) error {
	if len(text) != hex.EncodedLen(len(id)) {
		return errors.New("an item ID has 32 hex digits")
	}
	_, err := hex.Decode(id[:], text)
	return err
}

// Side says who added an item.
type Side string

// The two sides of a feed.
const (
	PC    Side = "pc"
	Phone Side = "phone"
)

// Kind says what an item holds.
type Kind string

// The kinds of item.
const (
	Text Kind = "text"
	File Kind = "file"
)

// Status is where an item is on its way.
type Status string

// The steps an item can be in.
const (
	Ready   Status = "ready" // on the PC, the phone fetches it when its turn comes
	Moving  Status = "moving"
	Paused  Status = "paused" // the phone went away and can carry on
	Held    Status = "held"   // someone paused it, and it waits until they resume it
	Done    Status = "done"
	Failed  Status = "failed"
	Stopped Status = "stopped"
)

// Item is one entry in the feed.
type Item struct {
	ID     ID        `json:"id"`
	Kind   Kind      `json:"kind"`
	From   Side      `json:"from"`
	Status Status    `json:"status"`
	Time   time.Time `json:"time"`
	Text   string    `json:"text,omitzero"`
	Name   string    `json:"name,omitzero"`
	Size   int64     `json:"size"`
	Done   int64     `json:"done"`
	Error  string    `json:"error,omitzero"`
	Ask    bool      `json:"ask,omitzero"` // meant for an earlier phone, so this one only saves it on request

	path     string
	modified time.Time
	offered  bool // a phone was there to get it
}

func (i *Item) active() bool {
	return i.Status == Moving || i.Status == Paused || i.Status == Held
}

func (i *Item) finished() bool { return !i.active() && i.Status != Ready }
