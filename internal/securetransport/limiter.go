package securetransport

import (
	"sync"
	"time"
)

// rateLimiter — token bucket на ключ (адрес клиента, имя пользователя) с ограниченным числом ключей.
type rateLimiter struct {
	perMinute  float64
	burst      float64
	maxEntries int

	mu      sync.Mutex
	buckets map[string]*bucket
}

type bucket struct {
	tokens float64
	last   time.Time
}

func newRateLimiter(perMinute, burst float64, maxEntries int) *rateLimiter {
	return &rateLimiter{perMinute: perMinute, burst: burst, maxEntries: maxEntries, buckets: make(map[string]*bucket)}
}

func (l *rateLimiter) allow(key string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	b := l.buckets[key]
	if b == nil {
		if len(l.buckets) >= l.maxEntries {
			l.evict(now)
		}
		b = &bucket{tokens: l.burst, last: now}
		l.buckets[key] = b
	}
	// Часы могут пойти назад (коррекция NTP): отрицательный интервал не должен опустошать корзину.
	if elapsed := now.Sub(b.last); elapsed > 0 {
		b.tokens = min(l.burst, b.tokens+elapsed.Minutes()*l.perMinute)
		b.last = now
	}
	if b.tokens < 1 {
		return false
	}
	b.tokens--
	return true
}

// refund возвращает токен: успешная попытка не расходует предел на неудачи.
func (l *rateLimiter) refund(key string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if b := l.buckets[key]; b != nil {
		b.tokens = min(l.burst, b.tokens+1)
	}
}

// evict освобождает место для нового ключа. Полная (восстановившаяся) корзина никого не ограничивает и удаляется
// первой; если таких нет, удаляется самая полная. Так заполнение таблицы чужими ключами не закрывает вход
// остальным, а исчерпанные корзины, которые и есть ограничение, удаляются последними.
func (l *rateLimiter) evict(now time.Time) {
	victim, best := "", -1.0
	for k, b := range l.buckets {
		t := l.tokensAt(b, now)
		if t >= l.burst {
			delete(l.buckets, k)
			continue
		}
		if t > best {
			victim, best = k, t
		}
	}
	if len(l.buckets) >= l.maxEntries && victim != "" {
		delete(l.buckets, victim)
	}
}

// exhausted сообщает, не расходуя токен, что у ключа нет ни одного токена.
func (l *rateLimiter) exhausted(key string, now time.Time) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	b := l.buckets[key]
	return b != nil && l.tokensAt(b, now) < 1
}

func (l *rateLimiter) tokensAt(b *bucket, now time.Time) float64 {
	if elapsed := now.Sub(b.last); elapsed > 0 {
		return min(l.burst, b.tokens+elapsed.Minutes()*l.perMinute)
	}
	return b.tokens
}

// failedPairs помнит пары «адрес + аккаунт», у которых недавно была неудача или идёт попытка входа.
// При полной таблице удаляется самая старая запись: новую пару таблица не отвергает никогда.
type failedPairs struct {
	ttl time.Duration
	max int
	mu  sync.Mutex
	at  map[string]time.Time
}

func newFailedPairs(ttl time.Duration, max int) *failedPairs {
	return &failedPairs{ttl: ttl, max: max, at: make(map[string]time.Time)}
}

// claim атомарно занимает пару и сообщает, была ли она свободна (без неудачи и попытки в пределах ttl).
func (f *failedPairs) claim(pair string, now time.Time) bool {
	f.mu.Lock()
	defer f.mu.Unlock()
	if t, ok := f.at[pair]; ok && now.Sub(t) < f.ttl {
		return false
	}
	f.setLocked(pair, now)
	return true
}

// mark запоминает неудачу пары.
func (f *failedPairs) mark(pair string, now time.Time) {
	f.mu.Lock()
	defer f.mu.Unlock()
	f.setLocked(pair, now)
}

func (f *failedPairs) forget(pair string) {
	f.mu.Lock()
	defer f.mu.Unlock()
	delete(f.at, pair)
}

func (f *failedPairs) setLocked(pair string, now time.Time) {
	if _, ok := f.at[pair]; !ok && len(f.at) >= f.max {
		oldest, first := "", time.Time{}
		for k, t := range f.at {
			if now.Sub(t) >= f.ttl {
				delete(f.at, k)
			} else if oldest == "" || t.Before(first) {
				oldest, first = k, t
			}
		}
		if len(f.at) >= f.max {
			delete(f.at, oldest)
		}
	}
	f.at[pair] = now
}
