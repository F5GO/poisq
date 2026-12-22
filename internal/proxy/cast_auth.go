package proxy

// Данный файл cast_auth.go проверяет Subsonic-авторизацию для собственных эндпоинтов poisq (трансляция):
// параметры u/t/s, p или apiKey из запроса отправляются в Navidrome на /rest/ping. Navidrome — единственный источник правды о пользователях.
// Успешные проверки кешируются на 5 минут, чтобы опрос состояния не дёргал Navidrome каждый раз.

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"io"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

const navAuthTTL = 5 * time.Minute

type navidromeAuth struct {
	target *url.URL
	client *http.Client
	mu     sync.Mutex
	valid  map[string]time.Time // ключ — параметры авторизации, значение — до какого момента верим
}

func newNavidromeAuth(target *url.URL, transport http.RoundTripper) *navidromeAuth {
	return &navidromeAuth{target: target, client: &http.Client{Transport: transport, Timeout: 5 * time.Second}, valid: map[string]time.Time{}}
}

var authParams = []string{"u", "t", "s", "p", "apiKey", "jwt"}

// check возвращает имя, которое проверил Navidrome: права на песни определяются только по нему.
func (a *navidromeAuth) check(r *http.Request) (string, bool) {
	// До проверки входа тело ограничено для любого метода, а multipart не разбирается никогда:
	// ParseForm читает только urlencoded, FormValue запустил бы ParseMultipartForm на 32 МиБ.
	if r.Body != nil && r.Body != http.NoBody {
		r.Body = http.MaxBytesReader(nil, r.Body, 1<<20)
	}
	if r.Form == nil {
		_ = r.ParseForm()
	}
	params := url.Values{}
	q := r.URL.Query()
	for _, k := range append(append([]string(nil), authParams...), "v", "c") {
		if v := q.Get(k); v != "" {
			params.Set(k, v)
		} else if v := r.Form.Get(k); v != "" {
			params.Set(k, v)
		}
	}
	return a.verify(r.Context(), params)
}

// verifyNative спрашивает Navidrome, действителен ли токен веб-интерфейса. Успех кешируется как в verify.
func (a *navidromeAuth) verifyNative(req *http.Request) bool {
	token := req.Header.Get("X-ND-Authorization")
	if token == "" {
		return false
	}
	sum := sha256.Sum256([]byte(token))
	key := "native\x00" + string(sum[:])
	a.mu.Lock()
	until, ok := a.valid[key]
	a.mu.Unlock()
	if ok && time.Now().Before(until) {
		return true
	}
	check, err := http.NewRequestWithContext(req.Context(), http.MethodGet, a.target.JoinPath("api", "keepalive", "poisq").String(), nil)
	if err != nil {
		return false
	}
	check.Header.Set("X-ND-Authorization", token)
	resp, err := a.client.Do(check)
	if err != nil {
		return false
	}
	defer resp.Body.Close()
	_, _ = io.Copy(io.Discard, io.LimitReader(resp.Body, 1<<16))
	if resp.StatusCode != http.StatusOK {
		return false
	}
	a.remember(key)
	return true
}

func (a *navidromeAuth) remember(key string) {
	now := time.Now()
	a.mu.Lock()
	defer a.mu.Unlock()
	if len(a.valid) >= 1000 { // чистим просроченные; если всё ещё >= 1000, сбрасываем карту целиком
		for k, t := range a.valid {
			if now.After(t) {
				delete(a.valid, k)
			}
		}
		if len(a.valid) >= 1000 {
			clear(a.valid)
		}
	}
	a.valid[key] = now.Add(navAuthTTL)
}

// verify спрашивает Navidrome (/rest/ping), действительны ли данные входа из params, и возвращает проверенное имя.
// Успех кешируется на navAuthTTL по полному набору параметров входа.
func (a *navidromeAuth) verify(ctx context.Context, params url.Values) (string, bool) {
	parts := make([]string, len(authParams))
	for i, k := range authParams {
		parts[i] = params.Get(k)
	}
	key := strings.Join(parts, "\x00")
	if strings.Trim(key, "\x00") == "" {
		return "", false
	}

	now := time.Now()
	a.mu.Lock()
	until, ok := a.valid[key]
	a.mu.Unlock()
	if ok && now.Before(until) {
		return parts[0], true
	}

	ping := url.Values{}
	for _, k := range append(append([]string(nil), authParams...), "v", "c") {
		if v := params.Get(k); v != "" {
			ping.Set(k, v)
		}
	}
	if ping.Get("v") == "" {
		ping.Set("v", "1.16.1")
	}
	if ping.Get("c") == "" {
		ping.Set("c", "poisq")
	}
	ping.Set("f", "json")
	u := a.target.JoinPath("rest", "ping")
	u.RawQuery = ping.Encode()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, u.String(), nil)
	if err != nil {
		return "", false
	}
	resp, err := a.client.Do(req)
	if err != nil {
		return "", false
	}
	defer resp.Body.Close()
	var body struct {
		R struct {
			Status string `json:"status"`
		} `json:"subsonic-response"`
	}
	if json.NewDecoder(io.LimitReader(resp.Body, 1<<20)).Decode(&body) != nil || body.R.Status != "ok" {
		return "", false
	}

	a.remember(key)
	return parts[0], true
}
