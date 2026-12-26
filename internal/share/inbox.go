package share

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
	"sync"

	"golang.org/x/sys/windows"
)

// partsFolder holds unfinished files. It is hidden and only exists while
// something is arriving.
const partsFolder = ".glide-parts"

// partsLock keeps one file from removing the folder while another one needs it.
var partsLock sync.Mutex

var (
	errOutOfOrder = errors.New("the file arrived out of order")
	errClosed     = errors.New("the transfer is closed")
	errNoSpace    = errors.New("there is not enough free space on the PC")
)

// incoming is one file on its way in from the phone. The part file sits inside
// the save folder, so finishing it is a rename and never a second copy.
type incoming struct {
	item *Item
	size int64

	mu       sync.Mutex
	root     *os.Root
	file     *os.File
	part     string
	received int64
	acked    int64
}

func openIncoming(saveDir string, item *Item) (*incoming, error) {
	if err := os.MkdirAll(saveDir, 0o755); err != nil {
		return nil, err
	}
	if err := checkSpace(saveDir, item.Size); err != nil {
		return nil, err
	}
	root, err := os.OpenRoot(saveDir)
	if err != nil {
		return nil, err
	}
	part := path.Join(partsFolder, item.ID.String()+".part")
	file, err := createPart(root, part)
	if err != nil {
		return nil, errors.Join(err, removeEmptyParts(root), root.Close())
	}
	return &incoming{item: item, size: item.Size, root: root, file: file, part: part}, nil
}

func createPart(root *os.Root, part string) (*os.File, error) {
	partsLock.Lock()
	defer partsLock.Unlock()
	if err := root.MkdirAll(partsFolder, 0o755); err != nil {
		return nil, err
	}
	logError("hide the folder for unfinished files", hide(filepath.Join(root.Name(), partsFolder)))
	return root.OpenFile(part, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
}

func hide(folder string) error {
	name, err := windows.UTF16PtrFromString(folder)
	if err != nil {
		return err
	}
	return windows.SetFileAttributes(name, windows.FILE_ATTRIBUTE_HIDDEN)
}

// removeEmptyParts removes the folder for unfinished files unless another file
// is still in it.
func removeEmptyParts(root *os.Root) error {
	partsLock.Lock()
	defer partsLock.Unlock()
	entries, err := fs.ReadDir(root.FS(), partsFolder)
	if errors.Is(err, fs.ErrNotExist) || len(entries) > 0 {
		return nil
	}
	if err != nil {
		return err
	}
	return root.Remove(partsFolder)
}

func checkSpace(dir string, need int64) error {
	name, err := windows.UTF16PtrFromString(dir)
	if err != nil {
		return err
	}
	var free uint64
	if err := windows.GetDiskFreeSpaceEx(name, &free, nil, nil); err != nil {
		return fmt.Errorf("check free space: %w", err)
	}
	if uint64(need) > free {
		return errNoSpace
	}
	return nil
}

// progress reports how much has arrived so far.
func (in *incoming) progress() int64 {
	in.mu.Lock()
	defer in.mu.Unlock()
	return in.received
}

// write adds one chunk and reports how much has arrived in total. After a
// reconnect the phone may repeat bytes that were already written, and those
// are skipped.
func (in *incoming) write(offset int64, chunk []byte) (int64, error) {
	in.mu.Lock()
	defer in.mu.Unlock()
	if in.file == nil {
		return 0, errClosed
	}
	end := offset + int64(len(chunk))
	if offset > in.received || end > in.size {
		return 0, errOutOfOrder
	}
	if end <= in.received {
		return in.received, nil
	}
	n, err := in.file.Write(chunk[in.received-offset:])
	in.received += int64(n)
	if errors.Is(err, windows.ERROR_DISK_FULL) || errors.Is(err, windows.ERROR_HANDLE_DISK_FULL) {
		return in.received, errNoSpace
	}
	return in.received, err
}

// finish moves the complete file to its final place and returns its full path.
func (in *incoming) finish() (string, error) {
	in.mu.Lock()
	defer in.mu.Unlock()
	if in.file == nil {
		return "", errClosed
	}
	if in.received != in.size {
		return "", errOutOfOrder
	}
	defer in.leave()
	err := errors.Join(in.file.Sync(), in.file.Close())
	in.file = nil
	if err != nil {
		return "", errors.Join(err, in.root.Remove(in.part))
	}
	name, err := in.place()
	if err != nil {
		return "", errors.Join(err, in.root.Remove(in.part))
	}
	return filepath.Join(in.root.Name(), filepath.FromSlash(name)), nil
}

// place claims a free name first, then renames over the empty claim, so an
// existing file can never be overwritten.
func (in *incoming) place() (string, error) {
	folder := folderFor(in.item.Name)
	if err := in.root.MkdirAll(folder, 0o755); err != nil {
		return "", err
	}
	stem, ext := splitExt(in.item.Name)
	for n := 1; ; n++ {
		name := path.Join(folder, in.item.Name)
		if n > 1 {
			name = path.Join(folder, fmt.Sprintf("%s (%d)%s", stem, n, ext))
		}
		claim, err := in.root.OpenFile(name, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644)
		if errors.Is(err, fs.ErrExist) {
			continue
		}
		if err != nil {
			return "", err
		}
		if err := claim.Close(); err != nil {
			return "", err
		}
		if err := in.root.Rename(in.part, name); err != nil {
			return "", errors.Join(err, in.root.Remove(name))
		}
		return name, nil
	}
}

// leave tidies up once the part file is gone. Trouble with that says nothing
// about the file itself, so it is only logged.
func (in *incoming) leave() {
	logError("tidy up the save folder", errors.Join(removeEmptyParts(in.root), in.root.Close()))
}

// discard drops a file that will not be finished.
func (in *incoming) discard() error {
	in.mu.Lock()
	defer in.mu.Unlock()
	if in.file == nil {
		return nil
	}
	defer in.leave()
	err := in.file.Close()
	in.file = nil
	return errors.Join(err, in.root.Remove(in.part))
}

// SweepParts removes what was left behind when the PC lost power mid-way.
func SweepParts(saveDir string) error {
	root, err := os.OpenRoot(saveDir)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	defer root.Close()
	entries, err := fs.ReadDir(root.FS(), partsFolder)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	for _, entry := range entries {
		if strings.HasSuffix(entry.Name(), ".part") {
			err = errors.Join(err, root.Remove(path.Join(partsFolder, entry.Name())))
		}
	}
	return errors.Join(err, removeEmptyParts(root))
}
