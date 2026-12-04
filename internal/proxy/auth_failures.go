package proxy

// Данный файл auth_failures.go ограничивает перебор паролей на публичном Subsonic-входе: Navidrome его не ограничивает.
// Неудача — ответ Subsonic с кодом 40. Удачные входы не считаются.

import (
	"bytes"
	"compress/gzip"
	"io"
	"net/http"
	"sync"
	"time"
)

const (
	maxAuthFailures  = 30
	authFailureWidth = 15 * time.Minute
	maxFailureKeys   = 8192
)

type failureCount struct {
	n     int
	until time.Time
}

type authFailures struct {
	mu sync.Mutex
	m  map[string]failureCount
}

func newAuthFailures() *authFailures { return &authFailures{m: make(map[string]failureCount)} }

func (a *authFailures) blocked(key string, now time.Time) bool {
	a.mu.Lock()
	defer a.mu.Unlock()
	c := a.m[key]
	return c.n >= maxAuthFailures && now.Before(c.until)
}

func (a *authFailures) add(key string, now time.Time) {
	if len(key) > 512 {
		key = key[:512]
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	c, ok := a.m[key]
	if !ok && len(a.m) >= maxFailureKeys {
		for k, old := range a.m {
			if !now.Before(old.until) {
				delete(a.m, k)
			}
		}
		for k := range a.m { // всё ещё полно: освобождаем место, а не закрываем вход остальным
			if len(a.m) < maxFailureKeys {
				break
			}
			delete(a.m, k)
		}
	}
	if !ok || !now.Before(c.until) {
		c = failureCount{until: now.Add(authFailureWidth)}
	}
	c.n++
	a.m[key] = c
}

// authSniffer запоминает начало ответа, чтобы узнать отказ во входе. Сам ответ не меняется и не задерживается.
type authSniffer struct {
	http.ResponseWriter
	head []byte
}

const sniffLimit = 1024

func (s *authSniffer) Write(p []byte) (int, error) {
	if room := sniffLimit - len(s.head); room > 0 {
		s.head = append(s.head, p[:min(room, len(p))]...)
	}
	return s.ResponseWriter.Write(p)
}

// Unwrap даёт http.ResponseController доступ к Flush исходного ответа.
func (s *authSniffer) Unwrap() http.ResponseWriter { return s.ResponseWriter }

func (s *authSniffer) rejected() bool {
	head := s.head
	if s.Header().Get("Content-Encoding") == "gzip" {
		zr, err := gzip.NewReader(bytes.NewReader(head))
		if err != nil {
			return false
		}
		head, _ = io.ReadAll(io.LimitReader(zr, sniffLimit)) // обрезанный хвост не важен
	}
	return bytes.Contains(head, []byte("failed")) &&
		(bytes.Contains(head, []byte(`"code":40`)) || bytes.Contains(head, []byte(`code="40"`)))
}
