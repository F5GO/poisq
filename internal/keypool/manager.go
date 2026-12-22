// Package keypool управляет пулом API-ключей (Gemini, Groq, Yandex, Genius)
// с персистентной памятью в SQLite, равномерным распределением по алгоритму LRU
// и автоматической обработкой лимитов (65 сек cooldown и сброс дневных квот в полночь по PST).
//
// Данный файл manager.go реализует менеджер ротации ключей, шифрование при добавлении,
// расшифровку на лету при выдаче воркерам и классификацию ошибок внешних API.
package keypool

import (
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/security"
)

const (
	// CooldownRateLimitDuration — длительность минутного кулдауна при HTTP 429 (65 секунд по ТЗ).
	CooldownRateLimitDuration = 65 * time.Second
)

// LeasedKey содержит выданный воркеру расшифрованный ключ и его ID в базе данных.
type LeasedKey struct {
	ID       int64
	Provider string
	Label    string
	PlainKey string
	KeyMask  string
}

// Manager координирует безопасный доступ к пулу API-ключей.
type Manager struct {
	mu     sync.Mutex
	repo   *db.KeyRepository
	cipher *security.KeyCipher
	scopes map[string]map[int64]time.Time // вид работы → ключ → до какого времени отложен
}

// NewManager создает новый менеджер пула API-ключей.
// Ключи, не расшифрованные прошлым процессом, снова пробуются: мастер-ключ меняется только перезапуском.
func NewManager(repo *db.KeyRepository, cipher *security.KeyCipher) *Manager {
	if repo != nil {
		_ = repo.ResetDecryptErrors()
		_ = repo.SetProviderMask("navidrome", passwordMask) // прежние версии хранили начало и конец пароля
	}
	return &Manager{
		repo:   repo,
		cipher: cipher,
		scopes: make(map[string]map[int64]time.Time),
	}
}

// AddKey шифрует новый API-ключ и сохраняет его в таблицу api_keys.
func (m *Manager) AddKey(provider, label, plainKey string) (int64, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	cleanProvider := strings.ToLower(strings.TrimSpace(provider))
	cleanKey := strings.TrimSpace(plainKey)
	cleanLabel := strings.TrimSpace(label)
	if !validProvider(cleanProvider) || cleanKey == "" || len(cleanKey) > 8<<10 || len(cleanLabel) > 128 || strings.ContainsAny(cleanKey, "\r\n\x00") {
		return 0, errors.New("некорректный провайдер, метка или API-ключ")
	}

	encrypted, err := m.cipher.Encrypt(cleanKey)
	if err != nil {
		return 0, err
	}
	mask := security.MaskKey(cleanKey)
	if cleanProvider == "navidrome" {
		mask = passwordMask
	}
	return m.repo.AddKey(cleanProvider, cleanLabel, encrypted, mask)
}

// passwordMask — вместо маски для пароля: в отличие от ключа API, человек мог взять его из слов.
const passwordMask = "••••••••"

func validProvider(value string) bool {
	switch value {
	case "gemini", "groq", "yandex", "genius", "music_assistant", "acoustid", "acoustid_user",
		"apple_music", "lastfm", "discogs", "tavily", "navidrome":
		return true
	default:
		return false
	}
}

// DeleteKey удаляет ключ из пула.
func (m *Manager) DeleteKey(id int64) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.repo.DeleteKey(id)
}

// ListKeys возвращает все ключи (в маскированном виде) для панели управления.
func (m *Manager) ListKeys() ([]db.APIKeyRecord, error) {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.repo.ListAll()
}

// Acquire выбирает следующий активный ключ провайдера по алгоритму LRU и расшифровывает его в памяти.
func (m *Manager) Acquire(provider string) (*LeasedKey, error) {
	return m.AcquireScope(provider, "", 0)
}

// AcquireExcluding выбирает следующий активный ключ провайдера по LRU, предпочитая ключ,
// отличный от excludeKeyID, если в пуле есть другие активные ключи.
func (m *Manager) AcquireExcluding(provider string, excludeKeyID int64) (*LeasedKey, error) {
	return m.AcquireScope(provider, "", excludeKeyID)
}

// AcquireScope работает как AcquireExcluding, но пропускает ключи, у которых исчерпан лимит этого вида работы.
// Если ключи есть, но все временно недоступны, возвращает *LimitError.
func (m *Manager) AcquireScope(provider, scope string, excludeKeyID int64) (*LeasedKey, error) {
	m.mu.Lock()
	defer m.mu.Unlock()

	cleanProvider := strings.ToLower(strings.TrimSpace(provider))
	for attempt := 0; attempt < 5; attempt++ {
		rec, err := m.repo.AcquireLRUKeyExcluding(cleanProvider, time.Now().Unix(), excludeKeyID, m.scopeBlocked(scope, time.Now())...)
		if err != nil {
			if errors.Is(err, db.ErrNoAvailableKeys) {
				if _, lim := m.limitState(cleanProvider, scope); lim != nil {
					return nil, lim
				}
			}
			return nil, err
		}

		plain, err := m.cipher.Decrypt(rec.KeyEncrypted)
		if err != nil {
			// Ключ цел, не подошёл мастер-ключ: не invalid навсегда, а до перезапуска с верным POISQ_SECRET_KEY.
			_ = m.repo.MarkStatus(rec.ID, "decrypt_error", 0, "ошибка расшифровки ключа: "+err.Error())
			excludeKeyID = rec.ID
			continue
		}

		return &LeasedKey{
			ID:       rec.ID,
			Provider: rec.Provider,
			Label:    rec.Label,
			PlainKey: plain,
			KeyMask:  rec.KeyMask,
		}, nil
	}
	return nil, db.ErrNoAvailableKeys
}

// ReportSuccess фиксирует успешное выполнение запроса с данным ключом.
func (m *Manager) ReportSuccess(keyID int64) {
	m.mu.Lock()
	defer m.mu.Unlock()
	_ = m.repo.MarkSuccess(keyID)
}

// ReportRateLimit429 переводит ключ в минутный cooldown на 65 секунд.
func (m *Manager) ReportRateLimit429(keyID int64, details string) {
	m.mu.Lock()
	defer m.mu.Unlock()

	until := time.Now().Add(CooldownRateLimitDuration).Unix()
	msg := "429 Too Many Requests (cooldown 65s)"
	if details != "" {
		msg += ": " + details
	}
	_ = m.repo.MarkStatus(keyID, "cooldown", until, msg)
}

// ReportUnavailable503 переводит ключ в короткий 20-секундный cooldown при перегрузке или временной недоступности (HTTP 503 / 502 / 504), фиксируя ошибку в статистике пула.
func (m *Manager) ReportUnavailable503(keyID int64, details string) {
	m.mu.Lock()
	defer m.mu.Unlock()

	until := time.Now().Add(20 * time.Second).Unix()
	msg := "503 Unavailable (высокая нагрузка / high demand)"
	if details != "" {
		msg += ": " + details
	}
	_ = m.repo.MarkStatus(keyID, "cooldown", until, msg)
}

// ReportDailyQuotaExhausted переводит ключ в статус exhausted_daily до сброса квоты в полночь по PST (~11:00 МСК).
func (m *Manager) ReportDailyQuotaExhausted(keyID int64, details string) {
	m.mu.Lock()
	defer m.mu.Unlock()

	until := NextPSTMidnight(time.Now()).Unix()
	msg := "RESOURCE_EXHAUSTED (дневная квота исчерпана до полуночи PST)"
	if details != "" {
		msg += ": " + details
	}
	_ = m.repo.MarkStatus(keyID, "exhausted_daily", until, msg)
}

// ReportInvalid переводит ключ в фатальный статус invalid (при ошибках 400 API_KEY_INVALID / 401 / 403).
func (m *Manager) ReportInvalid(keyID int64, httpCode int, details string) {
	m.mu.Lock()
	defer m.mu.Unlock()

	msg := fmt.Sprintf("Фатальная ошибка авторизации HTTP %d", httpCode)
	if details != "" {
		msg += ": " + details
	}
	_ = m.repo.MarkStatus(keyID, "invalid", 0, msg)
}

// HasKeys возвращает true, если для данного провайдера в пуле есть хотя бы один рабочий (не invalid) ключ.
func (m *Manager) HasKeys(provider string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()

	keys, err := m.repo.ListAll()
	if err != nil {
		return false
	}
	clean := strings.ToLower(strings.TrimSpace(provider))
	for _, k := range keys {
		if strings.ToLower(k.Provider) == clean && k.Status != "invalid" && k.Status != "decrypt_error" {
			return true
		}
	}
	return false
}

// NextRetryTimestamp возвращает время освобождения ближайшего ключа для провайдера.
func (m *Manager) NextRetryTimestamp(provider string) int64 {
	m.mu.Lock()
	defer m.mu.Unlock()

	ts := m.repo.NextAvailableTime(strings.ToLower(strings.TrimSpace(provider)))
	if ts <= 0 {
		return time.Now().Add(65 * time.Second).Unix()
	}
	return ts
}
