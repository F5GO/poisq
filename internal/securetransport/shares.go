package securetransport

import (
	"context"
	"encoding/binary"
	"io"
	"time"
)

// Операции обмена музыкой. Разбор тел и права — в ShareService (internal/sharing), здесь только тип сессии.
//
//	manage:  JSON с действием пользователя сессии; ответ: status · JSON
//	preview: номер [16] · S [32] · страница u16
//	claim:   номер [16] · S [32] · K [32] · u8 len · имя установки
//	resume:  номер [16] · K [32]; ответ: status · срок сессии u32
//	read:    файл u32 · вид u8 · версия [16] (нули — любая) · смещение u64 · длина u32
//	digest:  файл u32 · вид u8 · версия [16]
//	done:    пусто
const (
	OpShareManage  byte = 0x13
	OpSharePreview byte = 0x20
	OpShareClaim   byte = 0x21
	OpShareResume  byte = 0x22
	OpShareRead    byte = 0x23
	OpShareDigest  byte = 0x24
	OpShareDone    byte = 0x25

	// StatusShareUnavailable — раздачи нет, секрет неверен, срок вышел или доступ закрыт: причина не уточняется.
	StatusShareUnavailable byte = 0x0A
	// StatusShareChanged — файл изменился: получатель начинает его заново.
	StatusShareChanged byte = 0x0B

	// ShareSessionTTL — срок сессии раздачи; дальше получатель открывает новую с тем же K.
	ShareSessionTTL = time.Hour

	maxShareSessions         = 64
	maxShareSessionsPerGrant = 4
	shareAttemptsPerMinute   = 60
	shareAttemptsBurst       = 60
	shareManagePerMinute     = 120
	shareManageBurst         = 60
)

// ShareService обслуживает раздачи. Сессии она не видит: получатель известен ей только по номеру grant.
type ShareService interface {
	// Manage выполняет действие вошедшего пользователя: создать раздачу, пригласить, разрешить, закрыть.
	Manage(ctx context.Context, user, deviceID string, body []byte, w io.Writer) error
	// Guest отвечает на preview и claim в сессии без входа.
	Guest(ctx context.Context, op byte, body []byte, w io.Writer) error
	// Open проверяет подтверждённый ключ получателя; ненулевой grant — сессию можно привязать.
	Open(ctx context.Context, body []byte) (grant int64, status byte)
	// Serve выполняет read, digest и done. Права проверяются на каждый вызов.
	Serve(ctx context.Context, grant int64, op byte, body []byte, w io.Writer) error
}

// SetShares подключает обмен. Вызывать до запуска HTTP-сервера.
func (s *Server) SetShares(shares ShareService) {
	s.shares = shares
	s.shareAttempts = newRateLimiter(shareAttemptsPerMinute, shareAttemptsBurst, maxRateEntries)
	s.shareManage = newRateLimiter(shareManagePerMinute, shareManageBurst, maxRateEntries)
}

// guest — сессия без входа и без раздачи.
func (s *Session) guest() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.user == "" && s.grant == 0
}

func (s *Session) shareGrant() int64 {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.grant
}

// dispatchShare разделяет миры: сессия раздачи не может ничего, кроме read, digest и done, а сессия пользователя —
// ничего из операций раздачи. handled == false — операция не про обмен, её выполняет обычный dispatch.
func (s *Server) dispatchShare(ctx context.Context, sess *Session, request []byte, w io.Writer) (handled bool, err error) {
	op, body := request[0], request[1:]
	if grant := sess.shareGrant(); grant != 0 {
		if s.shares == nil || op < OpShareRead || op > OpShareDone {
			return true, writeStatus(w, StatusForbidden)
		}
		return true, s.shares.Serve(ctx, grant, op, body, w)
	}
	if op < OpSharePreview || op > OpShareDone {
		return false, nil
	}
	if op >= OpShareRead || !sess.guest() {
		return true, writeStatus(w, StatusForbidden)
	}
	if s.shares == nil {
		return true, writeStatus(w, StatusShareUnavailable)
	}
	now := s.now()
	if !s.shareAttempts.allow(sess.ip, now) {
		return true, writeStatus(w, StatusRateLimited)
	}
	if op != OpShareResume {
		return true, s.shares.Guest(ctx, op, body, w)
	}
	grant, status := s.shares.Open(ctx, body)
	if status != StatusOK {
		return true, writeStatus(w, status)
	}
	if grant == 0 || !s.bindShare(sess, grant, now) {
		return true, writeStatus(w, StatusForbidden)
	}
	_, err = w.Write(binary.BigEndian.AppendUint32([]byte{StatusOK}, uint32(ShareSessionTTL/time.Second)))
	return true, err
}

// bindShare превращает гостевую сессию в сессию раздачи. Обратного пути нет.
func (s *Server) bindShare(sess *Session, grant int64, now time.Time) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.sessions[sess.id] != sess || sess.generation != s.inst.Generation() {
		return false
	}
	sess.mu.Lock()
	if sess.user != "" || sess.grant != 0 {
		sess.mu.Unlock()
		return false
	}
	sess.grant = grant
	sess.mu.Unlock()
	sess.expires = now.Add(ShareSessionTTL)

	limit := func(n int, match func(int64) bool) {
		count := 0
		for _, x := range s.sessions {
			if match(x.shareGrant()) {
				count++
			}
		}
		for ; count > n; count-- {
			s.evictOldest(func(x *Session) bool { return x != sess && match(x.shareGrant()) })
		}
	}
	limit(maxShareSessionsPerGrant, func(g int64) bool { return g == grant })
	limit(maxShareSessions, func(g int64) bool { return g != 0 })
	return true
}

// manageShares передаёт действие пользователя службе обмена. Имя и устройство берутся только из сессии.
func (s *Server) manageShares(ctx context.Context, sess *Session, body []byte, w io.Writer) error {
	user, _, ok := sess.User()
	if !ok {
		return writeStatus(w, StatusForbidden)
	}
	if s.shares == nil {
		return writeStatus(w, StatusUnknownOp)
	}
	if !s.confirmToken(ctx, sess) {
		return writeStatus(w, StatusUnavailable)
	}
	device := sess.device()
	if !s.shareManage.allow(device, s.now()) {
		return writeStatus(w, StatusRateLimited)
	}
	return s.shares.Manage(ctx, user, device, body, w)
}
