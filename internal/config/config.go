// Package config keeps the settings between runs.
package config

import (
	"encoding/json/v2"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"

	"golang.org/x/sys/windows"

	"github.com/Vorpilo/glide/internal/share"
)

const fileName = "settings.json"

// Folder returns where Glide keeps its own files. GLIDE_DATA overrides it.
func Folder() (string, error) {
	if folder := os.Getenv("GLIDE_DATA"); folder != "" {
		return folder, nil
	}
	base, err := os.UserConfigDir()
	if err != nil {
		return "", err
	}
	return filepath.Join(base, "Glide"), nil
}

func defaults() (share.Settings, error) {
	downloads, err := windows.KnownFolderPath(windows.FOLDERID_Downloads, windows.KF_FLAG_DEFAULT)
	if err != nil {
		return share.Settings{}, fmt.Errorf("find the Downloads folder: %w", err)
	}
	return share.Settings{SaveFolder: filepath.Join(downloads, "Glide"), AskPIN: true, AskApproval: true}, nil
}

// Load reads the settings in folder. Anything missing keeps its default.
func Load(folder string) (share.Settings, error) {
	settings, err := defaults()
	if err != nil {
		return settings, err
	}
	data, err := os.ReadFile(filepath.Join(folder, fileName))
	if errors.Is(err, fs.ErrNotExist) {
		return settings, nil
	}
	if err != nil {
		return settings, err
	}
	saved := settings
	if err := json.Unmarshal(data, &saved); err != nil {
		return settings, fmt.Errorf("read %s: %w", fileName, err)
	}
	if !filepath.IsAbs(saved.SaveFolder) {
		saved.SaveFolder = settings.SaveFolder
	}
	return saved, nil
}

// Save writes the settings in one step, so a crash never leaves half a file.
func Save(folder string, settings share.Settings) error {
	data, err := json.Marshal(settings)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(folder, 0o755); err != nil {
		return err
	}
	draft, err := os.CreateTemp(folder, fileName+".*")
	if err != nil {
		return err
	}
	_, err = draft.Write(data)
	if err = errors.Join(err, draft.Close()); err == nil {
		err = os.Rename(draft.Name(), filepath.Join(folder, fileName))
	}
	if err != nil {
		return errors.Join(err, os.Remove(draft.Name()))
	}
	return nil
}
