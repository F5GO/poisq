package securetransport

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"strings"
	"time"
	"unicode"
	"unicode/utf8"
)

const (
	// MaxDevicesPerUser ограничивает число устройств одного аккаунта.
	MaxDevicesPerUser = 32

	maxDeviceName = 64
)

var (
	// ErrDeviceUnknown — токен не принадлежит ни одному устройству (отозвано или никогда не выдавалось).
	ErrDeviceUnknown = errors.New("secure transport: unknown device token")
	// ErrTokenReused — предъявлен токен, замену которого клиент уже подтвердил: устройство отозвано как скомпрометированное.
	ErrTokenReused = errors.New("secure transport: replaced device token reused")
	// ErrTooManyDevices — у аккаунта уже MaxDevicesPerUser устройств.
	ErrTooManyDevices = errors.New("secure transport: too many devices")
)

// Cipher шифрует пароль Navidrome в базе (security.KeyCipher).
type Cipher interface {
	Encrypt(plain string) (string, error)
	Decrypt(encoded string) (string, error)
}

// Device — устройство, вошедшее через Secure Transport.
type Device struct {
	ID         string    `json:"id"`
	Username   string    `json:"username"`
	Name       string    `json:"name"`
	CreatedAt  time.Time `json:"createdAt"`
	LastUsedAt time.Time `json:"lastUsedAt"`
}

// DeviceStore хранит устройства в базе poisq. Действующие токены хранятся хэшем и меняются при каждом новом входе.
//
// Ответ с новым токеном может потеряться, поэтому предыдущий действует, пока клиент не подтвердил новый запросом
// в сессии или предъявлением. До подтверждения на предыдущий токен выдаётся тот же самый новый (он лежит
// зашифрованным в pending_token_enc): повтор не отбирает токен у того, кто его уже получил. Предъявление токена
// после подтверждённой замены означает, что у него две копии, и отзывает устройство.
type DeviceStore struct {
	db     *sql.DB
	cipher Cipher
	now    func() time.Time
}

// NewDeviceStore подключает хранилище устройств к базе poisq (таблица secure_devices).
func NewDeviceStore(db *sql.DB, cipher Cipher) *DeviceStore {
	return &DeviceStore{db: db, cipher: cipher, now: time.Now}
}

func tokenHash(token [32]byte) []byte { h := sha256.Sum256(token[:]); return h[:] }

func newToken() ([32]byte, error) {
	var t [32]byte
	_, err := rand.Read(t[:])
	return t, err
}

// CleanDeviceName оставляет печатные символы и ограничивает длину имени устройства.
func CleanDeviceName(name string) string {
	var b strings.Builder
	for _, r := range strings.TrimSpace(name) {
		if r == utf8.RuneError || !unicode.IsPrint(r) {
			continue
		}
		if b.Len()+utf8.RuneLen(r) > maxDeviceName {
			break
		}
		b.WriteRune(r)
	}
	if b.Len() == 0 {
		return "Устройство"
	}
	return b.String()
}

// Create регистрирует устройство после успешной проверки пароля в Navidrome и возвращает его первый токен.
func (s *DeviceStore) Create(ctx context.Context, username, name, password string) (Device, [32]byte, error) {
	enc, err := s.cipher.Encrypt(password)
	if err != nil {
		return Device{}, [32]byte{}, err
	}
	token, err := newToken()
	if err != nil {
		return Device{}, [32]byte{}, err
	}
	var rawID [16]byte
	if _, err := rand.Read(rawID[:]); err != nil {
		return Device{}, [32]byte{}, err
	}
	now := s.now().UTC().Truncate(time.Second)
	d := Device{ID: hex.EncodeToString(rawID[:]), Username: username, Name: CleanDeviceName(name), CreatedAt: now, LastUsedAt: now}

	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return Device{}, [32]byte{}, err
	}
	defer tx.Rollback()
	var count int
	if err := tx.QueryRowContext(ctx, "SELECT COUNT(*) FROM secure_devices WHERE username = ? COLLATE NOCASE", username).Scan(&count); err != nil {
		return Device{}, [32]byte{}, err
	}
	if count >= MaxDevicesPerUser {
		return Device{}, [32]byte{}, ErrTooManyDevices
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO secure_devices
		(id, username, name, token_hash, previous_token_hash, rotated_at, password_enc, created_at, last_used_at)
		VALUES (?, ?, ?, ?, NULL, ?, ?, ?, ?)`,
		d.ID, d.Username, d.Name, tokenHash(token), now.Unix(), enc, now.Unix(), now.Unix()); err != nil {
		return Device{}, [32]byte{}, err
	}
	return d, token, tx.Commit()
}

type deviceRow struct {
	Device
	passwordEnc, pendingEnc    string
	current, previous, retired []byte
}

// find ищет устройство по действующему, предыдущему или погашенному токену.
func find(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, h []byte) (deviceRow, error) {
	var r deviceRow
	var created int64
	err := q.QueryRowContext(ctx, `SELECT id, username, name, created_at, password_enc, pending_token_enc,
		token_hash, previous_token_hash, retired_token_hash FROM secure_devices
		WHERE token_hash = ?1 OR previous_token_hash = ?1 OR retired_token_hash = ?1 LIMIT 1`, h).
		Scan(&r.ID, &r.Username, &r.Name, &created, &r.passwordEnc, &r.pendingEnc, &r.current, &r.previous, &r.retired)
	if errors.Is(err, sql.ErrNoRows) {
		return r, ErrDeviceUnknown
	}
	r.CreatedAt = time.Unix(created, 0).UTC()
	return r, err
}

// Peek находит устройство по токену без изменений, по тем же правилам, что и Resume: так пароль проверяется
// в Navidrome до обновления токена. Погашенный токен сразу отзывает устройство.
func (s *DeviceStore) Peek(ctx context.Context, token [32]byte) (Device, string, error) {
	h := tokenHash(token)
	r, err := find(ctx, s.db, h)
	if err != nil {
		return Device{}, "", err
	}
	if !bytes.Equal(h, r.current) && !bytes.Equal(h, r.previous) {
		d, _, _, err := s.Resume(ctx, token) // окончательное решение — в транзакции
		return d, "", err
	}
	password, err := s.cipher.Decrypt(r.passwordEnc)
	return r.Device, password, err
}

// Resume проверяет токен устройства, выдаёт следующий и возвращает пароль Navidrome для сессии.
func (s *DeviceStore) Resume(ctx context.Context, token [32]byte) (Device, [32]byte, string, error) {
	h := tokenHash(token)
	now := s.now().UTC().Truncate(time.Second)
	fail := func(d Device, err error) (Device, [32]byte, string, error) { return d, [32]byte{}, "", err }
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return fail(Device{}, err)
	}
	defer tx.Rollback()
	r, err := find(ctx, tx, h)
	if err != nil {
		return fail(Device{}, err)
	}

	var next [32]byte
	switch {
	case bytes.Equal(h, r.current): // предъявление подтверждает, что клиент получил этот токен
		if next, err = newToken(); err != nil {
			return fail(Device{}, err)
		}
		pending, err := s.cipher.Encrypt(hex.EncodeToString(next[:]))
		if err != nil {
			return fail(Device{}, err)
		}
		res, err := tx.ExecContext(ctx, `UPDATE secure_devices SET token_hash = ?, previous_token_hash = ?,
			retired_token_hash = COALESCE(previous_token_hash, retired_token_hash), pending_token_enc = ?,
			rotated_at = ?, last_used_at = ? WHERE id = ? AND token_hash = ?`,
			tokenHash(next), h, pending, now.Unix(), now.Unix(), r.ID, h)
		if err != nil {
			return fail(Device{}, err)
		}
		if n, err := res.RowsAffected(); err != nil || n != 1 {
			return fail(Device{}, errors.New("secure transport: device changed concurrently"))
		}
	case bytes.Equal(h, r.previous): // замена не подтверждена: выдаём тот же новый токен
		plain, err := s.cipher.Decrypt(r.pendingEnc)
		if err != nil {
			return fail(Device{}, err)
		}
		raw, err := hex.DecodeString(plain)
		if err != nil || len(raw) != len(next) {
			return fail(Device{}, errors.New("secure transport: malformed pending token"))
		}
		copy(next[:], raw)
		if _, err := tx.ExecContext(ctx, "UPDATE secure_devices SET last_used_at = ? WHERE id = ?", now.Unix(), r.ID); err != nil {
			return fail(Device{}, err)
		}
	default:
		if _, err := tx.ExecContext(ctx, "DELETE FROM secure_devices WHERE id = ?", r.ID); err != nil {
			return fail(Device{}, err)
		}
		if err := tx.Commit(); err != nil {
			return fail(Device{}, err)
		}
		return fail(r.Device, ErrTokenReused)
	}
	password, err := s.cipher.Decrypt(r.passwordEnc)
	if err != nil {
		return fail(Device{}, err)
	}
	if err := tx.Commit(); err != nil {
		return fail(Device{}, err)
	}
	r.LastUsedAt = now
	return r.Device, next, password, nil
}

// Confirm гасит предыдущий токен: клиент сохранил token и работает с ним. Если token уже сменился, ничего не делает.
func (s *DeviceStore) Confirm(ctx context.Context, id string, token [32]byte) error {
	_, err := s.db.ExecContext(ctx, `UPDATE secure_devices SET retired_token_hash = previous_token_hash,
		previous_token_hash = NULL, pending_token_enc = '' WHERE id = ? AND token_hash = ? AND previous_token_hash IS NOT NULL`,
		id, tokenHash(token))
	return err
}

// Exists сообщает, действует ли устройство.
func (s *DeviceStore) Exists(ctx context.Context, id string) (bool, error) {
	var n int
	err := s.db.QueryRowContext(ctx, "SELECT COUNT(*) FROM secure_devices WHERE id = ?", id).Scan(&n)
	return n > 0, err
}

// Credentials возвращает пользователя и пароль Navidrome действующего устройства (для офлайн-загрузок).
func (s *DeviceStore) Credentials(ctx context.Context, id string) (string, string, error) {
	var user, enc string
	err := s.db.QueryRowContext(ctx, "SELECT username, password_enc FROM secure_devices WHERE id = ?", id).Scan(&user, &enc)
	if errors.Is(err, sql.ErrNoRows) {
		return "", "", ErrDeviceUnknown
	}
	if err != nil {
		return "", "", err
	}
	password, err := s.cipher.Decrypt(enc)
	return user, password, err
}

// List возвращает устройства, новые входы первыми.
func (s *DeviceStore) List(ctx context.Context) ([]Device, error) {
	rows, err := s.db.QueryContext(ctx, `SELECT id, username, name, created_at, last_used_at FROM secure_devices
		ORDER BY last_used_at DESC, id`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []Device
	for rows.Next() {
		var d Device
		var created, lastUsed int64
		if err := rows.Scan(&d.ID, &d.Username, &d.Name, &created, &lastUsed); err != nil {
			return nil, err
		}
		d.CreatedAt, d.LastUsedAt = time.Unix(created, 0).UTC(), time.Unix(lastUsed, 0).UTC()
		out = append(out, d)
	}
	return out, rows.Err()
}

// Revoke удаляет устройство. Возвращает false, если такого нет.
func (s *DeviceStore) Revoke(ctx context.Context, id string) (bool, error) {
	res, err := s.db.ExecContext(ctx, "DELETE FROM secure_devices WHERE id = ?", id)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n > 0, err
}

// RevokeUser удаляет все устройства аккаунта (смена пароля или удаление пользователя в Navidrome) и возвращает их ID.
func (s *DeviceStore) RevokeUser(ctx context.Context, username string) ([]string, error) {
	return s.revokeWhere(ctx, "username = ? COLLATE NOCASE", username)
}

// RevokeStale удаляет устройства аккаунта с этим паролем (Navidrome его отверг) и возвращает их ID.
func (s *DeviceStore) RevokeStale(ctx context.Context, username, password string) ([]string, error) {
	rows, err := s.db.QueryContext(ctx, "SELECT id, password_enc FROM secure_devices WHERE username = ? COLLATE NOCASE", username)
	if err != nil {
		return nil, err
	}
	stale := map[string]string{}
	for rows.Next() {
		var id, enc string
		if err := rows.Scan(&id, &enc); err != nil {
			rows.Close()
			return nil, err
		}
		// Нечитаемая запись всё равно не позволит войти: её тоже удаляем.
		if saved, err := s.cipher.Decrypt(enc); err != nil || saved == password {
			stale[id] = enc
		}
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, err
	}
	var ids []string
	for id, enc := range stale {
		removed, err := s.revokeWhere(ctx, "id = ? AND password_enc = ?", id, enc)
		if err != nil {
			return ids, err
		}
		ids = append(ids, removed...)
	}
	return ids, nil
}

// RevokeAll удаляет все устройства и возвращает их ID.
func (s *DeviceStore) RevokeAll(ctx context.Context) ([]string, error) {
	return s.revokeWhere(ctx, "1 = 1")
}

// revokeWhere: where — только константа из этого файла, значения передаются параметрами.
func (s *DeviceStore) revokeWhere(ctx context.Context, where string, args ...any) ([]string, error) {
	tx, err := s.db.BeginTx(ctx, nil)
	if err != nil {
		return nil, err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, "SELECT id FROM secure_devices WHERE "+where, args...)
	if err != nil {
		return nil, err
	}
	var ids []string
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			rows.Close()
			return nil, err
		}
		ids = append(ids, id)
	}
	rows.Close()
	if err := rows.Err(); err != nil {
		return nil, err
	}
	if _, err := tx.ExecContext(ctx, "DELETE FROM secure_devices WHERE "+where, args...); err != nil {
		return nil, err
	}
	return ids, tx.Commit()
}
