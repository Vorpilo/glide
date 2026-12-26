package lan

import (
	"context"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"
	"testing/fstest"
	"time"

	"github.com/coder/websocket"

	"github.com/Vorpilo/glide/internal/secure"
)

var testPage = http.FileServerFS(fstest.MapFS{"index.html": {Data: []byte("<title>Glide</title>")}})

func TestOnlyTheLocalNetworkGetsIn(t *testing.T) {
	for _, test := range []struct {
		from, host string
		want       int
	}{
		{"192.168.1.9:5000", "192.168.1.5:47821", http.StatusOK},
		{"10.13.1.9:5000", "10.13.1.5:47821", http.StatusOK},
		{"127.0.0.1:5000", "127.0.0.1:47821", http.StatusOK},
		{"8.8.8.8:5000", "192.168.1.5:47821", http.StatusForbidden},
		{"192.168.1.9:5000", "evil.example:47821", http.StatusForbidden},
		{"192.168.1.9:5000", "localhost:47821", http.StatusForbidden},
		{"192.168.1.9:5000", "8.8.8.8:47821", http.StatusForbidden},
	} {
		r := httptest.NewRequest(http.MethodGet, "/", nil)
		r.RemoteAddr, r.Host = test.from, test.host
		w := httptest.NewRecorder()
		handler(testPage, nil).ServeHTTP(w, r)
		if w.Code != test.want {
			t.Errorf("from %s to %s: status %d, want %d", test.from, test.host, w.Code, test.want)
		}
	}
}

func start(t *testing.T, serve Serve) *Server {
	t.Helper()
	s, err := Listen("127.0.0.1:0", testPage, serve)
	if err != nil {
		t.Fatal(err)
	}
	ended := make(chan error, 1)
	go func() { ended <- s.Run() }()
	t.Cleanup(func() {
		if err := s.Close(); err != nil {
			t.Error(err)
		}
		if err := <-ended; err != nil {
			t.Error(err)
		}
	})
	return s
}

func echo(ctx context.Context, link secure.Link, _ string) error {
	for {
		message, err := link.Read(ctx)
		if err != nil {
			return err
		}
		if err := link.Write(ctx, message); err != nil {
			return err
		}
	}
}

func TestConnectionCarriesFullFrames(t *testing.T) {
	s := start(t, echo)
	conn, _, err := websocket.Dial(t.Context(), "ws://"+s.listener.Addr().String()+"/connect", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	conn.SetReadLimit(secure.MaxFrame)
	if err := conn.Write(t.Context(), websocket.MessageBinary, make([]byte, secure.MaxFrame)); err != nil {
		t.Fatal(err)
	}
	if _, got, err := conn.Read(t.Context()); err != nil || len(got) != secure.MaxFrame {
		t.Fatalf("got %d bytes, %v", len(got), err)
	}
	if err := conn.Write(t.Context(), websocket.MessageBinary, make([]byte, secure.MaxFrame+1)); err != nil {
		t.Fatal(err)
	}
	if _, _, err := conn.Read(t.Context()); err == nil {
		t.Fatal("an oversized frame was accepted")
	}
}

func TestOtherWebsitesCannotConnect(t *testing.T) {
	s := start(t, echo)
	_, response, err := websocket.Dial(t.Context(), "ws://"+s.listener.Addr().String()+"/connect",
		&websocket.DialOptions{HTTPHeader: http.Header{"Origin": {"https://evil.example"}}})
	if err == nil || response.StatusCode != http.StatusForbidden {
		t.Fatalf("got %v, want a refusal", err)
	}
}

func TestTakenPortFallsBack(t *testing.T) {
	first := start(t, echo)
	second, err := Listen(first.listener.Addr().String(), testPage, echo)
	if err != nil {
		t.Fatal(err)
	}
	defer second.listener.Close()
	if second.Port() == first.Port() || second.Port() == 0 {
		t.Fatalf("second server is on port %d", second.Port())
	}
}

func TestCloseEndsConnections(t *testing.T) {
	ended := make(chan error, 1)
	s, err := Listen("127.0.0.1:0", testPage, func(ctx context.Context, link secure.Link, _ string) error {
		_, err := link.Read(ctx)
		ended <- err
		return err
	})
	if err != nil {
		t.Fatal(err)
	}
	go s.Run()
	conn, _, err := websocket.Dial(t.Context(), "ws://"+s.listener.Addr().String()+"/connect", nil)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.CloseNow()
	if err := s.Close(); err != nil {
		t.Fatal(err)
	}
	select {
	case err := <-ended:
		if err == nil {
			t.Fatal("the connection ended without an error")
		}
	case <-time.After(10 * time.Second):
		t.Fatal("the connection is still open")
	}
}

func TestAddressesAreThisPCs(t *testing.T) {
	found, err := Addresses()
	if err != nil {
		t.Fatal(err)
	}
	own, err := net.InterfaceAddrs()
	if err != nil {
		t.Fatal(err)
	}
	for _, address := range found {
		ip := netip.MustParseAddr(address.IP)
		known := false
		for _, o := range own {
			prefix, err := netip.ParsePrefix(o.String())
			known = known || (err == nil && prefix.Addr() == ip)
		}
		if !known || address.Network == "" {
			t.Errorf("%+v is not an address of this PC", address)
		}
	}
	t.Logf("%+v", found)
}

func TestPageIsServed(t *testing.T) {
	s := start(t, echo)
	response, err := http.Get("http://" + s.listener.Addr().String() + "/")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	if body, err := io.ReadAll(response.Body); err != nil || !strings.Contains(string(body), "Glide") {
		t.Fatalf("got %q, %v", body, err)
	}
}
