package sharing

import (
	"crypto/hmac"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"io/fs"
	"os"
	"path"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/F5GO/poisq/internal/security"
)

// Виды файлов в запросах read и digest.
const (
	FileAudio  byte = 0
	FileCover  byte = 1
	FileLyrics byte = 2

	maxCover  = 20 << 20
	maxLyrics = 1 << 20
)

var coverNames = []string{"cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "folder.jpeg", "folder.png",
	"front.jpg", "front.jpeg", "front.png"}

type sharedFile struct {
	*os.File
	size    int64
	version [16]byte
}

// openShared открывает обычный файл внутри медиатеки. Символические ссылки не допускаются ни в одной части пути:
// иначе ссылка вывела бы на файл, которого нет в списке раздачи.
func openShared(root *os.Root, rel string, limit int64, salt []byte) (*sharedFile, error) {
	if !filepath.IsLocal(rel) {
		return nil, errNotAllowed
	}
	var seen fs.FileInfo
	parts := strings.Split(filepath.Clean(rel), string(filepath.Separator))
	for i := range parts {
		info, err := root.Lstat(filepath.Join(parts[:i+1]...))
		if err != nil {
			return nil, err
		}
		if last := i == len(parts)-1; last && !info.Mode().IsRegular() || !last && !info.IsDir() {
			return nil, errNotAllowed
		}
		seen = info
	}
	// O_NONBLOCK: файл, подменённый каналом между проверкой и открытием, не подвесит запрос.
	f, err := root.OpenFile(rel, os.O_RDONLY|syscall.O_NONBLOCK, 0)
	if err != nil {
		return nil, err
	}
	info, err := f.Stat()
	if err != nil || !info.Mode().IsRegular() || !os.SameFile(seen, info) || info.Size() > limit {
		_ = f.Close()
		return nil, errNotAllowed
	}
	return &sharedFile{File: f, size: info.Size(), version: fileVersion(info, salt)}, nil
}

// unchanged сообщает, что открытый файл всё тот же: сверяется после чтения.
func (f *sharedFile) unchanged(salt []byte) bool {
	info, err := f.Stat()
	return err == nil && fileVersion(info, salt) == f.version
}

// fileVersion — размер, время изменения и inode под солью раздачи: получатель сравнивает версии, но не узнаёт их состава.
func fileVersion(info fs.FileInfo, salt []byte) (v [16]byte) {
	m := hmac.New(sha256.New, salt)
	_ = binary.Write(m, binary.BigEndian, []uint64{uint64(info.Size()), uint64(info.ModTime().UnixNano()), inode(info)})
	copy(v[:], m.Sum(nil))
	return v
}

// openKind открывает аудио или файл рядом с ним.
func openKind(root *os.Root, audio string, kind byte, salt []byte) (*sharedFile, error) {
	if !security.IsAudioFile(audio) {
		return nil, errNotAllowed
	}
	switch kind {
	case FileAudio:
		return openShared(root, audio, MaxFileSize, salt)
	case FileCover:
		name, err := findCover(root, filepath.Dir(audio))
		if err != nil {
			return nil, err
		}
		return openShared(root, name, maxCover, salt)
	case FileLyrics:
		return openShared(root, strings.TrimSuffix(audio, filepath.Ext(audio))+".lrc", maxLyrics, salt)
	default:
		return nil, errNotAllowed
	}
}

func findCover(root *os.Root, dir string) (string, error) {
	d, err := root.Open(dir)
	if err != nil {
		return "", err
	}
	defer d.Close()
	names, err := d.Readdirnames(-1)
	if err != nil {
		return "", err
	}
	for _, want := range coverNames {
		for _, name := range names {
			if strings.EqualFold(name, want) {
				return filepath.Join(dir, name), nil
			}
		}
	}
	return "", fs.ErrNotExist
}

func hasKind(root *os.Root, audio string, kind byte) bool {
	f, err := openKind(root, audio, kind, nil)
	if err != nil {
		return false
	}
	_ = f.Close()
	return true
}

func audioExt(name string) string { return strings.ToLower(path.Ext(filepath.ToSlash(name))) }

func missing(err error) bool { return errors.Is(err, fs.ErrNotExist) || errors.Is(err, errNotAllowed) }
