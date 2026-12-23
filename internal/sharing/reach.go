package sharing

import (
	"context"
	"errors"
	"net/http"
	"sync"
	"time"

	"github.com/F5GO/poisq/internal/securetransport"
)

const (
	reachMemory  = 10 * time.Minute
	reachRetry   = 30 * time.Second // неудача помнится недолго: экран приложения не должен ждать её при каждом открытии
	reachTimeout = 15 * time.Second
)

var (
	// ErrNoAddress — Secure Transport выключен или внешний адрес не задан.
	ErrNoAddress = errors.New("sharing: no public address")
	// ErrUnreachable — по внешнему адресу не отвечает эта установка.
	ErrUnreachable = errors.New("sharing: public address does not reach this server")
)

// Reach проверяет, что внешний адрес действительно ведёт на эту установку: домена в настройках для этого мало.
// Проверка проходит весь путь получателя — открывает канал и получает ответ. Одного сертификата было бы недостаточно:
// он публичный, и его мог бы отдать посторонний сервер.
type Reach struct {
	inst      *securetransport.Installation
	transport http.RoundTripper
	now       func() time.Time

	mu    sync.Mutex // держится и во время проверки: одновременные вопросы получают один ответ
	key   string
	till  time.Time
	known error
}

// NewReach создаёт проверку; transport задаёт, к каким адресам можно обращаться.
func NewReach(inst *securetransport.Installation, transport http.RoundTripper) *Reach {
	return &Reach{inst: inst, transport: transport, now: time.Now}
}

// Check возвращает nil, если адрес работает. Ответ помнится, пока не сменились адрес или ключ; fresh — проверить заново.
func (r *Reach) Check(ctx context.Context, fresh bool) error {
	enabled, origin, keys := r.inst.State()
	if !enabled || origin == "" || keys == nil {
		return ErrNoAddress
	}
	key := origin + string(keys.RootPublicKey())
	r.mu.Lock()
	defer r.mu.Unlock()
	if !fresh && r.key == key && r.now().Before(r.till) {
		return r.known
	}
	// Закрытый экран не должен записать неудачу всем остальным.
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), reachTimeout)
	defer cancel()
	c, err := securetransport.Dial(ctx, r.transport, origin, keys.InstallationID(), keys.RootPublicKey())
	if err == nil {
		var reply []byte
		reply, err = c.Call(ctx, []byte{securetransport.OpPing}, 16)
		if err == nil && (len(reply) != 1 || reply[0] != securetransport.StatusOK) {
			err = errors.New("unexpected ping reply")
		}
	}
	r.key, r.known, r.till = key, nil, r.now().Add(reachMemory)
	if err != nil {
		r.known, r.till = errors.Join(ErrUnreachable, err), r.now().Add(reachRetry)
	}
	return r.known
}
