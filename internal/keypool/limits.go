// Package keypool управляет пулом API-ключей.
//
// Данный файл limits.go хранит исчерпанные лимиты ИИ и время их восстановления. У Groq лимиты текста и
// распознавания звука независимы, поэтому они учитываются отдельно и не блокируют ключ целиком.
package keypool

import (
	"errors"
	"fmt"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/db"
)

const (
	ScopeText  = "text"
	ScopeAudio = "audio"

	minLimitWait = 5 * time.Second
	maxLimitWait = 25 * time.Hour // дневной лимит плюс запас на часовой пояс

	overloadPrefix = "503"
)

// LimitError — ключи есть, но все временно исчерпаны: работу надо отложить до RetryAt, а не считать ошибкой.
type LimitError struct {
	Provider   string
	RetryAt    time.Time
	Overloaded bool // сервис перегружен или недоступен, а не исчерпан лимит
}

func (e *LimitError) Error() string {
	if e.Overloaded {
		return "сервис ИИ временно недоступен (" + e.Provider + ")"
	}
	return "лимит ИИ исчерпан (" + e.Provider + ")"
}

func (e *LimitError) Unwrap() error { return db.ErrNoAvailableKeys }

// AsLimit возвращает ошибку лимита из цепочки или nil.
func AsLimit(err error) *LimitError {
	var lim *LimitError
	if errors.As(err, &lim) {
		return lim
	}
	return nil
}

func boundLimitWait(d time.Duration) time.Duration {
	return min(max(d, minLimitWait), maxLimitWait)
}

// ReportScopeLimit откладывает ключ только для одного вида работы.
func (m *Manager) ReportScopeLimit(keyID int64, scope string, wait time.Duration, details string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.scopes[scope] == nil {
		m.scopes[scope] = make(map[int64]time.Time)
	}
	m.scopes[scope][keyID] = time.Now().Add(boundLimitWait(wait))
	_ = m.repo.RecordError(keyID, details)
}

// ReportLimit откладывает ключ целиком на срок, названный сервисом.
func (m *Manager) ReportLimit(keyID int64, wait time.Duration, details string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	status := "cooldown"
	if wait > time.Hour {
		status = "exhausted_daily"
	}
	_ = m.repo.MarkStatus(keyID, status, time.Now().Add(boundLimitWait(wait)).Unix(), details)
}

// scopeBlocked перечисляет ключи, отложенные для вида работы, и забывает истёкшие отметки.
func (m *Manager) scopeBlocked(scope string, now time.Time) []int64 {
	var ids []int64
	for id, until := range m.scopes[scope] {
		if now.Before(until) {
			ids = append(ids, id)
		} else {
			delete(m.scopes[scope], id)
		}
	}
	return ids
}

// limitState сообщает, есть ли рабочие ключи, и когда освободится ближайший (nil — свободен уже сейчас).
func (m *Manager) limitState(provider, scope string) (hasKeys bool, lim *LimitError) {
	keys, err := m.repo.ListAll()
	if err != nil {
		return false, nil
	}
	now := time.Now()
	for _, k := range keys {
		if strings.ToLower(k.Provider) != provider || k.Status == "invalid" || k.Status == "decrypt_error" {
			continue
		}
		hasKeys = true
		var until time.Time
		overloaded := false
		if k.Status != "active" {
			until = time.Unix(k.CooldownUntil, 0)
			overloaded = strings.HasPrefix(k.LastError, overloadPrefix)
		}
		if s := m.scopes[scope][k.ID]; s.After(until) {
			until, overloaded = s, false
		}
		if !until.After(now) {
			return true, nil
		}
		if lim == nil || until.Before(lim.RetryAt) {
			lim = &LimitError{Provider: provider, RetryAt: until, Overloaded: overloaded}
		}
	}
	return hasKeys, lim
}

// Limit возвращает лимит провайдера для вида работы или nil, если ключ свободен либо ключей нет.
func (m *Manager) Limit(provider, scope string) *LimitError {
	m.mu.Lock()
	defer m.mu.Unlock()
	_, lim := m.limitState(provider, scope)
	return lim
}

// TextLimit — лимит всех текстовых моделей сразу: nil, если хотя бы одна доступна.
func (m *Manager) TextLimit() *LimitError {
	m.mu.Lock()
	defer m.mu.Unlock()
	var first *LimitError
	for _, provider := range []string{"groq", "gemini"} {
		hasKeys, lim := m.limitState(provider, ScopeText)
		if hasKeys && lim == nil {
			return nil
		}
		if lim != nil && (first == nil || lim.RetryAt.Before(first.RetryAt)) {
			first = lim
		}
	}
	return first
}

// AudioLimit — лимит распознавания звука (Groq Whisper).
func (m *Manager) AudioLimit() *LimitError { return m.Limit("groq", ScopeAudio) }

// LimitOr превращает исчерпание попыток на лимитах в LimitError; прочие ошибки возвращает как есть.
func (m *Manager) LimitOr(provider, scope string, limited bool, err error) error {
	if !limited {
		return err
	}
	lim := m.Limit(provider, scope)
	if lim == nil { // в пуле остались непроверенные ключи
		lim = &LimitError{Provider: provider, RetryAt: time.Now().Add(15 * time.Second)}
	}
	return fmt.Errorf("%w: %v", lim, err)
}
