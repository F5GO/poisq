package sharing

import (
	"bytes"
	"context"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/securetransport"
)

// Управление раздачами из приложения: запрос и ответ — JSON внутри защищённого канала. Кто спрашивает, известно только
// из сессии; поле с именем пользователя в запросе не существует. Ошибка — {"error": код}, текст показывает приложение.

const (
	manageHistory = 50
	addressReady  = "ready"
	addressNone   = "none"
	addressFailed = "unreachable"
)

type manageRequest struct {
	Action string `json:"action"`
	Kind   string `json:"kind"`
	ID     string `json:"id"`
	Share  string `json:"share"`
	QR     bool   `json:"qr"`
	Hours  int    `json:"hours"`
	Grant  int64  `json:"grant"`
	Allow  bool   `json:"allow"`
	// Приём.
	Invite  string `json:"invite"`
	Digest  string `json:"digest"`
	Import  string `json:"import"`
	Library int64  `json:"library"`
}

// Status — может ли пользователь отправлять и чего для этого не хватает.
type Status struct {
	Send    bool   `json:"send"`
	Admin   bool   `json:"admin"`
	Address string `json:"address"` // ready, none или unreachable; пусто, если отправка выключена
	Pending int    `json:"pending"` // запросы, ждущие решения этого пользователя
	Receive bool   `json:"receive"` // приём включён
	// Imports — запросы на приём, ждущие решения; только администратору.
	Imports int `json:"imports"`
}

type grantView struct {
	ID        int64  `json:"id"`
	Emoji     string `json:"emoji"`
	Peer      string `json:"peer"`
	State     string `json:"state"`
	CreatedAt int64  `json:"createdAt"`
	Sent      int64  `json:"sent"`
}

type inviteView struct {
	QR        bool  `json:"qr"`
	ExpiresAt int64 `json:"expiresAt"`
}

type shareView struct {
	ID        string       `json:"id"`
	Mine      bool         `json:"mine"`
	Owner     string       `json:"owner"`
	Kind      string       `json:"kind"`
	Title     string       `json:"title"`
	Count     int          `json:"count"`
	Size      int64        `json:"size"`
	State     string       `json:"state"`
	CreatedAt int64        `json:"createdAt"`
	ClosedAt  int64        `json:"closedAt,omitempty"`
	Invites   []inviteView `json:"invites,omitempty"`
	Grants    []grantView  `json:"grants,omitempty"`
}

var manageErrors = []struct {
	err  error
	code string
}{
	{ErrDisabled, "disabled"}, {ErrNoAddress, "no_address"}, {ErrUnreachable, "unreachable"},
	{ErrDownloadsForbidden, "downloads_forbidden"}, {ErrNotFound, "not_found"}, {ErrTooLarge, "too_large"},
	{ErrTooMany, "too_many"}, {ErrTaken, "taken"}, {errBadRequest, "bad_request"},
	{ErrReceiveDisabled, "receive_disabled"}, {ErrInvite, "invite"}, {ErrOwnShare, "own"}, {ErrPeer, "peer"},
	{ErrListChanged, "changed"}, {ErrNoSpace, "no_space"}, {ErrRate, "rate_limited"}, {ErrNotAdmin, "not_admin"},
}

var errBadRequest = errors.New("sharing: bad request")

// Manage выполняет действие пользователя сессии.
func (s *Service) Manage(ctx context.Context, user, deviceID string, body []byte, w io.Writer) error {
	reply, err := s.manage(ctx, Actor{User: user, DeviceID: deviceID}, body)
	if err != nil {
		code := "unavailable"
		for _, known := range manageErrors {
			if errors.Is(err, known.err) {
				code = known.code
				break
			}
		}
		if code == "unavailable" || code == "unreachable" || code == "peer" {
			logger.Warn("[SHARE] Действие не выполнено: %v", err)
		}
		reply = map[string]string{"error": code}
	}
	raw, err := json.Marshal(reply)
	if err != nil {
		return status(w, securetransport.StatusUnavailable)
	}
	_, err = w.Write(append([]byte{securetransport.StatusOK}, raw...))
	return err
}

func (s *Service) manage(ctx context.Context, actor Actor, body []byte) (any, error) {
	var req manageRequest
	dec := json.NewDecoder(bytes.NewReader(body))
	dec.DisallowUnknownFields()
	if err := dec.Decode(&req); err != nil {
		return nil, errBadRequest
	}
	if _, err := dec.Token(); err != io.EOF {
		return nil, errBadRequest
	}
	if isReceiveAction(req.Action) {
		if s.receiver == nil {
			return nil, ErrReceiveDisabled
		}
		return s.receiver.manage(ctx, actor, req)
	}
	type done struct {
		OK bool `json:"ok"`
	}
	switch req.Action {
	case "status":
		return s.Status(ctx, actor)
	case "list":
		shares, err := s.list(ctx, actor)
		return map[string]any{"shares": shares}, err
	case "create":
		if req.ID == "" || len(req.ID) > 255 {
			return nil, errBadRequest
		}
		share, err := s.Create(ctx, actor, req.Kind, req.ID)
		if err != nil {
			return nil, err
		}
		return map[string]any{"share": hex.EncodeToString(share.ID[:]), "title": share.Title, "count": share.Count,
			"size": share.Size, "skipped": share.Skipped}, nil
	}

	raw, err := hex.DecodeString(req.Share)
	if err != nil || len(raw) != 16 {
		return nil, errBadRequest
	}
	id := [16]byte(raw)
	switch req.Action {
	case "invite":
		lifetime := time.Duration(req.Hours) * time.Hour
		if req.QR {
			lifetime = qrLifetime
		} else if req.Hours != 1 && req.Hours != 24 && req.Hours != 7*24 {
			return nil, errBadRequest
		}
		text, err := s.Invite(ctx, actor, id, req.QR, lifetime)
		if err != nil {
			return nil, err
		}
		return map[string]any{"invite": text, "expiresAt": s.now().Add(lifetime).Unix()}, nil
	case "hideQR":
		return done{true}, s.HideQR(ctx, actor, id)
	case "decide":
		return done{true}, s.Decide(ctx, actor, id, req.Grant, req.Allow)
	case "close":
		return done{true}, s.Close(ctx, actor, id)
	default:
		return nil, errBadRequest
	}
}

// Status сообщает приложению готовое состояние: само оно его не вычисляет.
func (s *Service) Status(ctx context.Context, actor Actor) (Status, error) {
	st, err := s.Settings()
	if err != nil {
		return Status{}, err
	}
	a, err := s.account(ctx, actor.User)
	if err != nil {
		return Status{}, notFound(err)
	}
	out := Status{Send: st.allows(actor.User), Admin: a.admin}
	if out.Send {
		switch err := s.Reach(ctx, false); {
		case err == nil:
			out.Address = addressReady
		case errors.Is(err, ErrNoAddress):
			out.Address = addressNone
		default:
			out.Address = addressFailed
		}
	}
	err = s.DB.QueryRowContext(ctx, `SELECT COUNT(*) FROM share_grants g JOIN shares s ON s.id = g.share_id
		WHERE g.state = 'pending' AND g.created_at > ? AND s.state = 'open' AND s.owner_nav_id = ?`,
		s.now().Add(-pendingLifetime).Unix(), a.id).Scan(&out.Pending)
	if err == nil && s.receiver != nil {
		out.Receive = s.receiver.enabled()
		if a.admin {
			out.Imports, err = s.receiver.pending(ctx)
		}
	}
	return out, err
}

func (s *Service) account(ctx context.Context, user string) (account, error) {
	nav, err := s.OpenNavidrome()
	if err != nil {
		return account{}, err
	}
	defer nav.Close()
	return findAccount(ctx, nav, user)
}

// list возвращает раздачи пользователя, администратору — все. Запросы получателей видит только владелец: решает он.
func (s *Service) list(ctx context.Context, actor Actor) ([]shareView, error) {
	a, err := s.account(ctx, actor.User)
	if err != nil {
		return nil, notFound(err)
	}
	if err := s.Sweep(ctx); err != nil {
		return nil, err
	}
	rows, err := s.DB.QueryContext(ctx, `SELECT s.id, s.owner, s.owner_nav_id = ?, s.kind, s.title, s.state, s.created_at, s.closed_at,
		(SELECT COUNT(*) FROM share_items i WHERE i.share_id = s.id),
		(SELECT COALESCE(SUM(i.size), 0) FROM share_items i WHERE i.share_id = s.id AND json_extract(i.meta, '$.same') IS NULL)
		FROM shares s WHERE s.owner_nav_id = ? OR ? ORDER BY s.state = 'open' DESC, s.created_at DESC, s.id LIMIT ?`,
		a.id, a.id, a.admin, manageHistory)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []shareView{}
	for rows.Next() {
		var v shareView
		var id []byte
		if err := rows.Scan(&id, &v.Owner, &v.Mine, &v.Kind, &v.Title, &v.State, &v.CreatedAt, &v.ClosedAt, &v.Count, &v.Size); err != nil {
			return nil, err
		}
		v.ID = hex.EncodeToString(id)
		out = append(out, v)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	rows.Close()
	for i := range out {
		if out[i].Mine {
			if err := s.details(ctx, &out[i]); err != nil {
				return nil, err
			}
		}
	}
	return out, nil
}

func (s *Service) details(ctx context.Context, v *shareView) error {
	id, _ := hex.DecodeString(v.ID)
	each := func(rows *sql.Rows, err error, scan func(*sql.Rows) error) error {
		if err != nil {
			return err
		}
		defer rows.Close()
		for rows.Next() {
			if err := scan(rows); err != nil {
				return err
			}
		}
		return rows.Err()
	}
	rows, err := s.DB.QueryContext(ctx, "SELECT kind = 'qr', expires_at FROM share_invites WHERE share_id = ? AND expires_at > ? ORDER BY kind", id, s.now().Unix())
	if err := each(rows, err, func(r *sql.Rows) error {
		var i inviteView
		defer func() { v.Invites = append(v.Invites, i) }()
		return r.Scan(&i.QR, &i.ExpiresAt)
	}); err != nil {
		return err
	}
	rows, err = s.DB.QueryContext(ctx, "SELECT id, emoji, peer, state, created_at, sent_bytes FROM share_grants WHERE share_id = ? ORDER BY id", id)
	return each(rows, err, func(r *sql.Rows) error {
		var g grantView
		defer func() { v.Grants = append(v.Grants, g) }()
		return r.Scan(&g.ID, &g.Emoji, &g.Peer, &g.State, &g.CreatedAt, &g.Sent)
	})
}

// SetSettings сохраняет выключатель и список запретов. Выключение сразу обрывает начатые передачи.
func (s *Service) SetSettings(st Settings) error {
	raw, err := json.Marshal(st)
	if err != nil {
		return err
	}
	if err := db.SetSetting(s.DB, settingsKey, string(raw)); err != nil {
		return err
	}
	s.interruptUnless(st.allows)
	if s.receiver != nil {
		if !st.Receive {
			s.receiver.interrupt()
		}
		s.receiver.poke()
	}
	return nil
}

// OpenCount — сколько раздач открыто, для панели Studio.
func (s *Service) OpenCount(ctx context.Context) (n int, err error) {
	if err := s.Sweep(ctx); err != nil {
		return 0, err
	}
	err = s.DB.QueryRowContext(ctx, "SELECT COUNT(*) FROM shares WHERE state = 'open'").Scan(&n)
	return n, err
}

// ReceiveBlock — почему приём нельзя включить; пусто, если можно.
func (s *Service) ReceiveBlock() string {
	if s.receiver == nil {
		return "unsupported"
	}
	return s.receiver.Block
}

// ImportCount — сколько приёмов не закончено, для панели Studio.
func (s *Service) ImportCount(ctx context.Context) (int, error) {
	if s.receiver == nil {
		return 0, nil
	}
	return s.receiver.ActiveCount(ctx)
}

// CancelImports останавливает все приёмы.
func (s *Service) CancelImports(ctx context.Context) (int64, error) {
	if s.receiver == nil {
		return 0, nil
	}
	return s.receiver.CancelAll(ctx)
}
