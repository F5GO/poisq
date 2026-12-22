package proxy

// Данный файл auth_failures.go ограничивает перебор паролей на публичном Subsonic-входе: Navidrome его не ограничивает.
// Неудача — ответ Subsonic с кодом 40. Удачные входы не считаются.

import (
	"bytes"
	"compress/gzip"
	"context"
	"io"
	"net/http"
	"path"
	"strings"
	"sync"
	"time"
)

const (
	maxAuthFailures   = 30  // на пару «адрес + имя»
	maxClientFailures = 100 // на адрес по всем именам: перебор имён не обходит предел
	maxHintRefusals   = 300 // отказов «нужен защищённый вход» на адрес: перебор имён таких аккаунтов
	authFailureWidth  = 15 * time.Minute
	maxFailureKeys    = 8192
	knownPairTTL      = 24 * time.Hour
	loginSlotWait     = 10 * time.Second
	maxCallbackLen    = 64 // длиннее не бывает у настоящих клиентов, а отказ во входе он вытеснял бы из начала ответа
)

// loginGuard объединяет пределы на пару и на адрес. Попытки в полёте тоже занимают место: иначе залп
// одновременных запросов проходил бы, пока счётчики ещё нулевые.
type loginGuard struct {
	pairs, clients *authFailures

	mu      sync.Mutex
	pending map[string]int
	known   map[string]time.Time // пары, недавно вошедшие успешно: их не держат в очереди и не блокируют за соседей по адресу
}

func newLoginGuard() *loginGuard {
	return &loginGuard{pairs: newAuthFailures(maxAuthFailures), clients: newAuthFailures(maxClientFailures),
		pending: map[string]int{}, known: map[string]time.Time{}}
}

func pairKey(client, name string) string { return client + "\x00" + strings.ToLower(name) }

// loginAttempt — одна попытка входа; finish вызывается один или несколько раз, учитывается первый исход.
type loginAttempt struct {
	g            *loginGuard
	pair, client string
	held         bool
	counted      bool
}

// begin ждёт места для попытки. false — предел исчерпан.
func (g *loginGuard) begin(ctx context.Context, client, name string) (*loginAttempt, bool) {
	a := &loginAttempt{g: g, pair: pairKey(client, name), client: client}
	var deadline time.Time
	for {
		now := time.Now()
		pairLeft := g.pairs.left(a.pair, now)
		if pairLeft <= 0 {
			return nil, false
		}
		clientLeft := g.clients.left(client, now)
		g.mu.Lock()
		if now.Before(g.known[a.pair]) {
			g.mu.Unlock()
			return a, true
		}
		if clientLeft <= 0 {
			g.mu.Unlock()
			return nil, false
		}
		if g.pending[a.pair] < pairLeft && g.pending[client] < clientLeft {
			g.pending[a.pair]++
			g.pending[client]++
			a.held = true
			g.mu.Unlock()
			return a, true
		}
		g.mu.Unlock()

		if deadline.IsZero() {
			deadline = now.Add(loginSlotWait)
		} else if now.After(deadline) {
			return nil, false
		}
		select {
		case <-ctx.Done():
			return nil, false
		case <-time.After(20 * time.Millisecond):
		}
	}
}

func (a *loginAttempt) reject() {
	if a.counted {
		return
	}
	a.counted = true
	now := time.Now()
	a.g.pairs.add(a.pair, now)
	a.g.clients.add(a.client, now)
}

func (a *loginAttempt) accept() {
	g := a.g
	g.mu.Lock()
	defer g.mu.Unlock()
	now := time.Now()
	if len(g.known) >= maxFailureKeys {
		for k, until := range g.known {
			if !now.Before(until) {
				delete(g.known, k)
			}
		}
		for k := range g.known {
			if len(g.known) < maxFailureKeys {
				break
			}
			delete(g.known, k)
		}
	}
	g.known[a.pair] = now.Add(knownPairTTL)
}

// release освобождает место. Исход к этому моменту уже учтён, поэтому предел не проскакивает.
func (a *loginAttempt) release() {
	if !a.held {
		return
	}
	a.held = false
	g := a.g
	g.mu.Lock()
	defer g.mu.Unlock()
	for _, k := range []string{a.pair, a.client} {
		if g.pending[k]--; g.pending[k] <= 0 {
			delete(g.pending, k)
		}
	}
}

type failureCount struct {
	n     int
	until time.Time
}

type authFailures struct {
	limit int
	mu    sync.Mutex
	m     map[string]failureCount
}

func newAuthFailures(limit int) *authFailures {
	return &authFailures{limit: limit, m: make(map[string]failureCount)}
}

func (a *authFailures) blocked(key string, now time.Time) bool { return a.left(key, now) <= 0 }

// left — сколько неудач ещё допустимо в текущем окне.
func (a *authFailures) left(key string, now time.Time) int {
	key = failureKey(key)
	a.mu.Lock()
	defer a.mu.Unlock()
	c := a.m[key]
	if !now.Before(c.until) {
		return a.limit
	}
	return a.limit - c.n
}

func failureKey(key string) string { return key[:min(len(key), 512)] }

func (a *authFailures) add(key string, now time.Time) {
	key = failureKey(key)
	a.mu.Lock()
	defer a.mu.Unlock()
	c, ok := a.m[key]
	if !ok && len(a.m) >= maxFailureKeys {
		// Место освобождают истёкшие записи, затем незаблокированные. Действующую блокировку не удаляем никогда:
		// иначе заполнение таблицы выдуманными именами снимало бы блокировку с того, кто её заполняет.
		for k, old := range a.m {
			if !now.Before(old.until) {
				delete(a.m, k)
			}
		}
		for k, old := range a.m {
			if len(a.m) < maxFailureKeys {
				break
			}
			if old.n < a.limit {
				delete(a.m, k)
			}
		}
		if len(a.m) >= maxFailureKeys {
			return // таблица целиком из блокировок: новый ключ остаётся под пределом на адрес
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
	head      []byte
	attempt   *loginAttempt
	public    bool // метод отвечает без проверки входа: его успех ничего не доказывает
	headOnly  bool // клиент прислал HEAD: тело не отправляется, но для учёта читается
	mediaHead bool // HEAD к медиа: тела нет и у Navidrome, отказ виден только по типу ответа
	decided   bool
}

const sniffLimit = 1024

func (s *authSniffer) Write(p []byte) (int, error) {
	if room := sniffLimit - len(s.head); room > 0 {
		s.head = append(s.head, p[:min(room, len(p))]...)
	}
	if !s.decided { // длинный поток не должен занимать место до своего конца
		s.decided = true
		s.settle()
	}
	if s.headOnly {
		return len(p), nil
	}
	return s.ResponseWriter.Write(p)
}

// settle учитывает исход и освобождает место. Повторный вызов в конце ответа ловит отказ, пришедший частями.
func (s *authSniffer) settle() {
	if s.rejected() {
		s.attempt.reject()
	} else if s.accepted() {
		s.attempt.accept()
	}
	s.attempt.release()
}

// Unwrap даёт http.ResponseController доступ к Flush исходного ответа.
func (s *authSniffer) Unwrap() http.ResponseWriter { return s.ResponseWriter }

func (s *authSniffer) text() []byte {
	if s.Header().Get("Content-Encoding") != "gzip" {
		return s.head
	}
	zr, err := gzip.NewReader(bytes.NewReader(s.head))
	if err != nil {
		return nil
	}
	head, _ := io.ReadAll(io.LimitReader(zr, sniffLimit)) // обрезанный хвост не важен
	return head
}

func (s *authSniffer) rejected() bool {
	if s.mediaHead {
		ct := strings.ToLower(s.Header().Get("Content-Type"))
		return strings.Contains(ct, "xml") || strings.Contains(ct, "json") || strings.Contains(ct, "javascript")
	}
	head := s.text()
	return bytes.Contains(head, []byte("failed")) &&
		(bytes.Contains(head, []byte(`"code":40`)) || bytes.Contains(head, []byte(`code="40"`)))
}

func (s *authSniffer) accepted() bool {
	if s.public || s.mediaHead {
		return false
	}
	head := s.text()
	return bytes.Contains(head, []byte(`"status":"ok"`)) || bytes.Contains(head, []byte(`status="ok"`))
}

// isMediaMethod — методы, которые отдают файл: HEAD к ним нельзя превращать в GET, это чтение всего файла.
func isMediaMethod(p string) bool {
	switch strings.TrimSuffix(path.Base(p), ".view") {
	case "stream", "download", "getCoverArt", "getAvatar", "hls", "hls.m3u8", "getTranscodeStream":
		return true
	}
	return false
}
