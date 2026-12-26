package share

import (
	"path/filepath"
	"strings"
	"testing"
	"unicode/utf8"
)

func TestCleanName(t *testing.T) {
	for sent, want := range map[string]string{
		"photo.jpg":              "photo.jpg",
		"வணக்கம்.pdf":            "வணக்கம்.pdf",
		"../../Windows/evil.exe": "evil.exe",
		`C:\Users\me\secret.txt`: "secret.txt",
		"a<b>c:d|e?f*.txt":       "a_b_c_d_e_f_.txt",
		"CON":                    "_CON",
		"nul.txt":                "_nul.txt",
		"com1 .log":              "_com1 .log",
		"trailing. . ":           "trailing",
		"0\u00a0.":               "0",
		"..":                     "file",
		"":                       "file",
		"/":                      "_",
		"bell\a\u202egpj.exe":    "bellgpj.exe",
		".hidden":                ".hidden",
	} {
		if got := cleanName(sent); got != want {
			t.Errorf("cleanName(%q) = %q, want %q", sent, got, want)
		}
	}
}

func TestCleanNameKeepsExtensionOfLongNames(t *testing.T) {
	got := cleanName(strings.Repeat("ந", 500) + ".mp4")
	if utf8.RuneCountInString(got) != maxNameRunes || !strings.HasSuffix(got, ".mp4") {
		t.Fatalf("got %d runes ending in %q", utf8.RuneCountInString(got), got[len(got)-4:])
	}
}

func FuzzCleanName(f *testing.F) {
	for _, seed := range []string{"a.txt", `..\..\x`, "COM¹.txt", "a/b/..", "\x00", " . ", "C:evil", "x::$DATA"} {
		f.Add(seed)
	}
	f.Fuzz(func(t *testing.T, sent string) {
		got := cleanName(sent)
		if !filepath.IsLocal(got) || got != filepath.Base(got) || strings.ContainsAny(got, `<>:"/\|?*`) {
			t.Fatalf("cleanName(%q) = %q is not a safe file name", sent, got)
		}
		if again := cleanName(got); again != got {
			t.Fatalf("cleaning %q twice gives %q, then %q", sent, got, again)
		}
	})
}

func TestFolderFor(t *testing.T) {
	for name, want := range map[string]string{
		"IMG_1.JPG": "Photos", "clip.mp4": "Videos", "song.opus": "Music", "bill.pdf": "Documents", "app.apk": "Other", "README": "Other",
	} {
		if got := folderFor(name); got != want {
			t.Errorf("folderFor(%q) = %q, want %q", name, got, want)
		}
	}
}
