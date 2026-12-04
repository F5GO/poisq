package admin

// Данный файл key_check.go проверяет новый ключ ИИ до сохранения: опечатка видна сразу, а не через час в задачах.
// Запрашивается бесплатный список моделей, лимиты ключа не расходуются.

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net/http"
	"time"
)

var errKeyRejected = errors.New("Сервис не принял этот ключ. Проверьте, что он скопирован целиком и не отозван.")

// keyCheckURLs — адреса проверки; изменяются только в тестах.
var keyCheckURLs = map[string]string{
	"groq":   "https://api.groq.com/openai/v1/models",
	"gemini": "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1",
}

var keyCheckClient = &http.Client{
	Timeout: 8 * time.Second,
	// Ключ уходит только на указанный адрес.
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

// checkAPIKey возвращает errKeyRejected, если сервис отверг ключ; checked=false — проверить не удалось или нечем.
func checkAPIKey(ctx context.Context, provider, key string) (checked bool, err error) {
	url, ok := keyCheckURLs[provider]
	if !ok {
		return false, nil
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return false, nil
	}
	if provider == "gemini" {
		req.Header.Set("x-goog-api-key", key)
	} else {
		req.Header.Set("Authorization", "Bearer "+key)
	}
	resp, err := keyCheckClient.Do(req)
	if err != nil { // нет связи с сервисом: это не повод не сохранять ключ
		return false, nil
	}
	defer resp.Body.Close()
	body, _ := io.ReadAll(io.LimitReader(resp.Body, 64<<10))
	switch {
	case resp.StatusCode == http.StatusOK, resp.StatusCode == http.StatusTooManyRequests:
		return true, nil
	case resp.StatusCode == http.StatusUnauthorized, provider == "gemini" && resp.StatusCode == http.StatusBadRequest && bytes.Contains(body, []byte("API_KEY_INVALID")):
		return true, errKeyRejected
	}
	return false, nil // прочие 400, 403 и 5xx зависят от страны и сбоев, а не от ключа
}
