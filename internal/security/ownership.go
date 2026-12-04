package security

// Данный файл ownership.go делает новые файлы и папки медиатеки такими же, как соседние.
// Сервис в контейнере обычно работает от root, а пользователь должен по-прежнему управлять своими файлами.
// Если права папки заданы ACL (TrueNAS, SMB), их наследует сама файловая система: файлы создаются
// с полными правами до umask и не получают chmod — иначе chmod урезает унаследованный ACL до «только чтение».

import (
	"crypto/rand"
	"encoding/hex"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
)

// CreateTemp работает как os.CreateTemp, но с правами 0666 до umask (а не 0600): новый файл
// наследует ACL папки целиком, как файл, созданный пользователем по SMB.
func CreateTemp(dir, pattern string) (*os.File, error) {
	prefix, suffix := pattern, ""
	if i := strings.LastIndex(pattern, "*"); i >= 0 {
		prefix, suffix = pattern[:i], pattern[i+1:]
	}
	if strings.ContainsRune(prefix+suffix, os.PathSeparator) {
		return nil, errors.New("pattern contains path separator")
	}
	for try := 0; try < 100; try++ {
		var b [8]byte
		if _, err := rand.Read(b[:]); err != nil {
			return nil, err
		}
		f, err := os.OpenFile(filepath.Join(dir, prefix+hex.EncodeToString(b[:])+suffix), os.O_RDWR|os.O_CREATE|os.O_EXCL, 0o666)
		if !errors.Is(err, fs.ErrExist) {
			return f, err
		}
	}
	return nil, errors.New("не удалось подобрать имя временного файла")
}

// KeepMode задаёт права файла, если папка не управляется ACL. В папке с ACL права уже унаследованы.
func KeepMode(path string, mode fs.FileMode) error {
	if ManagedByACL(filepath.Dir(path)) {
		return nil
	}
	return os.Chmod(path, mode.Perm())
}

// AdoptOwnership готовит временный файл к замене target: права и владелец берутся у target,
// а для нового файла — у его папки (права без бита исполнения). Работает по возможности: ошибка
// смены владельца (не root, NFS с root_squash) не мешает записи.
func AdoptOwnership(tmpPath, targetPath string) {
	dirPath := filepath.Dir(targetPath)
	if info, err := os.Lstat(targetPath); err == nil && info.Mode().IsRegular() {
		_ = KeepMode(tmpPath, info.Mode())
		chownLike(tmpPath, info)
		return
	}
	if dir, err := os.Stat(dirPath); err == nil && dir.IsDir() {
		_ = KeepMode(tmpPath, NewFileMode(dir.Mode()))
		chownLike(tmpPath, dir)
	}
}

// AdoptOwner передаёт path владельца ref, не трогая права.
func AdoptOwner(path, ref string) {
	if info, err := os.Lstat(ref); err == nil {
		chownLike(path, info)
	}
}

// AdoptDir делает новую папку такой же, как её родитель: те же права (без ACL) и владелец.
func AdoptDir(dir string) {
	parentPath := filepath.Dir(dir)
	parent, err := os.Stat(parentPath)
	if err != nil || !parent.IsDir() {
		return
	}
	if !ManagedByACL(parentPath) {
		_ = os.Chmod(dir, parent.Mode().Perm())
	}
	chownLike(dir, parent)
}

// NewFileMode — права нового файла в папке с правами dirMode: те же, но без исполнения (0775 → 0664).
func NewFileMode(dirMode fs.FileMode) fs.FileMode {
	mode := dirMode.Perm() &^ 0o111
	if mode&0o600 != 0o600 {
		mode |= 0o600 // владелец всегда может читать и писать
	}
	return mode
}
