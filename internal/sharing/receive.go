package sharing

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"math"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/metadata"
	"github.com/F5GO/poisq/internal/securetransport"
	"github.com/F5GO/poisq/internal/security"
)

// Приём музыки с другого сервера poisq. Всё, что приходит от отправителя, недоверенное: список, имена, файлы.
// Файлы попадают в медиатеку только после согласия администратора и проверки; существующие не меняются и не удаляются.

// Состояния приёма. Активные: pending → accepted → publishing → indexing; остальные — конечные.
const (
	importPending    = "pending"    // ждёт администратора
	importAccepted   = "accepted"   // администратор согласен: ждёт отправителя или скачивается
	importPublishing = "publishing" // файлы проверены, раскладываются
	importIndexing   = "indexing"   // файлы на месте, Navidrome их ещё не нашёл
	importDone       = "done"
	importFailed     = "failed"
	importDeclined   = "declined"
	importCancelled  = "cancelled"

	activeImports = "('pending', 'accepted', 'publishing', 'indexing')"

	claimSent    = "sent"
	claimGranted = "granted"
)

const (
	maxPendingImports = 5
	maxActiveImports  = 20
	previewsPerHour   = 20
	importIdle        = 7 * 24 * time.Hour
	previewTimeout    = 25 * time.Second
	maxInviteText     = 4096
	freeReserve       = 256 << 20
)

var (
	// ErrReceiveDisabled — приём выключен.
	ErrReceiveDisabled = errors.New("sharing: receiving is disabled")
	// ErrOwnShare — приглашение создано этим же сервером.
	ErrOwnShare = errors.New("sharing: the invite is from this server")
	// ErrPeer — сервер отправителя не отвечает или отвечает не он.
	ErrPeer = errors.New("sharing: sender is not reachable")
	// ErrListChanged — согласие дано на другой список.
	ErrListChanged = errors.New("sharing: the list has changed")
	// ErrNoSpace — не хватает места в медиатеке.
	ErrNoSpace = errors.New("sharing: not enough free space")
	// ErrRate — слишком частые запросы.
	ErrRate = errors.New("sharing: too many requests")
	// ErrNotAdmin — действие только для администратора.
	ErrNotAdmin = errors.New("sharing: administrator required")
)

// Library — действия в Navidrome от имени устройства: пароли остаются у вызывающего.
type Library interface {
	StartScan(ctx context.Context, deviceID string) error
	CreatePlaylist(ctx context.Context, deviceID, name string, songs []string) (string, error)
}

// ReceiverConfig — зависимости приёма. Доступа к раздачам в них нет.
type ReceiverConfig struct {
	DB            *sql.DB
	OpenNavidrome func() (*sql.DB, error)
	Installation  *securetransport.Installation
	Cipher        securetransport.Cipher
	MusicPath     string
	// Transport соединяется только с внешними адресами.
	Transport http.RoundTripper
	Library   Library
	Layout    *metadata.LibraryLayoutService
	FreeSpace func(dir string) (uint64, error)
	// Probe подтверждает, что файл — аудио заявленного формата.
	Probe func(ctx context.Context, path, ext string) error
	// Block — почему приём нельзя включить: "root", "keys", "ffprobe" или пусто.
	Block string
}

// Receiver принимает музыку. Работу выполняет Run, остальные методы только меняют состояние.
type Receiver struct {
	ReceiverConfig
	musicPaths []string
	settings   func() (Settings, error)
	now        func() time.Time
	wake       chan struct{}

	mu       sync.Mutex
	running  map[[16]byte]*importRun
	previews map[string][]time.Time
}

type importRun struct {
	cancel   context.CancelFunc
	transfer bool
}

// SetReceiver подключает приём. Вызывать до начала работы.
func (s *Service) SetReceiver(c ReceiverConfig) *Receiver {
	s.receiver = &Receiver{ReceiverConfig: c, musicPaths: musicRoots(c.MusicPath), settings: s.Settings, now: s.now,
		wake: make(chan struct{}, 1), running: map[[16]byte]*importRun{}, previews: map[string][]time.Time{}}
	return s.receiver
}

// enabled — приём включён, и сервер настроен так, что его можно включать.
func (r *Receiver) enabled() bool {
	st, err := r.settings()
	return err == nil && st.Receive && r.Block == ""
}

func (r *Receiver) poke() {
	select {
	case r.wake <- struct{}{}:
	default:
	}
}

func (r *Receiver) allowPreview(user string) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	user, now := strings.ToLower(user), r.now()
	recent := r.previews[user][:0]
	for _, t := range r.previews[user] {
		if now.Sub(t) < time.Hour {
			recent = append(recent, t)
		}
	}
	if len(recent) >= previewsPerHour {
		r.previews[user] = recent
		return false
	}
	r.previews[user] = append(recent, now)
	return true
}

func (r *Receiver) account(ctx context.Context, nav *sql.DB, actor Actor) (account, error) {
	a, err := findAccount(ctx, nav, actor.User)
	return a, notFound(err)
}

// Offer — чужая раздача, показанная человеку до согласия.
type Offer struct {
	invite  Invite
	preview Preview
	digest  []byte
	account account
}

// inspect открывает приглашение и читает список. Приглашение при этом не расходуется.
func (r *Receiver) inspect(ctx context.Context, nav *sql.DB, actor Actor, text string) (Offer, error) {
	if !r.enabled() {
		return Offer{}, ErrReceiveDisabled
	}
	if len(text) > maxInviteText {
		return Offer{}, ErrInvite
	}
	inv, err := ParseInvite(text)
	if err != nil {
		return Offer{}, err
	}
	a, err := r.account(ctx, nav, actor)
	if err != nil {
		return Offer{}, err
	}
	if _, _, keys := r.Installation.State(); keys != nil && keys.InstallationID() == inv.Installation {
		return Offer{}, ErrOwnShare
	}
	ctx, cancel := context.WithTimeout(ctx, previewTimeout)
	defer cancel()
	remote, err := DialRemote(ctx, r.Transport, inv)
	if err != nil {
		return Offer{}, errors.Join(ErrPeer, err)
	}
	p, err := remote.Preview(ctx)
	switch {
	case errors.Is(err, ErrUnavailable):
		return Offer{}, ErrNotFound
	case err != nil:
		return Offer{}, errors.Join(ErrPeer, err)
	}
	if err := checkPreview(&p); err != nil {
		return Offer{}, errors.Join(ErrPeer, err)
	}
	raw, err := json.Marshal(p)
	if err != nil {
		return Offer{}, err
	}
	return Offer{invite: inv, preview: p, digest: digest(raw), account: a}, nil
}

// checkPreview приводит чужой список к безопасному виду и проверяет пределы.
func checkPreview(p *Preview) error {
	bad := errors.New("sharing: unacceptable list")
	if p.Kind != KindTrack && p.Kind != KindAlbum && p.Kind != KindPlaylist || len(p.Items) == 0 || len(p.Items) > MaxItems {
		return bad
	}
	p.Owner, p.Title, p.Count, p.Size = clean(p.Owner, 64), clean(p.Title, 200), len(p.Items), 0
	number := func(v, limit int) int {
		if v < 0 || v > limit {
			return 0
		}
		return v
	}
	for n := range p.Items {
		i := &p.Items[n]
		if i.Same != 0 {
			if i.Same < 1 || i.Same > n || p.Items[i.Same-1].Same != 0 {
				return bad
			}
			first := p.Items[i.Same-1]
			first.Same = i.Same
			*i = first
			continue
		}
		i.Title, i.Artist, i.Album, i.AlbumArtist = clean(i.Title, 200), clean(i.Artist, 200), clean(i.Album, 200), clean(i.AlbumArtist, 200)
		i.Track, i.Disc, i.Year, i.Duration = number(i.Track, 999), number(i.Disc, 99), number(i.Year, 9999), number(i.Duration, math.MaxInt32)
		if i.Ext != audioExt("x"+i.Ext) || !security.IsAudioFile("x"+i.Ext) || i.Size <= 0 || i.Size > MaxFileSize {
			return bad
		}
		if p.Size += i.Size; p.Size > MaxShareSize {
			return bad
		}
	}
	return nil
}

// ---------- Библиотеки ----------

type libraryView struct {
	ID   int64  `json:"id"`
	Name string `json:"name"`
	Free int64  `json:"free"`
	dir  string // относительно медиатеки poisq
}

// libraries — библиотеки Navidrome, доступные poisq на диске.
func (r *Receiver) libraries(ctx context.Context, nav *sql.DB) ([]libraryView, error) {
	rows, err := nav.QueryContext(ctx, "SELECT id, name, path FROM library ORDER BY id")
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []libraryView{}
	for rows.Next() {
		var l libraryView
		var path string
		if err := rows.Scan(&l.ID, &l.Name, &path); err != nil {
			return nil, err
		}
		dir, ok := insideMusic(r.musicPaths, path)
		if !ok {
			logger.Warn("[SHARE] Библиотека %d Navidrome недоступна poisq: её путь не внутри MUSIC_PATH", l.ID)
			continue
		}
		l.dir = dir
		free, err := r.FreeSpace(filepath.Join(r.MusicPath, dir))
		if err != nil {
			logger.Warn("[SHARE] Свободное место библиотеки %d не определено: %v", l.ID, err)
			continue
		}
		l.Free = int64(min(free, math.MaxInt64))
		out = append(out, l)
	}
	return out, rows.Err()
}

func (r *Receiver) pickLibrary(ctx context.Context, nav *sql.DB, id, size int64) (libraryView, error) {
	all, err := r.libraries(ctx, nav)
	if err != nil {
		return libraryView{}, err
	}
	for _, l := range all {
		if l.ID == id || id == 0 && len(all) == 1 {
			if l.Free < size+freeReserve {
				return libraryView{}, ErrNoSpace
			}
			return l, nil
		}
	}
	return libraryView{}, errBadRequest
}

// matchKey сравнивает треки по тегам: регистр и лишние пробелы не важны.
func matchKey(title, artist, album string) string {
	fold := func(v string) string {
		return strings.Join(strings.Fields(strings.ToLower(metadata.NormalizeNFC(clean(v, 200)))), " ")
	}
	return fold(title) + "\x00" + fold(artist) + "\x00" + fold(album)
}

// existing находит треки списка, которые уже есть: в библиотеке library или, если она 0, во всех доступных пользователю.
func existing(ctx context.Context, nav *sql.DB, a account, library int64, items []Item) (map[int]string, error) {
	wanted := map[string][]int{}
	for n, i := range items {
		if i.Same == 0 && i.Title != "" {
			key := matchKey(i.Title, i.Artist, i.Album)
			wanted[key] = append(wanted[key], n)
		}
	}
	rows, err := nav.QueryContext(ctx, `SELECT f.id, f.title, f.artist, f.album, CAST(f.duration AS INTEGER) FROM media_file f
		WHERE (? = 0 OR f.library_id = ?) AND`+allowedSongs, library, library, a.admin, a.id)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	found := map[int]string{}
	for rows.Next() {
		var id, title, artist, album string
		var duration int
		if err := rows.Scan(&id, &title, &artist, &album, &duration); err != nil {
			return nil, err
		}
		for _, n := range wanted[matchKey(title, artist, album)] {
			if d := duration - items[n].Duration; d >= -2 && d <= 2 {
				found[n] = id
			}
		}
	}
	return found, rows.Err()
}

// ---------- Действия людей ----------

func hostOf(origin string) string {
	u, err := url.Parse(origin)
	if err != nil {
		return ""
	}
	return u.Host
}

type importSecret struct {
	Invite string `json:"invite"`
	Key    []byte `json:"key"`
}

// Request создаёт приём. Администратор этим и соглашается, запрос остальных ждёт его решения. digest — список, который
// человек видел: на другой согласие не распространяется.
func (r *Receiver) Request(ctx context.Context, nav *sql.DB, actor Actor, o Offer, seen []byte, library int64) (string, error) {
	if string(seen) != string(o.digest) {
		return "", ErrListChanged
	}
	state, dir := importPending, ""
	var approver Actor
	if o.account.admin {
		l, err := r.pickLibrary(ctx, nav, library, o.preview.Size)
		if err != nil {
			return "", err
		}
		state, dir, library, approver = importAccepted, l.dir, l.ID, actor
	} else {
		library = 0
	}
	var id [16]byte
	var key [32]byte
	if _, err := rand.Read(id[:]); err != nil {
		return "", err
	}
	if _, err := rand.Read(key[:]); err != nil {
		return "", err
	}
	raw, err := json.Marshal(importSecret{Invite: o.invite.String(), Key: key[:]})
	if err != nil {
		return "", err
	}
	secret, err := r.Cipher.Encrypt(string(raw))
	if err != nil {
		return "", err
	}
	approverID := ""
	if approver.User != "" {
		approverID = o.account.id
	}
	host := hostOf(o.invite.Origin)
	tx, err := r.DB.BeginTx(ctx, nil)
	if err != nil {
		return "", err
	}
	defer tx.Rollback()
	now := r.now().Unix()
	res, err := tx.ExecContext(ctx, `INSERT INTO share_imports (id, share_id, installation, root_key, requester, requester_nav_id,
		requester_device, approver, approver_nav_id, approver_device, peer, host, kind, title, count, size, list_digest, emoji,
		secret_enc, state, library_id, library_dir, created_at, progress_at)
		SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?
		WHERE (SELECT COUNT(*) FROM share_imports WHERE state IN `+activeImports+`) < ?
		AND (? OR (SELECT COUNT(*) FROM share_imports WHERE state = 'pending' AND requester_nav_id = ?) < ?)
		ON CONFLICT DO NOTHING`,
		id[:], o.invite.Share[:], o.invite.Installation[:], o.invite.Root[:], actor.User, o.account.id, actor.DeviceID,
		approver.User, approverID, approver.DeviceID, o.preview.Owner, host, o.preview.Kind, o.preview.Title, o.preview.Count,
		o.preview.Size, o.digest, Emoji(o.invite.Share, key), secret, state, library, dir, now, now,
		maxActiveImports, o.account.admin, o.account.id, maxPendingImports)
	if err != nil {
		return "", err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		_ = tx.Rollback()
		// Повтор после потерянного ответа — не ошибка; чужой приём той же раздачи не раскрываем.
		var known []byte
		var owner string
		err := r.DB.QueryRowContext(ctx, "SELECT id, requester_nav_id FROM share_imports WHERE share_id = ? AND state IN "+activeImports,
			o.invite.Share[:]).Scan(&known, &owner)
		if errors.Is(err, sql.ErrNoRows) {
			return "", ErrTooMany
		}
		if err == nil && owner != o.account.id {
			err = ErrTaken
		}
		return hex.EncodeToString(known), err
	}
	for n, item := range o.preview.Items {
		meta, err := json.Marshal(item)
		if err != nil {
			return "", err
		}
		itemState := itemNew
		if item.Same != 0 {
			itemState = itemSame
		}
		if _, err := tx.ExecContext(ctx, "INSERT INTO share_import_items (import_id, position, meta, state) VALUES (?, ?, ?, ?)",
			id[:], n, string(meta), itemState); err != nil {
			return "", err
		}
	}
	if err := tx.Commit(); err != nil {
		return "", err
	}
	logger.Info("[SHARE] %s запросил приём %x с %s: треков %d, байт %d", actor.User, id[:4], host, o.preview.Count, o.preview.Size)
	r.poke()
	return hex.EncodeToString(id[:]), nil
}

// Decide — решение администратора о чужом запросе.
func (r *Receiver) Decide(ctx context.Context, nav *sql.DB, actor Actor, id [16]byte, allow bool, seen []byte, library int64) error {
	a, err := r.account(ctx, nav, actor)
	if err != nil {
		return err
	}
	if !a.admin {
		return ErrNotAdmin
	}
	if !allow {
		return r.finish(ctx, id, importDeclined, "", importPending)
	}
	if !r.enabled() {
		return ErrReceiveDisabled
	}
	var size int64
	err = r.DB.QueryRowContext(ctx, "SELECT size FROM share_imports WHERE id = ? AND state = 'pending'", id[:]).Scan(&size)
	if errors.Is(err, sql.ErrNoRows) {
		return ErrTaken
	}
	if err != nil {
		return err
	}
	l, err := r.pickLibrary(ctx, nav, library, size)
	if err != nil {
		return err
	}
	now := r.now().Unix()
	err = decided(r.DB.ExecContext(ctx, `UPDATE share_imports SET state = 'accepted', approver = ?, approver_nav_id = ?, approver_device = ?,
		library_id = ?, library_dir = ?, attempts = 0, next_at = 0, progress_at = ? WHERE id = ? AND state = 'pending' AND list_digest = ?`,
		actor.User, a.id, actor.DeviceID, l.ID, l.dir, now, id[:], seen))
	if err != nil {
		return err
	}
	logger.Info("[SHARE] %s разрешил приём %x", actor.User, id[:4])
	r.poke()
	return nil
}

// Cancel останавливает приём: свой — любой пользователь, чужой — администратор. Когда файлы уже раскладываются, поздно.
func (r *Receiver) Cancel(ctx context.Context, nav *sql.DB, actor Actor, id [16]byte) error {
	a, err := r.account(ctx, nav, actor)
	if err != nil {
		return err
	}
	var owner string
	err = r.DB.QueryRowContext(ctx, "SELECT requester_nav_id FROM share_imports WHERE id = ?", id[:]).Scan(&owner)
	if errors.Is(err, sql.ErrNoRows) || err == nil && owner != a.id && !a.admin {
		return ErrNotFound
	}
	if err != nil {
		return err
	}
	return r.finish(ctx, id, importCancelled, "", importPending, importAccepted)
}

// CancelAll останавливает всё, что ещё не раскладывается по папкам: «Закрыть всё» в панели Studio.
func (r *Receiver) CancelAll(ctx context.Context) (n int64, err error) {
	ids, err := r.ids(ctx, "state IN ('pending', 'accepted')")
	if err != nil {
		return 0, err
	}
	for _, id := range ids {
		switch err := r.finish(ctx, id, importCancelled, "", importPending, importAccepted); {
		case err == nil:
			n++
		case !errors.Is(err, ErrTaken):
			return n, err
		}
	}
	return n, nil
}

func (r *Receiver) ids(ctx context.Context, where string, args ...any) ([][16]byte, error) {
	rows, err := r.DB.QueryContext(ctx, "SELECT id FROM share_imports WHERE "+where, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out [][16]byte
	for rows.Next() {
		var raw []byte
		if err := rows.Scan(&raw); err != nil {
			return nil, err
		}
		if len(raw) == 16 {
			out = append(out, [16]byte(raw))
		}
	}
	return out, rows.Err()
}

// finish переводит приём в конечное состояние, стирает секреты и убирает карантин. ErrTaken — он уже не в состояниях from.
func (r *Receiver) finish(ctx context.Context, id [16]byte, state, note string, from ...string) error {
	args := []any{state, note, r.now().Unix(), id[:]}
	marks := make([]string, len(from))
	for n, f := range from {
		marks[n] = "?"
		args = append(args, f)
	}
	err := decided(r.DB.ExecContext(ctx, "UPDATE share_imports SET state = ?, note = ?, closed_at = ?, secret_enc = '' WHERE id = ? AND state IN ("+
		strings.Join(marks, ", ")+")", args...))
	if err != nil {
		return err
	}
	logger.Info("[SHARE] Приём %x: %s %s", id[:4], state, note)
	r.mu.Lock()
	run := r.running[id]
	if run != nil {
		run.cancel() // карантин уберёт сама работа, когда закончит
	}
	r.mu.Unlock()
	if run == nil {
		r.discard(ctx, id)
	}
	return nil
}

// ---------- Карантин ----------

const quarantine = ".poisq_incoming"

func quarantineDir(id [16]byte) string { return filepath.Join(quarantine, hex.EncodeToString(id[:])) }

func (r *Receiver) openLibrary(dir string) (*os.Root, error) {
	return os.OpenRoot(filepath.Join(r.MusicPath, dir))
}

// discard удаляет карантин приёма.
func (r *Receiver) discard(ctx context.Context, id [16]byte) {
	var dir string
	if err := r.DB.QueryRowContext(context.WithoutCancel(ctx), "SELECT library_dir FROM share_imports WHERE id = ?", id[:]).Scan(&dir); err != nil || dir == "" {
		return
	}
	root, err := r.openLibrary(dir)
	if err == nil {
		defer root.Close()
		err = root.RemoveAll(quarantineDir(id))
	}
	if err != nil {
		logger.Warn("[SHARE] Карантин приёма %x не удалён: %v", id[:4], err)
	}
}

// Sweep завершает приёмы без движения, удаляет забытый карантин и старую историю.
func (r *Receiver) Sweep(ctx context.Context) error {
	now := r.now()
	stale, err := r.ids(ctx, "state IN ('pending', 'accepted', 'publishing') AND progress_at < ?", now.Add(-importIdle).Unix())
	if err != nil {
		return err
	}
	for _, id := range stale {
		if err := r.finish(ctx, id, importFailed, "expired", importPending, importAccepted, importPublishing); err != nil && !errors.Is(err, ErrTaken) {
			return err
		}
	}
	if err := r.sweepQuarantine(ctx); err != nil {
		logger.Warn("[SHARE] Забытый карантин не проверен: %v", err)
	}
	_, err = r.DB.ExecContext(ctx, "DELETE FROM share_imports WHERE closed_at > 0 AND closed_at < ?", now.Add(-historyLifetime).Unix())
	return err
}

func (r *Receiver) sweepQuarantine(ctx context.Context) error {
	nav, err := r.OpenNavidrome()
	if err != nil {
		return err
	}
	defer nav.Close()
	libraries, err := r.libraries(ctx, nav)
	if err != nil {
		return err
	}
	for _, l := range libraries {
		root, err := r.openLibrary(l.dir)
		if err != nil {
			return err
		}
		err = r.sweepLibrary(ctx, root)
		root.Close()
		if err != nil {
			return err
		}
	}
	return nil
}

func (r *Receiver) sweepLibrary(ctx context.Context, root *os.Root) error {
	if info, err := root.Lstat(quarantine); err != nil || !info.IsDir() {
		return nil // нет или не папка: чужое не трогаем
	}
	dir, err := root.Open(quarantine)
	if err != nil {
		return err
	}
	names, err := dir.Readdirnames(-1)
	dir.Close()
	if err != nil {
		return err
	}
	for _, name := range names {
		raw, err := hex.DecodeString(name)
		if err != nil || len(raw) != 16 || name != strings.ToLower(name) {
			continue
		}
		var active int
		if err := r.DB.QueryRowContext(ctx, "SELECT COUNT(*) FROM share_imports WHERE id = ? AND state IN "+activeImports, raw).Scan(&active); err != nil {
			return err
		}
		r.mu.Lock()
		_, busy := r.running[[16]byte(raw)]
		r.mu.Unlock()
		if active == 0 && !busy {
			if err := root.RemoveAll(filepath.Join(quarantine, name)); err != nil {
				return err
			}
		}
	}
	return nil
}

// peer возвращает, сколько раз принимали от этого сервера и не сменился ли его ключ.
func (r *Receiver) peer(ctx context.Context, installation, root []byte) (known int, changed bool, err error) {
	var stored []byte
	err = r.DB.QueryRowContext(ctx, "SELECT root_key, imports FROM share_peers WHERE installation = ?", installation).Scan(&stored, &known)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, false, nil
	}
	return known, err == nil && string(stored) != string(root), err
}

func fileDigest(root *os.Root, name string) (sum [sha256.Size]byte, size int64, err error) {
	f, err := root.Open(name)
	if err != nil {
		return sum, 0, err
	}
	defer f.Close()
	h := sha256.New()
	size, err = copyContext(context.Background(), h, f)
	copy(sum[:], h.Sum(nil))
	return sum, size, err
}
