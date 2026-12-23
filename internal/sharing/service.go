// Package sharing — обмен музыкой между установками poisq. Здесь сторона отправителя: раздача с неизменным списком
// файлов, приглашения, подтверждение получателя и выдача файлов по защищённому каналу (только чтение).
//
// Права проверяются на каждый запрос по базам poisq и Navidrome, без кеша; не удалось проверить — отказ.
package sharing

import (
	"bytes"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/json"
	"errors"
	"os"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"
	"unicode/utf8"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/securetransport"
)

// Что можно отправить.
const (
	KindTrack    = "track"
	KindAlbum    = "album"
	KindPlaylist = "playlist"
)

// Пределы раздачи.
const (
	MaxItems     = 500
	MaxFileSize  = 2 << 30
	MaxShareSize = 50 << 30

	maxOpenShares    = 20
	maxOpenPerUser   = 5
	maxPendingGrants = 10

	qrLifetime      = 10 * time.Minute
	pendingLifetime = 7 * 24 * time.Hour
	grantLifetime   = 7 * 24 * time.Hour
	grantIdle       = 48 * time.Hour
	draftLifetime   = 10 * time.Minute // раздача, к которой так и не создали приглашение
	historyLifetime = 90 * 24 * time.Hour
)

const (
	stateOpen     = "open"
	stateExpired  = "expired"
	stateClosed   = "closed"
	stateDone     = "done"
	statePending  = "pending"
	stateApproved = "approved"
	stateDenied   = "denied"

	inviteQR      = "qr"
	inviteMessage = "message"

	settingsKey = "sharing"
)

var (
	// ErrDisabled — отдача выключена или запрещена этому пользователю.
	ErrDisabled = errors.New("sharing: sending is disabled")
	// ErrDownloadsForbidden — Navidrome запрещает пользователю скачивание.
	ErrDownloadsForbidden = errors.New("sharing: downloads are forbidden by Navidrome")
	// ErrNotFound — раздачи нет, она чужая или выбранное недоступно: случаи не различаются.
	ErrNotFound = errors.New("sharing: not found")
	// ErrTooLarge — больше 500 треков, файла в 2 ГиБ или 50 ГиБ всего.
	ErrTooLarge = errors.New("sharing: too large")
	// ErrTooMany — слишком много открытых раздач.
	ErrTooMany = errors.New("sharing: too many open shares")
	// ErrTaken — получатель уже есть или решение уже принято.
	ErrTaken = errors.New("sharing: already decided")
)

// Settings — выключатели отдачи и приёма. По умолчанию выключено всё.
type Settings struct {
	Send    bool `json:"send"`
	Receive bool `json:"receive,omitempty"`
	// Blocked — имена пользователей, которым администратор запретил отправлять.
	Blocked []string `json:"blocked,omitempty"`
}

func (s Settings) allows(user string) bool {
	return s.Send && !slices.ContainsFunc(s.Blocked, func(b string) bool { return strings.EqualFold(b, user) })
}

// Actor — пользователь и устройство сессии защищённого канала.
type Actor struct{ User, DeviceID string }

// Item — трек раздачи в том виде, в каком его видит получатель. Путь и id отправителя в него не входят.
type Item struct {
	Title       string `json:"title"`
	Artist      string `json:"artist"`
	Album       string `json:"album"`
	AlbumArtist string `json:"albumArtist"`
	Track       int    `json:"track"`
	Disc        int    `json:"disc"`
	Year        int    `json:"year"`
	Duration    int    `json:"duration"`
	Ext         string `json:"ext"`
	Size        int64  `json:"size"`
	Cover       bool   `json:"cover"`
	Lyrics      bool   `json:"lyrics"`
	// Same — номер (с единицы) более раннего места того же трека: в плейлистах бывают повторы, качать их дважды незачем.
	Same int `json:"same,omitempty"`
}

// Share — созданная раздача.
type Share struct {
	ID      [16]byte
	Title   string
	Count   int
	Size    int64
	Skipped int // недоступные владельцу или пропавшие треки
}

// Config — зависимости Service.
type Config struct {
	DB *sql.DB
	// OpenNavidrome открывает базу Navidrome для чтения.
	OpenNavidrome func() (*sql.DB, error)
	Installation  *securetransport.Installation
	// MusicPath — корень медиатеки, каким его видит Navidrome и poisq.
	MusicPath string
	// Reach проверяет внешний адрес; fresh — не полагаться на недавний ответ.
	Reach func(ctx context.Context, fresh bool) error
	// CanDownload узнаёт у Navidrome, можно ли скачивать пользователю устройства.
	CanDownload func(ctx context.Context, deviceID string) (bool, error)
}

// Service — раздачи этой установки.
type Service struct {
	Config
	musicPaths []string // MusicPath и он же без символических ссылок
	now        func() time.Time
	receiver   *Receiver // приём; nil, если не подключён

	mu     sync.Mutex
	active map[[16]byte]map[*transfer]struct{}
}

// New создаёт службу раздач.
func New(c Config) *Service {
	return &Service{Config: c, musicPaths: musicRoots(c.MusicPath), now: time.Now, active: make(map[[16]byte]map[*transfer]struct{})}
}

// Settings читает настройку при каждом обращении: выключатель действует сразу.
func (s *Service) Settings() (Settings, error) {
	var st Settings
	raw, err := db.GetSetting(s.DB, settingsKey)
	if err != nil || raw == "" {
		return Settings{}, err
	}
	if err := json.Unmarshal([]byte(raw), &st); err != nil {
		return Settings{}, err
	}
	return st, nil
}

// clean готовит чужую строку к показу: только печатные символы и не больше limit знаков.
func clean(v string, limit int) string {
	var b strings.Builder
	n := 0
	for _, r := range strings.TrimSpace(v) {
		if r == utf8.RuneError || !unicode.IsPrint(r) {
			continue
		}
		if n++; n > limit {
			break
		}
		b.WriteRune(r)
	}
	return b.String()
}

func digest(b []byte) []byte { h := sha256.Sum256(b); return h[:] }

// maySend — ErrDisabled, если отправка выключена или запрещена пользователю.
func (s *Service) maySend(actor Actor) error {
	st, err := s.Settings()
	if err == nil && !st.allows(actor.User) {
		err = ErrDisabled
	}
	return err
}

// Create фиксирует список файлов выбранного. Наружу до приглашения ничего не доступно.
func (s *Service) Create(ctx context.Context, actor Actor, kind, sourceID string) (Share, error) {
	if err := s.maySend(actor); err != nil {
		return Share{}, err
	}
	if err := s.Reach(ctx, false); err != nil {
		return Share{}, err
	}
	if ok, err := s.CanDownload(ctx, actor.DeviceID); err != nil {
		return Share{}, err
	} else if !ok {
		return Share{}, ErrDownloadsForbidden
	}
	_, origin, keys := s.Installation.State()
	if keys == nil || origin == "" {
		return Share{}, ErrNoAddress
	}

	nav, err := s.OpenNavidrome()
	if err != nil {
		return Share{}, err
	}
	defer nav.Close()
	a, err := findAccount(ctx, nav, actor.User)
	if err != nil {
		return Share{}, notFound(err)
	}
	title, songs, skipped, err := collect(ctx, nav, a, kind, sourceID)
	if err != nil {
		return Share{}, notFound(err)
	}
	root, err := os.OpenRoot(s.MusicPath)
	if err != nil {
		return Share{}, err
	}
	defer root.Close()

	share := Share{Title: clean(title, 200), Skipped: skipped}
	first := make(map[string]int)
	kept := songs[:0]
	for _, song := range songs {
		song.item.Title, song.item.Artist = clean(song.item.Title, 200), clean(song.item.Artist, 200)
		song.item.Album, song.item.AlbumArtist = clean(song.item.Album, 200), clean(song.item.AlbumArtist, 200)
		if at, ok := first[song.id]; ok {
			song.item = kept[at].item
			song.item.Same = at + 1
			kept = append(kept, song)
			continue
		}
		rel, err := s.relativePath(song.libraryPath, song.filePath)
		if err != nil {
			share.Skipped++
			continue
		}
		f, err := openKind(root, rel, FileAudio, nil)
		if err != nil {
			share.Skipped++
			continue
		}
		song.item.Size = f.size
		_ = f.Close()
		song.item.Ext = audioExt(rel)
		song.item.Cover, song.item.Lyrics = hasKind(root, rel, FileCover), hasKind(root, rel, FileLyrics)
		share.Size += song.item.Size
		first[song.id] = len(kept)
		kept = append(kept, song)
	}
	if len(kept) == 0 {
		logger.Warn("[SHARE] Ни один файл не открылся в медиатеке poisq (%d): проверьте, что MUSIC_PATH совпадает с путём в Navidrome", len(songs))
		return Share{}, ErrNotFound
	}
	if share.Size > MaxShareSize {
		return Share{}, ErrTooLarge
	}
	share.Count = len(kept)
	var salt [32]byte
	if _, err := rand.Read(share.ID[:]); err != nil {
		return Share{}, err
	}
	if _, err := rand.Read(salt[:]); err != nil {
		return Share{}, err
	}

	if err := s.Sweep(ctx); err != nil { // просроченные не должны занимать место в пределах
		return Share{}, err
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return Share{}, err
	}
	defer tx.Rollback()
	// Пределы и вставка — одним запросом: параллельные создания их не обходят.
	res, err := tx.ExecContext(ctx, `INSERT INTO shares
		(id, owner, owner_nav_id, device_id, kind, title, origin, root_digest, salt, state, created_at)
		SELECT ?, ?, ?, ?, ?, ?, ?, ?, ?, 'open', ?
		WHERE (SELECT COUNT(*) FROM shares WHERE state = 'open') < ?
		AND (SELECT COUNT(*) FROM shares WHERE state = 'open' AND owner_nav_id = ?) < ?
		AND EXISTS (SELECT 1 FROM secure_devices WHERE id = ? AND username = ? COLLATE NOCASE)`,
		share.ID[:], actor.User, a.id, actor.DeviceID, kind, share.Title, origin, digest(keys.RootPublicKey()), salt[:], s.now().Unix(),
		maxOpenShares, a.id, maxOpenPerUser, actor.DeviceID, actor.User)
	if err != nil {
		return Share{}, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return Share{}, ErrTooMany
	}
	for i, song := range kept {
		meta, err := json.Marshal(song.item)
		if err != nil {
			return Share{}, err
		}
		if _, err := tx.ExecContext(ctx, "INSERT INTO share_items (share_id, position, song_id, size, meta) VALUES (?, ?, ?, ?, ?)",
			share.ID[:], i, song.id, song.item.Size, string(meta)); err != nil {
			return Share{}, err
		}
	}
	if err := tx.Commit(); err != nil {
		return Share{}, err
	}
	logger.Info("[SHARE] %s создал раздачу %x: треков %d, байт %d", actor.User, share.ID[:4], share.Count, share.Size)
	return share, nil
}

func notFound(err error) error {
	if errors.Is(err, errNotAllowed) {
		return ErrNotFound
	}
	return err
}

// Invite создаёт приглашение и заменяет прежнее того же вида. Для QR срок всегда 10 минут, для сообщения — час, сутки
// или неделя. Показ QR сам по себе согласие, приглашение из сообщения требует Decide.
func (s *Service) Invite(ctx context.Context, actor Actor, id [16]byte, qr bool, lifetime time.Duration) (string, error) {
	kind := inviteMessage
	if qr {
		kind, lifetime = inviteQR, qrLifetime
	} else if lifetime != time.Hour && lifetime != 24*time.Hour && lifetime != 7*24*time.Hour {
		return "", errors.New("sharing: unsupported invite lifetime")
	}
	share, err := s.own(ctx, actor, id)
	if err != nil {
		return "", err
	}
	if err := s.maySend(actor); err != nil { // владельцу называем причину, посторонний сюда не дойдёт
		return "", err
	}
	if _, err := s.usable(ctx, share); err != nil {
		return "", ErrNotFound
	}
	_, origin, keys := s.Installation.State()
	if keys == nil {
		return "", ErrNoAddress
	}
	inv := Invite{Installation: keys.InstallationID(), Root: [32]byte(keys.RootPublicKey()), Share: id, QR: qr, Origin: origin}
	if _, err := rand.Read(inv.Secret[:]); err != nil {
		return "", err
	}
	res, err := s.DB.ExecContext(ctx, `INSERT INTO share_invites (share_id, kind, secret_hash, expires_at)
		SELECT id, ?, ?, ? FROM shares WHERE id = ? AND state = 'open'
		AND NOT EXISTS (SELECT 1 FROM share_grants WHERE share_id = shares.id AND state IN ('approved', 'done'))
		ON CONFLICT(share_id, kind) DO UPDATE SET secret_hash = excluded.secret_hash, expires_at = excluded.expires_at`,
		kind, digest(inv.Secret[:]), s.now().Add(lifetime).Unix(), id[:])
	if err != nil {
		return "", err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return "", ErrTaken
	}
	return inv.String(), nil
}

// HideQR гасит QR: экран закрыли. Принятый до этого запрос продолжает действовать.
func (s *Service) HideQR(ctx context.Context, actor Actor, id [16]byte) error {
	if _, err := s.own(ctx, actor, id); err != nil {
		return err
	}
	_, err := s.DB.ExecContext(ctx, "DELETE FROM share_invites WHERE share_id = ? AND kind = 'qr'", id[:])
	return err
}

// Decide разрешает или отклоняет запрос получателя. Разрешить можно одного; остальные при этом отклоняются.
func (s *Service) Decide(ctx context.Context, actor Actor, id [16]byte, grant int64, allow bool) error {
	share, err := s.own(ctx, actor, id)
	if err != nil {
		return err
	}
	if !allow {
		res, err := s.DB.ExecContext(ctx, "UPDATE share_grants SET state = 'denied' WHERE id = ? AND share_id = ? AND state = 'pending'", grant, id[:])
		return decided(res, err)
	}
	if err := s.maySend(actor); err != nil {
		return err
	}
	if _, err := s.usable(ctx, share); err != nil {
		return ErrNotFound
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	if err := s.approve(ctx, tx, id, grant); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	logger.Info("[SHARE] %s разрешил получателя раздачи %x", actor.User, id[:4])
	return nil
}

func decided(res sql.Result, err error) error {
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrTaken
	}
	return nil
}

// approve занимает единственное место получателя и гасит все приглашения раздачи.
func (s *Service) approve(ctx context.Context, tx *sql.Tx, id [16]byte, grant int64) error {
	now := s.now()
	err := decided(tx.ExecContext(ctx, `UPDATE share_grants SET state = 'approved', approved_at = ?
		WHERE id = ? AND share_id = ? AND state = 'pending' AND created_at > ?
		AND EXISTS (SELECT 1 FROM shares WHERE id = share_grants.share_id AND state = 'open')
		AND NOT EXISTS (SELECT 1 FROM share_grants g WHERE g.share_id = share_grants.share_id AND g.state IN ('approved', 'done'))`,
		now.Unix(), grant, id[:], now.Add(-pendingLifetime).Unix()))
	if err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, "UPDATE share_grants SET state = 'denied' WHERE share_id = ? AND state = 'pending'", id[:]); err != nil {
		return err
	}
	_, err = tx.ExecContext(ctx, "DELETE FROM share_invites WHERE share_id = ?", id[:])
	return err
}

// Close закрывает раздачу сразу: начатая выдача обрывается. Свою закрывает владелец, любую — администратор.
func (s *Service) Close(ctx context.Context, actor Actor, id [16]byte) error {
	if _, err := s.own(ctx, actor, id); err != nil {
		nav, navErr := s.OpenNavidrome()
		if navErr != nil {
			return err
		}
		defer nav.Close()
		if a, accErr := findAccount(ctx, nav, actor.User); accErr != nil || !a.admin {
			return err
		}
	}
	res, err := s.DB.ExecContext(ctx, "UPDATE shares SET state = 'closed', closed_at = ? WHERE id = ? AND state = 'open'", s.now().Unix(), id[:])
	if err != nil {
		return err
	}
	s.interrupt(&id)
	if n, _ := res.RowsAffected(); n == 0 {
		return ErrNotFound
	}
	logger.Info("[SHARE] %s закрыл раздачу %x", actor.User, id[:4])
	return s.wipe(ctx)
}

// CloseAll — аварийное «Закрыть всё» из панели Studio.
func (s *Service) CloseAll(ctx context.Context) (int64, error) {
	res, err := s.DB.ExecContext(ctx, "UPDATE shares SET state = 'closed', closed_at = ? WHERE state = 'open'", s.now().Unix())
	if err != nil {
		return 0, err
	}
	s.interrupt(nil)
	n, _ := res.RowsAffected()
	return n, s.wipe(ctx)
}

// wipe стирает секреты завершённых раздач.
func (s *Service) wipe(ctx context.Context) error {
	if _, err := s.DB.ExecContext(ctx, "DELETE FROM share_invites WHERE expires_at <= ? OR share_id IN (SELECT id FROM shares WHERE state != 'open')", s.now().Unix()); err != nil {
		return err
	}
	_, err := s.DB.ExecContext(ctx, "UPDATE share_grants SET key_hash = NULL WHERE key_hash IS NOT NULL AND share_id IN (SELECT id FROM shares WHERE state != 'open')")
	return err
}

// Sweep закрывает раздачи, которыми уже никто не может воспользоваться, и удаляет старую историю. Доступ от неё не
// зависит: сроки проверяются на каждый запрос.
func (s *Service) Sweep(ctx context.Context) error {
	now := s.now()
	if _, err := s.DB.ExecContext(ctx, `UPDATE shares SET state = 'expired', closed_at = ?
		WHERE state = 'open' AND created_at <= ?
		AND NOT EXISTS (SELECT 1 FROM share_invites i WHERE i.share_id = shares.id AND i.expires_at > ?)
		AND NOT EXISTS (SELECT 1 FROM share_grants g WHERE g.share_id = shares.id AND (
			g.state = 'pending' AND g.created_at > ? OR
			g.state = 'approved' AND g.approved_at > ? AND (g.last_active_at = 0 OR g.last_active_at > ?)))`,
		now.Unix(), now.Add(-draftLifetime).Unix(), now.Unix(), now.Add(-pendingLifetime).Unix(),
		now.Add(-grantLifetime).Unix(), now.Add(-grantIdle).Unix()); err != nil {
		return err
	}
	if err := s.wipe(ctx); err != nil {
		return err
	}
	_, err := s.DB.ExecContext(ctx, "DELETE FROM shares WHERE state != 'open' AND closed_at < ?", now.Add(-historyLifetime).Unix())
	return err
}

type shareRow struct {
	id                         [16]byte
	owner, ownerNavID, device  string
	kind, title, origin, state string
	rootDigest, salt           []byte
}

func (s *Service) load(ctx context.Context, id [16]byte) (shareRow, error) {
	r := shareRow{id: id}
	err := s.DB.QueryRowContext(ctx, `SELECT owner, owner_nav_id, device_id, kind, title, origin, state, root_digest, salt
		FROM shares WHERE id = ?`, id[:]).
		Scan(&r.owner, &r.ownerNavID, &r.device, &r.kind, &r.title, &r.origin, &r.state, &r.rootDigest, &r.salt)
	return r, err
}

// own возвращает раздачу её владельцу; чужая неотличима от несуществующей.
func (s *Service) own(ctx context.Context, actor Actor, id [16]byte) (shareRow, error) {
	share, err := s.load(ctx, id)
	if errors.Is(err, sql.ErrNoRows) || err == nil && !strings.EqualFold(share.owner, actor.User) {
		return shareRow{}, ErrNotFound
	}
	return share, err
}

// usable проверяет условия, общие для всех запросов: отдача включена и разрешена владельцу, адрес и ключи установки
// прежние, раздача открыта, устройство владельца не отозвано, сам он есть в Navidrome и это тот же человек.
func (s *Service) usable(ctx context.Context, share shareRow) (account, error) {
	st, err := s.Settings()
	if err != nil {
		return account{}, err
	}
	enabled, origin, keys := s.Installation.State()
	if !st.allows(share.owner) || !enabled || keys == nil || share.state != stateOpen || share.origin != origin ||
		!bytes.Equal(share.rootDigest, digest(keys.RootPublicKey())) {
		return account{}, errNotAllowed
	}
	var devices int
	if err := s.DB.QueryRowContext(ctx, "SELECT COUNT(*) FROM secure_devices WHERE id = ? AND username = ? COLLATE NOCASE",
		share.device, share.owner).Scan(&devices); err != nil {
		return account{}, err
	}
	if devices != 1 {
		return account{}, errNotAllowed
	}
	nav, err := s.OpenNavidrome()
	if err != nil {
		return account{}, err
	}
	defer nav.Close()
	a, err := findAccount(ctx, nav, share.owner)
	if err != nil {
		return account{}, err
	}
	if a.id != share.ownerNavID {
		return account{}, errNotAllowed
	}
	return a, nil
}
