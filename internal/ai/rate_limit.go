// Package ai реализует облачные AI-пайплайны сервиса poisq.
//
// Данный файл rate_limit.go извлекает из ответов Groq и Gemini, какой лимит исчерпан и когда он восстановится.
package ai

import (
	"errors"
	"net/http"
	"regexp"
	"strconv"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/keypool"
)

// rateLimitError дополняет ошибку API сроком восстановления; текст ошибки не меняется.
type rateLimitError struct {
	error
	wait  time.Duration
	daily bool
}

func (e *rateLimitError) Unwrap() error { return e.error }

const maxRetryHint = 25 * time.Hour

var (
	retryHintPattern = regexp.MustCompile(`(?i)(?:try again in|retry in|"retryDelay":\s*")\s*((?:\d{1,9}(?:\.\d{1,9})?(?:ms|h|m|s))+)`)
	dailyPattern     = regexp.MustCompile(`(?i)per ?day|daily|\((?:tpd|rpd|aspd)\)`)
)

// withRateLimit добавляет к ошибке 429 срок восстановления из заголовка Retry-After или тела ответа.
func withRateLimit(err error, resp *http.Response, body []byte) error {
	if err == nil || resp.StatusCode != http.StatusTooManyRequests {
		return err
	}
	out := &rateLimitError{error: err, daily: dailyPattern.Match(body)}
	if sec, convErr := strconv.ParseFloat(strings.TrimSpace(resp.Header.Get("Retry-After")), 64); convErr == nil && sec > 0 {
		out.wait = time.Duration(min(sec, maxRetryHint.Seconds()) * float64(time.Second))
	}
	if hint := parseRetryHint(string(body)); hint > out.wait {
		out.wait = hint
	}
	return out
}

func parseRetryHint(text string) time.Duration {
	m := retryHintPattern.FindStringSubmatch(text)
	if m == nil {
		return 0
	}
	d, err := time.ParseDuration(m[1])
	if err != nil || d < 0 {
		return 0
	}
	return min(d, maxRetryHint)
}

// limitWait — сколько ждать восстановления лимита: по ответу сервиса, иначе осторожное значение по умолчанию.
func limitWait(err error) (wait time.Duration, daily bool) {
	var rl *rateLimitError
	if errors.As(err, &rl) {
		wait, daily = rl.wait, rl.daily
	} else if err != nil {
		wait, daily = parseRetryHint(err.Error()), isDailyRateLimitError(err)
	}
	if wait > 0 {
		return wait + 1500*time.Millisecond, daily
	}
	if daily {
		return 30 * time.Minute, true
	}
	return keypool.CooldownRateLimitDuration, false
}
