package config

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/Vorpilo/glide/internal/share"
)

func TestFirstRunIsSafeByDefault(t *testing.T) {
	settings, err := Load(filepath.Join(t.TempDir(), "missing"))
	if err != nil {
		t.Fatal(err)
	}
	if !settings.AskPIN || !settings.AskApproval || filepath.Base(settings.SaveFolder) != "Glide" {
		t.Fatalf("got %+v", settings)
	}
}

func TestSettingsSurviveARestart(t *testing.T) {
	folder := filepath.Join(t.TempDir(), "new")
	want := share.Settings{SaveFolder: `D:\Shared`, AskApproval: true}
	for range 2 {
		if err := Save(folder, want); err != nil {
			t.Fatal(err)
		}
	}
	if got, err := Load(folder); err != nil || got != want {
		t.Fatalf("got %+v, %v", got, err)
	}
	if files, err := os.ReadDir(folder); err != nil || len(files) != 1 {
		t.Fatalf("left %v, %v", files, err)
	}
}

func TestBrokenSettingsFallBackToSafeOnes(t *testing.T) {
	folder := t.TempDir()
	if err := os.WriteFile(filepath.Join(folder, fileName), []byte(`{"askPin":false,`), 0o600); err != nil {
		t.Fatal(err)
	}
	if got, err := Load(folder); err == nil || !got.AskPIN {
		t.Fatalf("got %+v, %v", got, err)
	}
}
