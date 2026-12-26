package share

import (
	"path"
	"slices"
	"strings"
	"unicode"
)

const maxNameRunes = 150

var reservedNames = []string{
	"CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$",
	"COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9", "COM¹", "COM²", "COM³",
	"LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9", "LPT¹", "LPT²", "LPT³",
}

// cleanName turns a file name sent by a phone into one that is safe to create
// on Windows. It never returns a path.
func cleanName(name string) string {
	name = path.Base(strings.ReplaceAll(name, `\`, "/"))
	name = strings.Map(func(r rune) rune {
		switch {
		case r == unicode.ReplacementChar, unicode.In(r, unicode.Cc, unicode.Cf):
			return -1
		case strings.ContainsRune(`<>:"/\|?*`, r):
			return '_'
		}
		return r
	}, name)
	name = trimEnd(strings.TrimSpace(name))

	stem, ext := splitExt(name)
	if extra := len([]rune(stem)) + len([]rune(ext)) - maxNameRunes; extra > 0 {
		runes := []rune(stem)
		stem = trimEnd(string(runes[:max(1, len(runes)-extra)]))
		name = stem + ext
	}
	if name == "" {
		return "file"
	}
	device, _, _ := strings.Cut(name, ".")
	if slices.Contains(reservedNames, strings.ToUpper(strings.TrimSpace(device))) {
		return "_" + name
	}
	return name
}

// trimEnd drops the dots and spaces Windows does not allow at the end.
func trimEnd(name string) string {
	return strings.TrimRightFunc(name, func(r rune) bool { return r == '.' || unicode.IsSpace(r) })
}

func splitExt(name string) (stem, ext string) {
	ext = path.Ext(name)
	if ext == name || len([]rune(ext)) > 20 {
		return name, ""
	}
	return strings.TrimSuffix(name, ext), ext
}

// cleanLabel shortens a phone's name to something fit for a button.
func cleanLabel(label string) string {
	label = strings.Join(strings.Fields(strings.Map(func(r rune) rune {
		if r == unicode.ReplacementChar || unicode.In(r, unicode.Cf) || (unicode.IsControl(r) && !unicode.IsSpace(r)) {
			return -1
		}
		return r
	}, label)), " ")
	if runes := []rune(label); len(runes) > 40 {
		label = strings.TrimSpace(string(runes[:40]))
	}
	return label
}

var folders = map[string][]string{
	"Photos":    {".jpg", ".jpeg", ".png", ".gif", ".webp", ".heic", ".heif", ".avif", ".bmp", ".svg", ".dng"},
	"Videos":    {".mp4", ".mkv", ".mov", ".webm", ".3gp", ".avi", ".m4v"},
	"Music":     {".mp3", ".m4a", ".wav", ".flac", ".ogg", ".opus", ".aac", ".amr"},
	"Documents": {".pdf", ".doc", ".docx", ".xls", ".xlsx", ".ppt", ".pptx", ".txt", ".md", ".csv", ".odt", ".ods", ".epub"},
}

// folderFor picks the folder a received file is sorted into.
func folderFor(name string) string {
	_, ext := splitExt(name)
	for folder, extensions := range folders {
		if slices.Contains(extensions, strings.ToLower(ext)) {
			return folder
		}
	}
	return "Other"
}
