// Package web holds the two pages of Glide: the PC window and the phone page.
package web

import (
	"embed"
	"io/fs"
	"net/http"
)

// Files are the pages and what they share.
//
//go:embed desktop phone shared
var Files embed.FS

const policy = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' blob:; " +
	"connect-src 'self'; worker-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'"

// Page serves one of the pages, "desktop" or "phone", with the shared files
// and the given texts, such as licences, by path. Only files that came with
// Glide may run in it.
func Page(name string, texts map[string]string) (http.Handler, error) {
	page, err := fs.Sub(Files, name)
	if err != nil {
		return nil, err
	}
	mux := http.NewServeMux()
	mux.Handle("GET /", http.FileServerFS(page))
	mux.Handle("GET /shared/", http.FileServerFS(Files))
	for path, text := range texts {
		mux.HandleFunc("GET "+path, func(w http.ResponseWriter, _ *http.Request) {
			w.Header().Set("Content-Type", "text/plain; charset=utf-8")
			w.Write([]byte(text))
		})
	}
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		header := w.Header()
		header.Set("Content-Security-Policy", policy)
		header.Set("X-Content-Type-Options", "nosniff")
		header.Set("Referrer-Policy", "no-referrer")
		header.Set("Cache-Control", "no-store")
		mux.ServeHTTP(w, r)
	}), nil
}
