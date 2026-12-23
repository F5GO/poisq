package sharing

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/binary"
	"encoding/json"
	"errors"
	"io"
	"os"
	"unicode/utf8"

	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/securetransport"
)

const (
	// MaxChunk — самый большой кусок файла в одном ответе.
	MaxChunk = 4 << 20

	previewPage     = 100
	maxPeerName     = 64
	copyBuffer      = 256 << 10
	maxTransfers    = 2 // раздач одновременно
	maxPerTransfer  = 4 // запросов одной раздачи одновременно
	claimFixed      = 16 + 32 + 32 + 1
	readRequestSize = 4 + 1 + 16 + 8 + 4
	digestSize      = 4 + 1 + 16
)

// Состояния запроса в ответе claim.
const (
	ClaimPending  byte = 0
	ClaimApproved byte = 1
	ClaimDenied   byte = 2
)

var errInterrupted = errors.New("sharing: share was closed")

// Preview — страница списка раздачи.
type Preview struct {
	Owner string `json:"owner"`
	Kind  string `json:"kind"`
	Title string `json:"title"`
	Count int    `json:"count"`
	Size  int64  `json:"size"`
	Items []Item `json:"items"`
}

func status(w io.Writer, code byte) error {
	_, err := w.Write([]byte{code})
	return err
}

// refuse отвечает на отказ до начала данных. Получателю различимы только «нет доступа» и «попробуйте позже».
func refuse(w io.Writer, err error, denied byte) error {
	if errors.Is(err, errNotAllowed) || errors.Is(err, sql.ErrNoRows) {
		return status(w, denied)
	}
	logger.Warn("[SHARE] Не удалось проверить доступ к раздаче: %v", err)
	return status(w, securetransport.StatusUnavailable)
}

// Guest выполняет preview и claim: у собеседника есть только секрет приглашения.
func (s *Service) Guest(ctx context.Context, op byte, body []byte, w io.Writer) error {
	switch op {
	case securetransport.OpSharePreview:
		if len(body) != 16+32+2 {
			return status(w, securetransport.StatusBadRequest)
		}
		return s.preview(ctx, [16]byte(body), [32]byte(body[16:]), int(binary.BigEndian.Uint16(body[48:])), w)
	case securetransport.OpShareClaim:
		if len(body) < claimFixed || int(body[claimFixed-1]) != len(body)-claimFixed || !utf8.Valid(body[claimFixed:]) {
			return status(w, securetransport.StatusBadRequest)
		}
		state, err := s.claim(ctx, [16]byte(body), [32]byte(body[16:]), [32]byte(body[48:]), clean(string(body[claimFixed:]), maxPeerName))
		if err != nil {
			return refuse(w, err, securetransport.StatusShareUnavailable)
		}
		_, err = w.Write([]byte{securetransport.StatusOK, state})
		return err
	default:
		return status(w, securetransport.StatusUnknownOp)
	}
}

// invited возвращает вид действующего приглашения.
func (s *Service) invited(ctx context.Context, q interface {
	QueryRowContext(context.Context, string, ...any) *sql.Row
}, id [16]byte, secret [32]byte) (kind string, err error) {
	err = q.QueryRowContext(ctx, "SELECT kind FROM share_invites WHERE share_id = ? AND secret_hash = ? AND expires_at > ?",
		id[:], digest(secret[:]), s.now().Unix()).Scan(&kind)
	return kind, err
}

func (s *Service) preview(ctx context.Context, id [16]byte, secret [32]byte, page int, w io.Writer) error {
	if _, err := s.invited(ctx, s.DB, id, secret); err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	share, err := s.load(ctx, id)
	if err == nil {
		_, err = s.usable(ctx, share)
	}
	if err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	out := Preview{Owner: clean(share.owner, 64), Kind: share.kind, Title: share.title, Items: []Item{}}
	rows, err := s.DB.QueryContext(ctx, "SELECT position, meta FROM share_items WHERE share_id = ? ORDER BY position", id[:])
	if err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	defer rows.Close()
	for rows.Next() {
		var position int
		var meta string
		var item Item
		if err = rows.Scan(&position, &meta); err == nil {
			err = json.Unmarshal([]byte(meta), &item)
		}
		if err != nil {
			return refuse(w, err, securetransport.StatusShareUnavailable)
		}
		out.Count++
		if item.Same == 0 {
			out.Size += item.Size
		}
		if position/previewPage == page {
			out.Items = append(out.Items, item)
		}
	}
	if err := rows.Err(); err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	if err := status(w, securetransport.StatusOK); err != nil {
		return err
	}
	return json.NewEncoder(w).Encode(out)
}

// claim записывает запрос получателя или возвращает состояние прежнего: потерянный ответ ничего не портит.
func (s *Service) claim(ctx context.Context, id [16]byte, secret, key [32]byte, peer string) (byte, error) {
	share, err := s.load(ctx, id)
	if err != nil {
		return 0, err
	}
	if _, err := s.usable(ctx, share); err != nil {
		return 0, err
	}
	// Уже известный ключ сильнее приглашения: после подтверждения приглашений нет, а состояние узнать нужно.
	if state, err := s.claimState(ctx, id, key); !errors.Is(err, sql.ErrNoRows) {
		return state, err
	}
	if _, err := s.invited(ctx, s.DB, id, secret); err != nil {
		return 0, err
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	// Запись идёт первой: она берёт блокировку, и проверки внутри транзакции видят окончательное состояние.
	// Совпавшие эмодзи — отказ: иначе перехвативший приглашение подобрал бы ключ с теми же эмодзи, что у получателя.
	now := s.now()
	res, err := tx.ExecContext(ctx, `INSERT INTO share_grants (share_id, key_hash, emoji, peer, state, created_at)
		SELECT id, ?, ?, ?, 'pending', ? FROM shares WHERE id = ? AND state = 'open'
		AND (SELECT COUNT(*) FROM share_grants g WHERE g.share_id = shares.id AND g.state = 'pending') < ?
		AND NOT EXISTS (SELECT 1 FROM share_grants g WHERE g.share_id = shares.id AND g.state IN ('approved', 'done'))
		ON CONFLICT DO NOTHING`,
		digest(key[:]), Emoji(id, key), peer, now.Unix(), id[:], maxPendingGrants)
	if err != nil {
		return 0, err
	}
	if n, _ := res.RowsAffected(); n == 0 {
		_ = tx.Rollback()
		return s.claimState(ctx, id, key) // та же заявка могла прийти дважды одновременно
	}
	kind, err := s.invited(ctx, tx, id, secret)
	if err != nil {
		return 0, err
	}
	state := ClaimPending
	if kind == inviteQR { // показ QR — уже согласие владельца
		grant, err := res.LastInsertId()
		if err != nil {
			return 0, err
		}
		if err := s.approve(ctx, tx, id, grant); err != nil {
			return 0, err
		}
		state = ClaimApproved
	}
	if err := tx.Commit(); err != nil {
		return 0, err
	}
	logger.Info("[SHARE] Запрос на раздачу %x от %q", id[:4], peer)
	return state, nil
}

func (s *Service) claimState(ctx context.Context, id [16]byte, key [32]byte) (byte, error) {
	var state string
	if err := s.DB.QueryRowContext(ctx, "SELECT state FROM share_grants WHERE share_id = ? AND key_hash = ?",
		id[:], digest(key[:])).Scan(&state); err != nil {
		return 0, err
	}
	switch state {
	case statePending:
		return ClaimPending, nil
	case stateApproved:
		return ClaimApproved, nil
	default:
		return ClaimDenied, nil
	}
}

type grantRow struct {
	share [16]byte
	state string
}

// loadGrant читает получателя; просроченный подтверждённый неотличим от отсутствующего.
func (s *Service) loadGrant(ctx context.Context, where string, args ...any) (id int64, g grantRow, err error) {
	var share []byte
	now := s.now()
	err = s.DB.QueryRowContext(ctx, `SELECT id, share_id, state FROM share_grants WHERE `+where+`
		AND (state = 'done' OR state = 'approved' AND approved_at > ? AND (last_active_at = 0 OR last_active_at > ?))`,
		append(args, now.Add(-grantLifetime).Unix(), now.Add(-grantIdle).Unix())...).Scan(&id, &share, &g.state)
	if err == nil && len(share) != 16 {
		err = errNotAllowed
	}
	if err == nil {
		g.share = [16]byte(share)
	}
	return id, g, err
}

// Open проверяет подтверждённый ключ получателя перед привязкой сессии.
func (s *Service) Open(ctx context.Context, body []byte) (int64, byte) {
	if len(body) != 16+32 {
		return 0, securetransport.StatusBadRequest
	}
	grant, g, err := s.loadGrant(ctx, "share_id = ? AND key_hash = ?", body[:16], digest(body[16:]))
	if err == nil {
		var share shareRow
		if share, err = s.load(ctx, g.share); err == nil {
			_, err = s.usable(ctx, share)
		}
	}
	switch {
	case err == nil:
		return grant, securetransport.StatusOK
	case errors.Is(err, errNotAllowed) || errors.Is(err, sql.ErrNoRows):
		return 0, securetransport.StatusShareUnavailable
	default:
		logger.Warn("[SHARE] Не удалось проверить получателя: %v", err)
		return 0, securetransport.StatusUnavailable
	}
}

// Serve выполняет запрос подтверждённого получателя.
func (s *Service) Serve(ctx context.Context, grant int64, op byte, body []byte, w io.Writer) error {
	_, g, err := s.loadGrant(ctx, "id = ?", grant)
	if err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	if op == securetransport.OpShareDone {
		if len(body) != 0 {
			return status(w, securetransport.StatusBadRequest)
		}
		return s.done(ctx, grant, g, w)
	}
	// Сначала запись в список выдач, потом проверка прав: закрытие либо увидит выдачу, либо его увидит проверка.
	ctx, release, ok := s.begin(ctx, g.share)
	if !ok {
		return status(w, securetransport.StatusRateLimited)
	}
	defer release()
	switch op {
	case securetransport.OpShareRead:
		return s.read(ctx, grant, g.share, body, w)
	case securetransport.OpShareDigest:
		return s.digest(ctx, g.share, body, w)
	default:
		return status(w, securetransport.StatusUnknownOp)
	}
}

// open проверяет все условия отдачи и открывает файл номер index.
func (s *Service) open(ctx context.Context, id [16]byte, index uint32, kind byte) (*sharedFile, shareRow, error) {
	share, err := s.load(ctx, id)
	if err != nil {
		return nil, share, err
	}
	// usable требует открытой раздачи: «готово» и закрытие меняют её состояние, даже если случились только что.
	a, err := s.usable(ctx, share)
	if err != nil {
		return nil, share, err
	}
	var songID string
	if err := s.DB.QueryRowContext(ctx, "SELECT song_id FROM share_items WHERE share_id = ? AND position = ?", id[:], index).Scan(&songID); err != nil {
		return nil, share, itemError(err)
	}
	nav, err := s.OpenNavidrome()
	if err != nil {
		return nil, share, err
	}
	defer nav.Close()
	song, err := findSong(ctx, nav, a, songID)
	if err != nil {
		return nil, share, itemError(err)
	}
	rel, err := s.relativePath(song.libraryPath, song.filePath)
	if err != nil {
		return nil, share, itemError(err)
	}
	root, err := os.OpenRoot(s.MusicPath)
	if err != nil {
		return nil, share, err
	}
	defer root.Close()
	f, err := openKind(root, rel, kind, share.salt)
	return f, share, itemError(err)
}

// errItem — раздача доступна, а этот файл нет: получатель может взять остальные.
var errItem = errors.New("sharing: item is not available")

func itemError(err error) error {
	if err != nil && (missing(err) || errors.Is(err, sql.ErrNoRows)) {
		return errItem
	}
	return err
}

func refuseFile(w io.Writer, err error) error {
	if errors.Is(err, errItem) {
		return status(w, securetransport.StatusForbidden)
	}
	return refuse(w, err, securetransport.StatusShareUnavailable)
}

// read отвечает: status · версия [16] · полный размер u64 · байты. Если файл изменился во время чтения, ответ обрывается
// без последней записи, и получатель его отбрасывает.
func (s *Service) read(ctx context.Context, grant int64, id [16]byte, body []byte, w io.Writer) error {
	if len(body) != readRequestSize {
		return status(w, securetransport.StatusBadRequest)
	}
	want := [16]byte(body[5:])
	offset, length := binary.BigEndian.Uint64(body[21:]), int64(binary.BigEndian.Uint32(body[29:]))
	if length == 0 || length > MaxChunk {
		return status(w, securetransport.StatusBadRequest)
	}
	f, share, err := s.open(ctx, id, binary.BigEndian.Uint32(body), body[4])
	if err != nil {
		return refuseFile(w, err)
	}
	defer f.Close()
	if want != [16]byte{} && want != f.version {
		return status(w, securetransport.StatusShareChanged)
	}
	if offset > uint64(f.size) {
		return status(w, securetransport.StatusBadRequest)
	}
	head := append([]byte{securetransport.StatusOK}, f.version[:]...)
	if _, err := w.Write(binary.BigEndian.AppendUint64(head, uint64(f.size))); err != nil {
		return err
	}
	length = min(length, f.size-int64(offset))
	sent, err := copyContext(ctx, w, io.NewSectionReader(f, int64(offset), length))
	if _, dbErr := s.DB.ExecContext(context.WithoutCancel(ctx), "UPDATE share_grants SET last_active_at = ?, sent_bytes = sent_bytes + ? WHERE id = ?",
		s.now().Unix(), sent, grant); dbErr != nil && err == nil {
		err = dbErr
	}
	if err == nil && (sent != length || !f.unchanged(share.salt)) {
		err = errors.New("sharing: file changed while reading")
	}
	return err
}

// digest отвечает: status · версия [16] · размер u64 · SHA-256 [32]. Хэш аудио запоминается вместе с версией файла.
func (s *Service) digest(ctx context.Context, id [16]byte, body []byte, w io.Writer) error {
	if len(body) != digestSize {
		return status(w, securetransport.StatusBadRequest)
	}
	index, kind, want := binary.BigEndian.Uint32(body), body[4], [16]byte(body[5:])
	f, share, err := s.open(ctx, id, index, kind)
	if err != nil {
		return refuseFile(w, err)
	}
	defer f.Close()
	if want != [16]byte{} && want != f.version {
		return status(w, securetransport.StatusShareChanged)
	}
	var sum []byte
	if kind == FileAudio {
		err := s.DB.QueryRowContext(ctx, "SELECT sha256 FROM share_items WHERE share_id = ? AND position = ? AND sha256_version = ?",
			id[:], index, f.version[:]).Scan(&sum)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return refuseFile(w, err)
		}
	}
	if len(sum) != sha256.Size {
		h := sha256.New()
		n, err := copyContext(ctx, h, io.NewSectionReader(f, 0, f.size))
		if err != nil {
			return err
		}
		if n != f.size || !f.unchanged(share.salt) {
			return status(w, securetransport.StatusShareChanged)
		}
		sum = h.Sum(nil)
		if kind == FileAudio {
			if _, err := s.DB.ExecContext(ctx, "UPDATE share_items SET sha256 = ?, sha256_version = ? WHERE share_id = ? AND position = ?",
				sum, f.version[:], id[:], index); err != nil {
				return refuseFile(w, err)
			}
		}
	}
	out := append([]byte{securetransport.StatusOK}, f.version[:]...)
	out = binary.BigEndian.AppendUint64(out, uint64(f.size))
	_, err = w.Write(append(out, sum...))
	return err
}

// done завершает раздачу и гасит ключ получателя. Повтор в той же сессии — успех.
func (s *Service) done(ctx context.Context, grant int64, g grantRow, w io.Writer) error {
	if g.state == stateDone {
		return status(w, securetransport.StatusOK)
	}
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	defer tx.Rollback()
	err = decided(tx.ExecContext(ctx, "UPDATE shares SET state = 'done', closed_at = ? WHERE id = ? AND state = 'open'", s.now().Unix(), g.share[:]))
	if errors.Is(err, ErrTaken) {
		return status(w, securetransport.StatusShareUnavailable) // закрыта раньше
	}
	if err == nil {
		_, err = tx.ExecContext(ctx, "UPDATE share_grants SET state = 'done', key_hash = NULL WHERE id = ?", grant)
	}
	if err == nil {
		err = tx.Commit()
	}
	if err != nil {
		return refuse(w, err, securetransport.StatusShareUnavailable)
	}
	s.interrupt(&g.share)
	logger.Info("[SHARE] Раздача %x передана", g.share[:4])
	return status(w, securetransport.StatusOK)
}

func copyContext(ctx context.Context, w io.Writer, r io.Reader) (int64, error) {
	buf := make([]byte, copyBuffer)
	var total int64
	for {
		if ctx.Err() != nil {
			return total, errInterrupted
		}
		n, err := r.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return total, werr
			}
			total += int64(n)
		}
		if err == io.EOF {
			return total, nil
		}
		if err != nil {
			return total, err
		}
	}
}

// transfer — один выполняемый запрос раздачи.
type transfer struct{ cancel context.CancelFunc }

func (s *Service) begin(parent context.Context, id [16]byte) (context.Context, func(), bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	running := s.active[id]
	if running == nil && len(s.active) >= maxTransfers || len(running) >= maxPerTransfer {
		return nil, nil, false
	}
	if running == nil {
		running = make(map[*transfer]struct{})
		s.active[id] = running
	}
	ctx, cancel := context.WithCancel(parent)
	t := &transfer{cancel}
	running[t] = struct{}{}
	return ctx, func() {
		cancel()
		s.mu.Lock()
		defer s.mu.Unlock()
		if delete(running, t); len(running) == 0 {
			delete(s.active, id)
		}
	}, true
}

// interruptUnless обрывает выдачи пользователей, которым отправка больше не разрешена.
func (s *Service) interruptUnless(allowed func(string) bool) {
	s.mu.Lock()
	ids := make([][16]byte, 0, len(s.active))
	for id := range s.active {
		ids = append(ids, id)
	}
	s.mu.Unlock()
	for _, id := range ids {
		if share, err := s.load(context.Background(), id); err != nil || !allowed(share.owner) {
			s.interrupt(&id)
		}
	}
}

// interrupt обрывает выдачи раздачи id или всех, если id не задан.
func (s *Service) interrupt(id *[16]byte) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for key, running := range s.active {
		if id == nil || key == *id {
			for t := range running {
				t.cancel()
			}
		}
	}
}
