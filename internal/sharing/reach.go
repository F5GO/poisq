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
	reachTimeout = 15 * time.Second
)

var (
	// ErrNoAddress — Secure Transport выключен или внешний адрес не задан.
	ErrNoAddress = errors.New("sharing: no public address")
	// ErrUnreachable — по внешнему адресу не отвечает эта установка.
	ErrUnreachable = errors.New("sharing: public address does not reach this server")
)

// Reach проверяет, что внешний адрес действительно ведёт на эту установку: домена в настройках для этого мало.
// Проверка проходит весь путь друга — открывает канал и получает ответ. Одного сертификата было бы недостаточно:
// он публичный, и его мог бы отдать посторонний сервер.
type Reach struct {
	inst      *securetransport.Installation
	transport http.RoundTripper
	now       func() time.Time

	mu     sync.Mutex
	okKey  string
	okTill time.Time
}

// NewReach создаёт проверку; transport задаёт, к каким адресам можно обращаться.
func NewReach(inst *securetransport.Installation, transport http.RoundTripper) *Reach {
	return &Reach{inst: inst, transport: transport, now: time.Now}
}

// Check возвращает nil, если адрес работает. Успех помнится 10 минут, пока не сменились адрес или ключ.
func (r *Reach) Check(ctx context.Context) error {
	enabled, origin, keys := r.inst.State()
	if !enabled || origin == "" || keys == nil {
		return ErrNoAddress
	}
	key := origin + string(keys.RootPublicKey())
	r.mu.Lock()
	known := r.okKey == key && r.now().Before(r.okTill)
	r.mu.Unlock()
	if known {
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, reachTimeout)
	defer cancel()
	c, err := securetransport.Dial(ctx, r.transport, origin, keys.InstallationID(), keys.RootPublicKey())
	if err == nil {
		var reply []byte
		reply, err = c.Call(ctx, []byte{securetransport.OpPing}, 16)
		if err == nil && (len(reply) != 1 || reply[0] != securetransport.StatusOK) {
			err = errors.New("unexpected ping reply")
		}
	}
	if err != nil {
		return errors.Join(ErrUnreachable, err)
	}
	r.mu.Lock()
	r.okKey, r.okTill = key, r.now().Add(reachMemory)
	r.mu.Unlock()
	return nil
}
