package secure

import (
	"context"
	"io"
	"slices"
	"sync"
)

// Pipe returns two connected in-memory links and a function that closes both.
func Pipe() (pc, phone Link, closeBoth func()) {
	up, down, done := make(chan []byte), make(chan []byte), make(chan struct{})
	return pipeEnd{in: up, out: down, done: done},
		pipeEnd{in: down, out: up, done: done},
		sync.OnceFunc(func() { close(done) })
}

type pipeEnd struct {
	in   <-chan []byte
	out  chan<- []byte
	done <-chan struct{}
}

func (p pipeEnd) Read(ctx context.Context) ([]byte, error) {
	select {
	case message := <-p.in:
		return message, nil
	case <-p.done:
		return nil, io.EOF
	case <-ctx.Done():
		return nil, context.Cause(ctx)
	}
}

func (p pipeEnd) Write(ctx context.Context, message []byte) error {
	select {
	case p.out <- slices.Clone(message):
		return nil
	case <-p.done:
		return io.ErrClosedPipe
	case <-ctx.Done():
		return context.Cause(ctx)
	}
}
