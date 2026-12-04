package securetransport

import (
	"errors"
	"sync"
	"time"
)

// Installation — включённость Secure Transport, внешний адрес и ключи установки, общие для прокси и панели Studio.
// Ключи создаются только при первом включении и сохраняются при выключении, чтобы QR не менялся.
type Installation struct {
	dir string

	mu      sync.RWMutex
	enabled bool
	origin  string
	keys    *KeyStore
	// generation растёт при каждом выключении и сбросе ключей: сессии прежнего поколения больше не принимаются.
	generation uint64
}

// NewInstallation готовит состояние; dir — папка ключей (создаётся при первом включении).
func NewInstallation(dir string) *Installation { return &Installation{dir: dir} }

// Configure проверяет и применяет настройки. Включение требует корректного внешнего HTTPS-адреса.
// При ошибке прежнее состояние не меняется.
func (i *Installation) Configure(enabled bool, publicOrigin string, now time.Time) error {
	origin := ""
	if publicOrigin != "" {
		canonical, err := CanonicalOrigin(publicOrigin)
		if err != nil {
			return err
		}
		origin = canonical
	}
	if enabled && origin == "" {
		return errors.New("secure transport requires a public HTTPS origin")
	}
	i.mu.Lock()
	defer i.mu.Unlock()
	if enabled && i.keys == nil {
		keys, err := OpenKeyStore(i.dir, now)
		if err != nil {
			return err
		}
		i.keys = keys
	}
	if i.enabled && !enabled {
		i.generation++
	}
	i.enabled, i.origin = enabled, origin
	return nil
}

// State возвращает настройки и ключи; keys — nil, пока Secure Transport ни разу не включали.
func (i *Installation) State() (enabled bool, origin string, keys *KeyStore) {
	if i == nil {
		return false, "", nil
	}
	i.mu.RLock()
	defer i.mu.RUnlock()
	return i.enabled, i.origin, i.keys
}

// Generation — номер поколения сессий; меняется, когда Secure Transport выключают или сбрасывают ключи.
func (i *Installation) Generation() uint64 {
	i.mu.RLock()
	defer i.mu.RUnlock()
	return i.generation
}

// ErrNoKeys — ключей ещё нет: Secure Transport ни разу не включали.
var ErrNoKeys = errors.New("secure transport: keys are not created")

// ResetKeys заменяет корневой, рабочие ключи и ключ билетов новыми: прежние QR, сертификаты, сессии и билеты больше
// не действуют. Номер установки сохраняется. При ошибке остаются прежние ключи. Устройства отзывает вызывающий —
// после этого вызова, чтобы вход, начатый в старой сессии, не пережил сброс.
func (i *Installation) ResetKeys(now time.Time) error {
	i.mu.Lock()
	defer i.mu.Unlock()
	if i.keys == nil {
		return ErrNoKeys
	}
	keys, err := i.keys.replacement(now)
	if err != nil {
		return err
	}
	i.keys = keys
	i.generation++
	return nil
}

// Rotate обновляет рабочие ключи, если они уже созданы. Блокировка не даёт записать прежние ключи поверх сброшенных.
func (i *Installation) Rotate(now time.Time) error {
	i.mu.RLock()
	defer i.mu.RUnlock()
	if i.keys == nil {
		return nil
	}
	_, err := i.keys.Rotate(now)
	return err
}
