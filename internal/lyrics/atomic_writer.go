// Package lyrics предоставляет систему поиска, ранжирования и сохранения текстов песен (Lyrics)
// по 4 мировым и региональным источникам (LRCLIB, Яндекс Музыка, NetEase, Genius).
//
// Данный файл atomic_writer.go реализует безопасную атомарную запись файла .lrc
// рядом с исходным аудиофайлом в папке /music (через временный файл .poisq_tmp_*.lrc и os.Rename),
// чтобы музыкальный сервер Navidrome автоматически подхватывал синхронизированный текст.
package lyrics

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"

	"github.com/F5GO/poisq/internal/security"
)

// PathResolverFunc определяет сигнатуру функции сопоставления пути к реальному файлу на диске.
type PathResolverFunc func(musicRoot, targetPath string) string

// AtomicLRCWriter безопасно записывает .lrc файлы рядом с аудиофайлами медиатеки.
type AtomicLRCWriter struct {
	guard    *security.PathGuard
	resolver PathResolverFunc
}

// NewAtomicLRCWriter создает экземпляр атомарного писателя .lrc файлов.
func NewAtomicLRCWriter(guard *security.PathGuard) *AtomicLRCWriter {
	return &AtomicLRCWriter{guard: guard}
}

// SetResolver подключает функцию поиска реального аудиофайла на диске при расхождениях путей.
func (w *AtomicLRCWriter) SetResolver(resolver PathResolverFunc) {
	w.resolver = resolver
}

// WriteForAudioFile вычисляет путь <audio_filename>.lrc рядом с аудиофайлом,
// разрешает путь к физическому файлу на диске при расхождениях между Navidrome и файловой системой,
// проверяет путь через PathGuard и атомарно записывает содержимое.
func (w *AtomicLRCWriter) WriteForAudioFile(audioFilePath string, lrcContent string) (string, error) {
	content := strings.TrimSpace(lrcContent)
	if content == "" {
		return "", fmt.Errorf("пустое содержимое текста не может быть записано в .lrc")
	}

	root := ""
	if w.guard != nil {
		root = w.guard.Root()
	}

	realAudioPath := audioFilePath
	if w.resolver != nil {
		if found := w.resolver(root, audioFilePath); found != "" {
			realAudioPath = found
		}
	}

	ext := filepath.Ext(realAudioPath)
	targetLrc := strings.TrimSuffix(realAudioPath, ext) + ".lrc"

	safeTarget, err := w.guard.ValidateTarget(targetLrc, true)
	if err != nil {
		return "", err
	}

	dir := filepath.Dir(safeTarget)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return "", fmt.Errorf("ошибка создания директории для .lrc: %w", err)
	}

	tmpFile, err := security.CreateTemp(dir, ".poisq_tmp_*.lrc")
	if err != nil {
		return "", fmt.Errorf("ошибка создания временного .lrc файла: %w", err)
	}
	tmpPath := tmpFile.Name()

	// Записываем с пометкой Studio и завершающим переводом строки в UTF-8
	payload := []byte(MarkStudioLRC(content) + "\n")
	_, writeErr := tmpFile.Write(payload)
	closeErr := tmpFile.Close()
	security.AdoptOwnership(tmpPath, safeTarget)
	if writeErr != nil || closeErr != nil {
		_ = os.Remove(tmpPath)
		if writeErr != nil {
			return "", fmt.Errorf("ошибка записи временного .lrc файла: %w", writeErr)
		}
		return "", fmt.Errorf("ошибка закрытия временного .lrc файла: %w", closeErr)
	}

	if err := os.Rename(tmpPath, safeTarget); err != nil {
		_ = os.Remove(tmpPath)
		return "", fmt.Errorf("ошибка атомарного переименования .lrc файла: %w", err)
	}

	return safeTarget, nil
}

// StudioLRCMarker — стандартная строка LRC «чем создан файл». Плееры её не показывают, а Studio по ней узнаёт
// свои .lrc даже после очистки базы и не путает их с файлами пользователя.
const StudioLRCMarker = "[re:poisq Studio]"

// HasStudioMarker сообщает, записан ли .lrc самой Studio.
func HasStudioMarker(content string) bool {
	for _, line := range strings.Split(content, "\n") {
		if strings.TrimSpace(line) == StudioLRCMarker {
			return true
		}
	}
	return false
}

// MarkStudioLRC добавляет пометку Studio в начало текста, если её ещё нет.
func MarkStudioLRC(content string) string {
	content = strings.TrimSpace(content)
	if HasStudioMarker(content) {
		return content
	}
	return StudioLRCMarker + "\n" + content
}

// StripStudioMarker убирает пометку Studio: в базе и редакторе хранится только сам текст.
func StripStudioMarker(content string) string {
	lines := strings.Split(content, "\n")
	kept := lines[:0]
	for _, line := range lines {
		if strings.TrimSpace(line) != StudioLRCMarker {
			kept = append(kept, line)
		}
	}
	return strings.TrimSpace(strings.Join(kept, "\n"))
}

// lrcTarget возвращает проверенный PathGuard путь <audio_filename>.lrc для аудиофайла.
func (w *AtomicLRCWriter) lrcTarget(audioFilePath string) (string, error) {
	if w.guard == nil {
		return "", fmt.Errorf("папка с музыкой не настроена")
	}
	realAudioPath := audioFilePath
	if w.resolver != nil {
		if found := w.resolver(w.guard.Root(), audioFilePath); found != "" {
			realAudioPath = found
		}
	}
	ext := filepath.Ext(realAudioPath)
	return w.guard.ValidateTarget(strings.TrimSuffix(realAudioPath, ext)+".lrc", true)
}

// DeleteForAudioFile безопасно удаляет файл <audio_filename>.lrc рядом с аудиофайлом, если он существует.
func (w *AtomicLRCWriter) DeleteForAudioFile(audioFilePath string) (string, error) {
	if strings.TrimSpace(audioFilePath) == "" {
		return "", nil
	}
	safeTarget, err := w.lrcTarget(audioFilePath)
	if err != nil {
		return "", err
	}
	if err := os.Remove(safeTarget); err != nil && !os.IsNotExist(err) {
		return safeTarget, fmt.Errorf("ошибка удаления .lrc файла: %w", err)
	}
	return safeTarget, nil
}

// ErrLRCChanged означает, что .lrc рядом с треком уже не тот, что записала Studio: его не трогаем.
var ErrLRCChanged = errors.New(".lrc изменён после записи Studio")

// maxLRCCompareBytes ограничивает чтение при сверке: настоящий .lrc на порядки меньше.
const maxLRCCompareBytes = 1 << 20

// DeleteIfUnchanged удаляет .lrc, только если в нём ровно expected (без учёта пробелов по краям).
// Отсутствующий файл не ошибка. Файл, который кто-то заменил или дописал, остаётся: возвращается ErrLRCChanged.
func (w *AtomicLRCWriter) DeleteIfUnchanged(audioFilePath, expected string) (bool, error) {
	if strings.TrimSpace(audioFilePath) == "" {
		return false, nil
	}
	safeTarget, err := w.lrcTarget(audioFilePath)
	if err != nil {
		return false, err
	}
	file, err := os.Open(safeTarget)
	if os.IsNotExist(err) {
		return false, nil
	}
	if err != nil {
		return false, err
	}
	data, err := io.ReadAll(io.LimitReader(file, maxLRCCompareBytes+1))
	_ = file.Close()
	if err != nil {
		return false, err
	}
	if len(data) > maxLRCCompareBytes || StripStudioMarker(string(data)) != StripStudioMarker(expected) {
		return false, ErrLRCChanged
	}
	if err := os.Remove(safeTarget); err != nil && !os.IsNotExist(err) {
		return false, err
	}
	return true, nil
}
