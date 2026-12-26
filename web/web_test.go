package web

import (
	"net/http"
	"net/http/httptest"
	"strings"
	"testing"
)

func TestPages(t *testing.T) {
	for _, name := range []string{"desktop", "phone"} {
		page, err := Page(name, map[string]string{"/license.txt": "GPL"})
		if err != nil {
			t.Fatal(err)
		}
		for path, want := range map[string]string{"/": "<title>Glide</title>", "/shared/feed.js": "export", "/license.txt": "GPL"} {
			w := httptest.NewRecorder()
			page.ServeHTTP(w, httptest.NewRequest(http.MethodGet, path, nil))
			if w.Code != http.StatusOK || !strings.Contains(w.Body.String(), want) {
				t.Errorf("%s%s: status %d, no %q", name, path, w.Code, want)
			}
			csp := w.Header().Get("Content-Security-Policy")
			if !strings.HasPrefix(csp, "default-src 'none'") || strings.Contains(csp, "unsafe") {
				t.Errorf("%s%s: policy is %q", name, path, csp)
			}
		}
	}
}
