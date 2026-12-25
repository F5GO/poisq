package sharing

import (
	"context"
	"database/sql"
	"encoding/hex"
	"errors"
	"slices"
)

// Управление приёмом из приложения: те же правила, что у раздач в manage.go.

type offerItem struct {
	// ID — номер трека в библиотеке получателя, когда он там появился и виден спрашивающему: по нему трек можно включить.
	ID       string `json:"id,omitempty"`
	Title    string `json:"title"`
	Artist   string `json:"artist"`
	Duration int    `json:"duration"`
	Have     bool   `json:"have,omitempty"`
}

// offerView — что человек видит до согласия.
type offerView struct {
	Owner     string        `json:"owner"`
	QR        bool          `json:"qr"`
	Kind      string        `json:"kind"`
	Title     string        `json:"title"`
	Count     int           `json:"count"`
	Size      int64         `json:"size"`
	Have      int           `json:"have"`
	Digest    string        `json:"digest"`
	Known     int           `json:"known"`   // сколько раз уже принимали от этого сервера
	Changed   bool          `json:"changed"` // ключ сервера сменился с прошлого раза
	Admin     bool          `json:"admin"`
	Libraries []libraryView `json:"libraries,omitempty"`
	Items     []offerItem   `json:"items"`
}

type importView struct {
	ID        string  `json:"id"`
	Mine      bool    `json:"mine"`
	User      string  `json:"user"`
	Owner     string  `json:"owner"`
	Kind      string  `json:"kind"`
	Title     string  `json:"title"`
	Count     int     `json:"count"`
	Size      int64   `json:"size"`
	Digest    string  `json:"digest"`
	State     string  `json:"state"`
	Claim     string  `json:"claim"`
	Note      string  `json:"note"`
	Emoji     string  `json:"emoji"`
	Received  int64   `json:"received"`
	Total     int64   `json:"total"` // сколько нужно скачать: без уже имеющихся и пропущенных
	Have      int     `json:"have"`
	Skipped   int     `json:"skipped"`
	Known     int     `json:"known"`
	Changed   bool    `json:"changed"`
	Visible   []int64 `json:"visible,omitempty"` // библиотеки, которые видит просивший
	CreatedAt int64   `json:"createdAt"`
	ClosedAt  int64   `json:"closedAt,omitempty"`
}

var receiveActions = []string{"preview", "request", "imports", "importItems", "decideImport", "cancelImport"}

func (r *Receiver) manage(ctx context.Context, actor Actor, req manageRequest) (any, error) {
	nav, err := r.OpenNavidrome()
	if err != nil {
		return nil, err
	}
	defer nav.Close()
	ok := map[string]bool{"ok": true}
	seen, err := hex.DecodeString(req.Digest)
	if err != nil {
		return nil, errBadRequest
	}
	switch req.Action {
	case "preview", "request":
		if !r.allowPreview(actor.User) {
			return nil, ErrRate
		}
		offer, err := r.inspect(ctx, nav, actor, req.Invite)
		if err != nil {
			return nil, err
		}
		if req.Action == "preview" {
			return r.offerView(ctx, nav, offer)
		}
		id, err := r.Request(ctx, nav, actor, offer, seen, req.Library)
		return map[string]string{"import": id}, err
	case "imports":
		return r.list(ctx, nav, actor)
	}
	raw, err := hex.DecodeString(req.Import)
	if err != nil || len(raw) != 16 {
		return nil, errBadRequest
	}
	id := [16]byte(raw)
	switch req.Action {
	case "importItems":
		return r.listItems(ctx, nav, actor, id)
	case "decideImport":
		return ok, r.Decide(ctx, nav, actor, id, req.Allow, seen, req.Library)
	default: // cancelImport
		return ok, r.Cancel(ctx, nav, actor, id)
	}
}

func (r *Receiver) offerView(ctx context.Context, nav *sql.DB, o Offer) (offerView, error) {
	p := o.preview
	v := offerView{Owner: p.Owner, QR: o.invite.QR, Kind: p.Kind, Title: p.Title, Count: p.Count,
		Size: p.Size, Digest: hex.EncodeToString(o.digest), Admin: o.account.admin, Items: make([]offerItem, len(p.Items))}
	have, err := existing(ctx, nav, o.account, 0, p.Items)
	if err != nil {
		return v, err
	}
	for n, i := range p.Items {
		at := n
		if i.Same > 0 {
			at = i.Same - 1
		}
		_, found := have[at]
		v.Items[n] = offerItem{Title: i.Title, Artist: i.Artist, Duration: i.Duration, Have: found}
		if found {
			v.Have++
		}
	}
	if v.Known, v.Changed, err = r.peer(ctx, o.invite.Installation[:], o.invite.Root[:]); err != nil {
		return v, err
	}
	if v.Admin {
		v.Libraries, err = r.libraries(ctx, nav)
	}
	return v, err
}

// list — приёмы пользователя, администратору — все.
func (r *Receiver) list(ctx context.Context, nav *sql.DB, actor Actor) (any, error) {
	a, err := r.account(ctx, nav, actor)
	if err != nil {
		return nil, err
	}
	rows, err := r.DB.QueryContext(ctx, `SELECT i.id, i.requester_nav_id = ?, i.requester, i.requester_nav_id, i.peer, i.kind, i.title,
		i.count, i.size, i.list_digest, i.state, i.claim, i.note, i.emoji, i.created_at, i.closed_at, i.installation, i.root_key,
		(SELECT COALESCE(SUM(offset), 0) FROM share_import_items WHERE import_id = i.id),
		(SELECT COALESCE(SUM(json_extract(meta, '$.size')), 0) FROM share_import_items WHERE import_id = i.id AND state IN ('new', 'ready', 'published')),
		(SELECT COUNT(*) FROM share_import_items WHERE import_id = i.id AND state = 'have'),
		(SELECT COUNT(*) FROM share_import_items WHERE import_id = i.id AND state = 'skipped')
		FROM share_imports i WHERE i.requester_nav_id = ? OR ?
		ORDER BY i.state IN `+activeImports+` DESC, i.created_at DESC, i.id LIMIT ?`, a.id, a.id, a.admin, manageHistory)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	type owner struct {
		id                 string
		installation, root []byte
	}
	out, owners := []importView{}, []owner{}
	for rows.Next() {
		var v importView
		var o owner
		var id, listDigest []byte
		if err := rows.Scan(&id, &v.Mine, &v.User, &o.id, &v.Owner, &v.Kind, &v.Title, &v.Count, &v.Size, &listDigest, &v.State,
			&v.Claim, &v.Note, &v.Emoji, &v.CreatedAt, &v.ClosedAt, &o.installation, &o.root, &v.Received, &v.Total, &v.Have, &v.Skipped); err != nil {
			return nil, err
		}
		v.ID, v.Digest = hex.EncodeToString(id), hex.EncodeToString(listDigest)
		out, owners = append(out, v), append(owners, o)
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	rows.Close()
	reply := map[string]any{"imports": out}
	var libraries []libraryView
	for n := range out {
		if v := &out[n]; v.State == importPending && a.admin {
			if libraries == nil {
				if libraries, err = r.libraries(ctx, nav); err != nil {
					return nil, err
				}
				reply["libraries"] = libraries
			}
			if v.Known, v.Changed, err = r.peer(ctx, owners[n].installation, owners[n].root); err != nil {
				return nil, err
			}
			if v.Visible, err = visibleLibraries(ctx, nav, owners[n].id); err != nil {
				return nil, err
			}
		}
	}
	return reply, nil
}

func visibleLibraries(ctx context.Context, nav *sql.DB, user string) ([]int64, error) {
	rows, err := nav.QueryContext(ctx, "SELECT library_id FROM user_library WHERE user_id = ? ORDER BY library_id", user)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []int64
	for rows.Next() {
		var id int64
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out = append(out, id)
	}
	return out, rows.Err()
}

func (r *Receiver) listItems(ctx context.Context, nav *sql.DB, actor Actor, id [16]byte) (any, error) {
	a, err := r.account(ctx, nav, actor)
	if err != nil {
		return nil, err
	}
	i, err := r.load(ctx, id)
	if errors.Is(err, sql.ErrNoRows) || err == nil && i.requesterID != a.id && !a.admin {
		return nil, ErrNotFound
	}
	if err != nil {
		return nil, err
	}
	items, err := r.items(ctx, id)
	if err != nil {
		return nil, err
	}
	out := make([]offerItem, len(items))
	for n, it := range items {
		out[n] = offerItem{Title: it.meta.Title, Artist: it.meta.Artist, Duration: it.meta.Duration, Have: it.state == itemHave}
		if it.meta.Same > 0 && it.meta.Same <= n { // повтор: сам файл — у более раннего места
			out[n].ID = out[it.meta.Same-1].ID
			continue
		}
		if it.song == "" {
			continue
		}
		// Номер — только того, что спрашивающему видно сейчас: трек могли удалить или закрыть от него библиотеку.
		if _, err := findSong(ctx, nav, a, it.song); err == nil {
			out[n].ID = it.song
		} else if !errors.Is(err, errNotAllowed) {
			return nil, err
		}
	}
	return map[string]any{"items": out}, nil
}

// pending — запросы, ждущие решения администратора.
func (r *Receiver) pending(ctx context.Context) (n int, err error) {
	err = r.DB.QueryRowContext(ctx, "SELECT COUNT(*) FROM share_imports WHERE state = 'pending'").Scan(&n)
	return n, err
}

// ActiveCount — сколько приёмов не закончено, для панели Studio.
func (r *Receiver) ActiveCount(ctx context.Context) (n int, err error) {
	err = r.DB.QueryRowContext(ctx, "SELECT COUNT(*) FROM share_imports WHERE state IN "+activeImports).Scan(&n)
	return n, err
}

func isReceiveAction(action string) bool { return slices.Contains(receiveActions, action) }
