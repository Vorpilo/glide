package share

import (
	"crypto/rand"
	"crypto/subtle"
	"fmt"
	"maps"
	"math/big"

	"github.com/Vorpilo/glide/internal/secure"
)

const (
	pinTries    = 5  // wrong PINs before a device is blocked
	allPINTries = 15 // wrong PINs from anyone before the code is replaced
)

// pairing is one QR code and PIN, and who is no longer welcome to use them.
type pairing struct {
	key     [secure.KeySize]byte
	pin     string
	wrong   map[string]int // by device
	allBad  int
	blocked map[string]bool // devices and addresses
}

func newPairing() pairing {
	p := pairing{wrong: make(map[string]int), blocked: make(map[string]bool)}
	rand.Read(p.key[:])
	n, err := rand.Int(rand.Reader, big.NewInt(1_000_000))
	if err != nil {
		panic(err) // only for a limit of zero or less
	}
	p.pin = fmt.Sprintf("%06d", n)
	return p
}

func (p *pairing) block(c *client) {
	p.blocked[c.device] = true
	p.blocked[c.address] = true
}

// same compares two secrets without leaking where they differ.
func same(a, b string) bool {
	return subtle.ConstantTimeCompare([]byte(a), []byte(b)) == 1
}

// welcome reports whether the code a phone scanned still counts. A code is
// used up once a phone connects with it. After that only that phone, which
// holds the token, can come back with it.
func (h *Hub) welcome(c *client, m *fromPhone) bool {
	return c.channel.Key() == h.pairing.key || (m.Type == "hello" && h.token != "" && same(m.Token, h.token))
}

// hello decides what a phone has to do before it may use the feed.
func (h *Hub) hello(c *client, m *fromPhone) {
	c.device = m.Device
	c.name = cleanLabel(m.Name)
	if c.name == "" {
		c.name = "Android phone"
	}
	switch {
	case m.Version != protocolVersion || len(m.Device) != 32:
		c.leave(stateOutdated)
	case h.pairing.blocked[c.device] || h.pairing.blocked[c.address]:
		c.leave(stateDenied)
	case h.token != "" && same(m.Token, h.token):
		h.connect(c, h.token)
	case h.phone != nil || (h.guest != nil && h.guest.device != c.device):
		c.leave(stateBusy)
	case h.settings.AskPIN:
		c.phase = typingPIN
		c.say(stateMessage{Type: "state", State: statePIN, PC: h.pcName})
	default:
		h.askApproval(c)
	}
}

func (h *Hub) checkPIN(c *client, pin string) {
	if same(pin, h.pairing.pin) {
		h.askApproval(c)
		return
	}
	h.pairing.wrong[c.device]++
	h.pairing.allBad++
	left := pinTries - h.pairing.wrong[c.device]
	switch {
	case h.pairing.allBad >= allPINTries:
		c.leave(stateDenied)
		h.newCode()
	case left <= 0:
		h.pairing.block(c)
		c.leave(stateDenied)
	default:
		c.say(stateMessage{Type: "state", State: statePIN, PC: h.pcName, Left: left})
	}
}

func (h *Hub) askApproval(c *client) {
	if h.phone != nil || (h.guest != nil && h.guest.device != c.device) {
		c.leave(stateBusy)
		return
	}
	if !h.settings.AskApproval {
		h.connect(c, rand.Text())
		return
	}
	if h.guest != nil {
		h.guest.leave(stateMoved)
	}
	c.phase = waiting
	h.guest = c
	c.say(stateMessage{Type: "state", State: stateWait, PC: h.pcName})
	h.touchState()
}

// connect gives a phone the feed. token is the current one when the paired
// phone comes back, and a new one for a new phone.
func (h *Hub) connect(c *client, token string) {
	if token != h.token {
		h.dropUnfinished("Another phone was connected")
		h.offerAgain()
	}
	if h.phone != nil {
		h.phone.leave(stateMoved)
		h.pause()
	}
	if h.guest == c {
		h.guest = nil
	}
	if h.away != nil {
		h.away.Stop()
		h.away = nil
	}
	if c.channel.Key() == h.pairing.key {
		h.oldKey, h.pairing = h.pairing.key, newPairing()
		if h.guest != nil {
			h.guest.leave(stateEnded)
			h.guest = nil
		}
	}
	c.phase = connected
	h.phone, h.token = c, token
	h.paired = &PhoneInfo{Name: c.name}
	c.say(stateMessage{Type: "state", State: stateReady, PC: h.pcName, Token: token})
	for _, item := range h.items {
		c.say(itemMessage{Type: "item", Item: item})
	}
	c.say(plainMessage{Type: "synced"})
	h.touchState()
}

// Allow lets the waiting phone in.
func (h *Hub) Allow() {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.guest != nil {
		h.connect(h.guest, rand.Text())
	}
}

// Deny turns the waiting phone away until there is a new code.
func (h *Hub) Deny() {
	h.mu.Lock()
	defer h.mu.Unlock()
	if h.guest == nil {
		return
	}
	h.pairing.block(h.guest)
	h.guest.leave(stateDenied)
	h.guest = nil
	h.touchState()
}

// NewCode disconnects the phone and makes a new QR code and PIN.
func (h *Hub) NewCode() {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.newCode()
}

func (h *Hub) newCode() {
	h.forgetPhone("The phone was disconnected on the PC")
	h.pairing = newPairing()
	h.touchState()
}

// forgetPhone ends every connection for good.
func (h *Hub) forgetPhone(reason string) {
	for _, c := range []*client{h.phone, h.guest} {
		if c != nil {
			c.leave(stateEnded)
		}
	}
	if h.away != nil {
		h.away.Stop()
		h.away = nil
	}
	h.phone, h.guest, h.paired, h.token = nil, nil, nil, ""
	h.dropUnfinished(reason)
	h.touchState()
}

// offerAgain gets files from the PC ready for a new phone, which has saved none
// of them. Those that were meant for an earlier phone wait to be asked for.
func (h *Hub) offerAgain() {
	for _, item := range h.items {
		if item.Kind != File || item.From != PC {
			continue
		}
		if item.Status == Done {
			item.Status, item.Done = Ready, 0
		}
		item.Ask, item.offered = item.offered, true
		h.touch(item)
	}
}

// dropUnfinished gives up on files that only the old phone could finish.
func (h *Hub) dropUnfinished(reason string) {
	for _, in := range maps.Clone(h.incoming) {
		h.fail(in.item, reason)
	}
	for _, item := range h.items {
		if item.From == PC && item.active() {
			h.halt(item)
			item.Status, item.Done = Ready, 0
			h.update(item)
		}
	}
}
