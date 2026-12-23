package config

// Данный файл storage.go проверяет, где лежат база и ключи poisq. Их место — отдельная от Navidrome папка:
// Navidrome разбирает аудиофайлы, и его взлом не должен раскрывать мастер-ключ и ключи защищённого канала.

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
)

// masterKeyFile создаёт security.NewKeyCipher рядом с базой poisq.
const masterKeyFile = ".poisq_master_key"

// CheckStorage вызывается до открытия базы poisq. Ошибка означает, что новая папка пуста, а прежняя база осталась
// у Navidrome: запуск молча создал бы пустую базу и новые ключи. warning — ключи всё ещё доступны Navidrome.
func CheckStorage(poisqDBPath, navidromeDBPath string) (warning string, err error) {
	poisqDir, navDir := filepath.Dir(poisqDBPath), filepath.Dir(navidromeDBPath)
	if sameDir(poisqDir, navDir) {
		return fmt.Sprintf("база и ключи poisq лежат в папке Navidrome (%s): вынесите их в отдельную папку (POISQ_DB_PATH)", navDir), nil
	}
	current, err := exists(poisqDBPath)
	if err != nil {
		return "", err
	}
	if !current {
		old := filepath.Join(navDir, filepath.Base(poisqDBPath))
		left, err := exists(old)
		if err != nil {
			return "", err
		}
		if left {
			return "", fmt.Errorf("в %s базы ещё нет, а прежняя осталась в %s: перенесите её вместе с ключами или верните прежний POISQ_DB_PATH", poisqDir, old)
		}
	}
	for _, name := range []string{masterKeyFile, "secure-transport"} {
		if left, err := exists(filepath.Join(navDir, name)); err == nil && left {
			return fmt.Sprintf("в папке Navidrome остались ключи poisq (%s): уберите их оттуда", filepath.Join(navDir, name)), nil
		}
	}
	return "", nil
}

func sameDir(a, b string) bool {
	ai, errA := os.Stat(a)
	bi, errB := os.Stat(b)
	if errA == nil && errB == nil {
		return os.SameFile(ai, bi)
	}
	return filepath.Clean(a) == filepath.Clean(b)
}

func exists(path string) (bool, error) {
	_, err := os.Lstat(path)
	if errors.Is(err, fs.ErrNotExist) {
		return false, nil
	}
	return err == nil, err
}
