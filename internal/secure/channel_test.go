package secure

import (
	"bytes"
	"context"
	"errors"
	"slices"
	"testing"
)

// withSuites runs a test the way the phone page connects and the way the app
// does.
func withSuites(t *testing.T, test func(t *testing.T, suite Suite)) {
	t.Run("page", func(t *testing.T) { test(t, Page) })
	t.Run("app", func(t *testing.T) { test(t, App) })
}

func open(t *testing.T, suite Suite, pcLink, phoneLink Link, pcKey, phoneKey [KeySize]byte) (pc, phone *Channel) {
	t.Helper()
	opened := make(chan *Channel, 1)
	go func() {
		c, err := Dial(t.Context(), phoneLink, phoneKey, suite)
		if err != nil {
			t.Errorf("dial: %v", err)
		}
		opened <- c
	}()
	pc, err := Accept(t.Context(), pcLink, pcKey)
	if err != nil {
		t.Fatalf("accept: %v", err)
	}
	return pc, <-opened
}

// greeted returns a channel after the phone's first message, from when on the
// PC can send too.
func greeted(t *testing.T, suite Suite, pcLink, phoneLink Link) (pc, phone *Channel) {
	t.Helper()
	pc, phone = open(t, suite, pcLink, phoneLink, key(1), key(1))
	go phone.Send(t.Context(), []byte("hello"))
	if _, err := pc.Receive(t.Context()); err != nil {
		t.Fatalf("first message: %v", err)
	}
	return pc, phone
}

func key(fill byte) (k [KeySize]byte) {
	for i := range k {
		k[i] = fill
	}
	return k
}

func TestMessagesArriveBothWays(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		pcLink, phoneLink, closeLinks := Pipe()
		defer closeLinks()
		pc, phone := open(t, suite, pcLink, phoneLink, key(1), key(1))

		for _, way := range []struct{ from, to *Channel }{{phone, pc}, {pc, phone}, {phone, pc}} {
			want := bytes.Repeat([]byte("glide "), 1000)
			go way.from.Send(t.Context(), want)
			got, err := way.to.Receive(t.Context())
			if err != nil || !bytes.Equal(got, want) {
				t.Fatalf("got %d bytes, %v", len(got), err)
			}
		}
	})
}

func TestPCFindsTheKeyThePhoneHolds(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		pcLink, phoneLink, closeLinks := Pipe()
		defer closeLinks()
		go func() {
			phone, err := Dial(t.Context(), phoneLink, key(2), suite)
			if err != nil {
				t.Errorf("dial: %v", err)
				return
			}
			phone.Send(t.Context(), []byte("one"))
			phone.Send(t.Context(), []byte("two"))
		}()
		pc, err := Accept(t.Context(), pcLink, key(1), key(2))
		if err != nil {
			t.Fatal(err)
		}
		if err := pc.Send(t.Context(), []byte("early")); err == nil {
			t.Fatal("sent before the key was known")
		}
		for _, want := range []string{"one", "two"} {
			if got, err := pc.Receive(t.Context()); err != nil || string(got) != want {
				t.Fatalf("got %q, %v", got, err)
			}
		}
		if pc.Key() != key(2) {
			t.Fatal("the wrong key was kept")
		}
	})
}

func TestWrongPairingKeyIsRejected(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		pcLink, phoneLink, closeLinks := Pipe()
		defer closeLinks()
		pc, phone := open(t, suite, pcLink, phoneLink, key(1), key(2))

		go phone.Send(t.Context(), []byte("hello"))
		if _, err := pc.Receive(t.Context()); !errors.Is(err, ErrTampered) {
			t.Fatalf("got %v, want ErrTampered", err)
		}
	})
}

// recorder keeps every sealed message and can rewrite what gets delivered.
type recorder struct {
	Link
	seen   [][]byte
	change func(index int, message []byte) []byte
}

func (r *recorder) Read(ctx context.Context) ([]byte, error) {
	message, err := r.Link.Read(ctx)
	if err != nil {
		return nil, err
	}
	r.seen = append(r.seen, slices.Clone(message))
	return r.change(len(r.seen)-1, message), nil
}

func TestAttacksOnMessages(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		// Message 0 is the phone's public key, so 1 and 2 are sealed messages.
		attacks := map[string]func(r *recorder) func(int, []byte) []byte{
			"altered": func(*recorder) func(int, []byte) []byte {
				return func(i int, m []byte) []byte {
					if i == 2 {
						m[len(m)-1] ^= 1
					}
					return m
				}
			},
			"replayed": func(r *recorder) func(int, []byte) []byte {
				return func(i int, m []byte) []byte {
					if i == 2 {
						return r.seen[1]
					}
					return m
				}
			},
			"cut short": func(*recorder) func(int, []byte) []byte {
				return func(i int, m []byte) []byte {
					if i == 2 {
						return m[:5]
					}
					return m
				}
			},
		}
		for name, attack := range attacks {
			t.Run(name, func(t *testing.T) {
				pcLink, phoneLink, closeLinks := Pipe()
				defer closeLinks()
				tapped := &recorder{Link: pcLink}
				tapped.change = attack(tapped)
				pc, phone := open(t, suite, tapped, phoneLink, key(1), key(1))

				go func() {
					phone.Send(t.Context(), []byte("first"))
					phone.Send(t.Context(), []byte("second"))
				}()
				if got, err := pc.Receive(t.Context()); err != nil || string(got) != "first" {
					t.Fatalf("untouched message: %q, %v", got, err)
				}
				if _, err := pc.Receive(t.Context()); !errors.Is(err, ErrTampered) {
					t.Fatalf("got %v, want ErrTampered", err)
				}
			})
		}
	})
}

func TestReflectedMessageIsRejected(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		pcLink, phoneLink, closeLinks := Pipe()
		defer closeLinks()
		pc, _ := greeted(t, suite, pcLink, phoneLink)

		go func() {
			own, err := phoneLink.Read(t.Context())
			if err == nil {
				phoneLink.Write(t.Context(), own)
			}
		}()
		if err := pc.Send(t.Context(), []byte("hello")); err != nil {
			t.Fatal(err)
		}
		if _, err := pc.Receive(t.Context()); !errors.Is(err, ErrTampered) {
			t.Fatalf("got %v, want ErrTampered", err)
		}
	})
}

func TestEveryConnectionUsesNewKeys(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		var prints []string
		for range 2 {
			pcLink, phoneLink, closeLinks := Pipe()
			pc, _ := greeted(t, suite, pcLink, phoneLink)
			for _, s := range []stream{pc.in, pc.out} {
				prints = append(prints, string((&stream{aead: s.aead}).seal(nil)))
			}
			closeLinks()
		}
		slices.Sort(prints)
		if len(slices.Compact(prints)) != 4 {
			t.Fatal("a one-time key was used twice")
		}
	})
}

func TestPairingKeyAloneOpensNoRecording(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		pcLink, phoneLink, closeLinks := Pipe()
		defer closeLinks()
		fromPC, fromPhone := &recorder{Link: phoneLink}, &recorder{Link: pcLink}
		untouched := func(_ int, m []byte) []byte { return m }
		fromPC.change, fromPhone.change = untouched, untouched
		greeted(t, suite, fromPhone, fromPC)

		// Someone recorded everything and got the QR code later. The one secret
		// they miss is what the two key pairs agreed on.
		salt := slices.Concat(fromPC.seen[0], fromPhone.seen[0])
		for _, guess := range [][]byte{nil, make([]byte, 32), fromPC.seen[0], fromPhone.seen[0]} {
			s, err := derive(suite, key(1), guess, salt, labels[suite].toPC, labels[suite].toPhone)
			if err != nil {
				t.Fatal(err)
			}
			if _, err := s.in.open(fromPhone.seen[1]); err == nil {
				t.Fatal("the pairing key opened a recorded message")
			}
		}
	})
}

func TestBadPublicKeysAreRefused(t *testing.T) {
	for name, public := range map[string][]byte{"too short": make([]byte, 31), "all zero": make([]byte, 32)} {
		t.Run(name, func(t *testing.T) {
			pcLink, phoneLink, closeLinks := Pipe()
			defer closeLinks()
			go func() {
				phoneLink.Read(t.Context())
				phoneLink.Write(t.Context(), public)
			}()
			if _, err := Accept(t.Context(), pcLink, key(1)); err == nil {
				t.Fatal("it was accepted")
			}
		})
	}
}

func TestOversizedMessageIsRefused(t *testing.T) {
	withSuites(t, func(t *testing.T, suite Suite) {
		pcLink, phoneLink, closeLinks := Pipe()
		defer closeLinks()
		pc, _ := greeted(t, suite, pcLink, phoneLink)
		if err := pc.Send(t.Context(), make([]byte, MaxMessage+1)); err == nil {
			t.Fatal("oversized message was sent")
		}
	})
}
