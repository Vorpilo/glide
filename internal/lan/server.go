package lan

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"time"

	"github.com/coder/websocket"

	"github.com/Vorpilo/glide/internal/secure"
)

const (
	// DefaultPort is tried first, so the firewall and the user see one port.
	DefaultPort = 47821

	maxConnections = 16
	pingEvery      = 10 * time.Second
	pingTimeout    = 30 * time.Second
)

// Serve handles one phone connection until it ends.
type Serve func(ctx context.Context, link secure.Link, address string) error

// Server is the small web server phones connect to.
type Server struct {
	listener net.Listener
	http     *http.Server
	hangUp   context.CancelFunc
}

// Listen opens the server on address, such as ":47821". When that port is
// taken it uses any free one.
func Listen(address string, page http.Handler, serve Serve) (*Server, error) {
	host, _, err := net.SplitHostPort(address)
	if err != nil {
		return nil, err
	}
	listener, err := net.Listen("tcp4", address)
	if err != nil {
		slog.Warn("the usual port is taken", "address", address, "error", err)
		listener, err = net.Listen("tcp4", net.JoinHostPort(host, "0"))
	}
	if err != nil {
		return nil, fmt.Errorf("open a port for the phone: %w", err)
	}

	ctx, hangUp := context.WithCancel(context.Background())
	s := &Server{listener: listener, hangUp: hangUp}
	s.http = &http.Server{
		Handler:           handler(page, serve),
		BaseContext:       func(net.Listener) context.Context { return ctx },
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       time.Minute,
		MaxHeaderBytes:    16 << 10,
	}
	return s, nil
}

// Port returns the port in use.
func (s *Server) Port() int { return s.listener.Addr().(*net.TCPAddr).Port }

// Run serves until Close is called.
func (s *Server) Run() error {
	if err := s.http.Serve(s.listener); !errors.Is(err, http.ErrServerClosed) {
		return err
	}
	return nil
}

// Close ends every connection and frees the port.
func (s *Server) Close() error {
	s.hangUp()
	return s.http.Close()
}

func handler(page http.Handler, serve Serve) http.Handler {
	mux := http.NewServeMux()
	mux.Handle("GET /", page)
	mux.Handle("GET /connect", connect(serve))
	return localOnly(mux)
}

// localOnly turns away anything from outside the local network. Asking for a
// plain IP address as host stops web pages elsewhere from reaching Glide
// through a domain name that points here.
func localOnly(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		from, fromErr := netip.ParseAddrPort(r.RemoteAddr)
		host, hostErr := netip.ParseAddrPort(r.Host)
		if fromErr != nil || hostErr != nil || !isLocal(from.Addr()) || !isLocal(host.Addr()) {
			http.Error(w, "Glide only works on your own network.", http.StatusForbidden)
			return
		}
		next.ServeHTTP(w, r)
	})
}

func isLocal(ip netip.Addr) bool {
	ip = ip.Unmap()
	return ip.IsPrivate() || ip.IsLoopback() || ip.IsLinkLocalUnicast()
}

func connect(serve Serve) http.Handler {
	free := make(chan struct{}, maxConnections)
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		select {
		case free <- struct{}{}:
			defer func() { <-free }()
		default:
			http.Error(w, "Too many connections.", http.StatusServiceUnavailable)
			return
		}
		// Accept also checks that the page asking came from this server.
		conn, err := websocket.Accept(w, r, nil)
		if err != nil {
			slog.Warn("refused a connection", "from", r.RemoteAddr, "error", err)
			return
		}
		defer conn.CloseNow()
		conn.SetReadLimit(secure.MaxFrame)

		ctx, cancel := context.WithCancelCause(r.Context())
		defer cancel(nil)
		go func() { cancel(keepAlive(ctx, conn)) }()

		address := netip.MustParseAddrPort(r.RemoteAddr).Addr().String()
		err = serve(ctx, link{conn}, address)
		slog.Info("a phone connection ended", "from", address, "reason", err)
	})
}

// keepAlive notices a phone that vanished without saying so.
func keepAlive(ctx context.Context, conn *websocket.Conn) error {
	for {
		select {
		case <-time.After(pingEvery):
		case <-ctx.Done():
			return nil
		}
		ping, cancel := context.WithTimeout(ctx, pingTimeout)
		err := conn.Ping(ping)
		cancel()
		if err != nil {
			return fmt.Errorf("the phone does not answer: %w", err)
		}
	}
}

// link carries a secure channel over a WebSocket.
type link struct{ conn *websocket.Conn }

func (l link) Read(ctx context.Context) ([]byte, error) {
	kind, message, err := l.conn.Read(ctx)
	if err == nil && kind != websocket.MessageBinary {
		return nil, errors.New("got a text message, want binary")
	}
	return message, err
}

func (l link) Write(ctx context.Context, message []byte) error {
	return l.conn.Write(ctx, websocket.MessageBinary, message)
}
