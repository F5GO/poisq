package sharing

import (
	"context"
	"crypto/sha256"
	"encoding/json"
	"errors"
	"fmt"
	"io/fs"
	"math/rand/v2"
	"os"
	"path/filepath"
	"time"
	"unicode/utf8"

	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/metadata"
	"github.com/F5GO/poisq/internal/securetransport"
)

// Работа приёма: запрос доступа, скачивание в карантин, проверка. Источник правды — база: смещение записывается после
// fsync куска, поэтому после обрыва или сбоя загрузка продолжается с записанного места.

// Состояния файла приёма.
const (
	itemNew       = "new"
	itemSame      = "same"      // повтор более раннего места в плейлисте
	itemHave      = "have"      // такой трек уже есть
	itemReady     = "ready"     // скачан и проверен
	itemSkipped   = "skipped"   // получить нельзя
	itemPublished = "published" // лежит в медиатеке
)

const (
	maxImportTransfers = 2
	maxImportClaims    = 8
	callTimeout        = 10 * time.Minute
	claimTimeout       = 30 * time.Second
	maxFileFailures    = 2
	maxIdentityRetries = 5
	maxCoverPixels     = 50_000_000
	indexPatience      = 24 * time.Hour
	rescanEvery        = 10 * time.Minute
)

var errNoRoom = errors.New("sharing: waiting for free space")

type importRow struct {
	id                                      [16]byte
	state, claim, secret, dir, kind, title  string
	requester, requesterID, requesterDevice string
	approver, approverID, approverDevice    string
	playlist                                string
	playlistTried                           bool
	library, progress, scanAt               int64
	attempts                                int
	installation, root                      []byte
}

type importItem struct {
	position     int
	meta         Item
	state        string
	version      [16]byte
	size, offset int64
	failures     int
	target, song string
}

func (r *Receiver) load(ctx context.Context, id [16]byte) (importRow, error) {
	i := importRow{id: id}
	err := r.DB.QueryRowContext(ctx, `SELECT state, claim, secret_enc, library_dir, kind, title, requester, requester_nav_id, requester_device,
		approver, approver_nav_id, approver_device, playlist_id, playlist_tried, library_id, progress_at, scan_at,
		attempts, installation, root_key FROM share_imports WHERE id = ?`, id[:]).
		Scan(&i.state, &i.claim, &i.secret, &i.dir, &i.kind, &i.title, &i.requester, &i.requesterID, &i.requesterDevice,
			&i.approver, &i.approverID, &i.approverDevice, &i.playlist, &i.playlistTried, &i.library, &i.progress, &i.scanAt,
			&i.attempts, &i.installation, &i.root)
	return i, err
}

func (r *Receiver) items(ctx context.Context, id [16]byte) ([]importItem, error) {
	rows, err := r.DB.QueryContext(ctx, `SELECT position, meta, state, version, size, offset, failures, target, song_id
		FROM share_import_items WHERE import_id = ? ORDER BY position`, id[:])
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []importItem
	for rows.Next() {
		var i importItem
		var meta string
		var version []byte
		if err := rows.Scan(&i.position, &meta, &i.state, &version, &i.size, &i.offset, &i.failures, &i.target, &i.song); err != nil {
			return nil, err
		}
		if err := json.Unmarshal([]byte(meta), &i.meta); err != nil {
			return nil, err
		}
		copy(i.version[:], version)
		out = append(out, i)
	}
	return out, rows.Err()
}

func (r *Receiver) saveItem(ctx context.Context, id [16]byte, i importItem) error {
	_, err := r.DB.ExecContext(ctx, `UPDATE share_import_items SET state = ?, version = ?, size = ?, offset = ?, failures = ?, target = ?, song_id = ?
		WHERE import_id = ? AND position = ?`, i.state, i.version[:], i.size, i.offset, i.failures, i.target, i.song, id[:], i.position)
	return err
}

// Run выполняет приёмы, пока не закончится ctx.
func (r *Receiver) Run(ctx context.Context) {
	ticker := time.NewTicker(2 * time.Second)
	defer ticker.Stop()
	for {
		if r.enabled() {
			r.start(ctx)
		} else {
			r.interrupt()
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		case <-r.wake:
		}
	}
}

func (r *Receiver) interrupt() {
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, run := range r.running {
		run.cancel()
	}
}

// start запускает всё, чему пора. Запросы доступа не ждут чужих загрузок: QR живёт 10 минут.
func (r *Receiver) start(ctx context.Context) {
	rows, err := r.DB.QueryContext(ctx, `SELECT id, claim = 'granted' OR state != 'accepted' AND state != 'pending' FROM share_imports
		WHERE next_at <= ? AND (state IN ('accepted', 'publishing', 'indexing') OR state = 'pending' AND claim = '') ORDER BY next_at, created_at`, r.now().Unix())
	if err != nil {
		if ctx.Err() == nil {
			logger.Warn("[SHARE] Очередь приёма не прочитана: %v", err)
		}
		return
	}
	defer rows.Close()
	r.mu.Lock()
	defer r.mu.Unlock()
	busy := map[bool]int{}
	for _, run := range r.running {
		busy[run.transfer]++
	}
	for rows.Next() {
		var raw []byte
		var transfer bool
		if err := rows.Scan(&raw, &transfer); err != nil || len(raw) != 16 {
			continue
		}
		id, limit := [16]byte(raw), maxImportClaims
		if transfer {
			limit = maxImportTransfers
		}
		if r.running[id] != nil || busy[transfer] >= limit {
			continue
		}
		busy[transfer]++
		runCtx, cancel := context.WithCancel(ctx)
		r.running[id] = &importRun{cancel: cancel, transfer: transfer}
		go func() {
			defer cancel()
			r.work(runCtx, id)
		}()
	}
}

// work делает один подход к приёму и решает, когда следующий.
func (r *Receiver) work(ctx context.Context, id [16]byte) {
	err := r.step(ctx, id)
	background := context.WithoutCancel(ctx)
	if err != nil && ctx.Err() == nil {
		r.postpone(background, id, err)
	}
	r.mu.Lock()
	delete(r.running, id)
	r.mu.Unlock()
	if i, err := r.load(background, id); err == nil && (i.state == importDone || i.state == importFailed || i.state == importDeclined || i.state == importCancelled) {
		r.discard(background, id)
	}
	r.poke()
}

func (r *Receiver) postpone(ctx context.Context, id [16]byte, cause error) {
	i, err := r.load(ctx, id)
	if err != nil {
		logger.Warn("[SHARE] Приём %x: %v", id[:4], err)
		return
	}
	note := "retry"
	var httpErr securetransport.HTTPStatusError
	switch {
	case errors.Is(cause, errNoRoom):
		note = "space"
	case errors.Is(cause, securetransport.ErrServerIdentity):
		if note = "identity"; i.attempts+1 >= maxIdentityRetries {
			_ = r.finish(ctx, id, importFailed, "identity", importPending, importAccepted)
			return
		}
	case errors.Is(cause, ErrPeer), errors.As(cause, &httpErr):
		note = "offline"
	case errors.Is(cause, fs.ErrPermission):
		note = "write"
	}
	logger.Warn("[SHARE] Приём %x отложен: %v", id[:4], cause)
	pause := min(2*time.Second<<min(i.attempts, 9), 10*time.Minute)
	pause += time.Duration(rand.Int64N(int64(pause)/4 + 1))
	_, _ = r.DB.ExecContext(ctx, "UPDATE share_imports SET attempts = attempts + 1, note = ?, next_at = ? WHERE id = ?",
		note, r.now().Add(pause).Unix(), id[:])
}

func (r *Receiver) later(ctx context.Context, id [16]byte, pause time.Duration) error {
	_, err := r.DB.ExecContext(ctx, "UPDATE share_imports SET attempts = attempts + 1, note = '', next_at = ? WHERE id = ?", r.now().Add(pause).Unix(), id[:])
	return err
}

func (r *Receiver) step(ctx context.Context, id [16]byte) error {
	i, err := r.load(ctx, id)
	if err != nil {
		return err
	}
	if i.state == importAccepted || i.state == importPublishing {
		if ok, err := r.stillAdmin(ctx, i); err != nil {
			return err
		} else if !ok { // разрешивший больше не администратор: его согласие не действует
			return r.finish(ctx, id, importFailed, "approver", importAccepted, importPublishing)
		}
	}
	switch i.state {
	case importPending, importAccepted:
		return r.receive(ctx, i)
	case importPublishing:
		return r.publish(ctx, i)
	case importIndexing:
		return r.index(ctx, i)
	default:
		return nil
	}
}

func (r *Receiver) stillAdmin(ctx context.Context, i importRow) (bool, error) {
	nav, err := r.OpenNavidrome()
	if err != nil {
		return false, err
	}
	defer nav.Close()
	a, err := findAccount(ctx, nav, i.approver)
	if errors.Is(err, errNotAllowed) {
		return false, nil
	}
	return a.admin && a.id == i.approverID, err
}

func (r *Receiver) receive(ctx context.Context, i importRow) error {
	plain, err := r.Cipher.Decrypt(i.secret)
	if err != nil {
		return err
	}
	var secret importSecret
	if err := json.Unmarshal([]byte(plain), &secret); err != nil || len(secret.Key) != 32 {
		return errors.New("sharing: malformed import secret")
	}
	inv, err := ParseInvite(secret.Invite)
	if err != nil {
		return err
	}
	key := [32]byte(secret.Key)
	remote, err := r.dial(ctx, inv)
	if err != nil {
		return err
	}
	if i.claim != claimGranted {
		callCtx, cancel := context.WithTimeout(ctx, claimTimeout)
		state, err := remote.Claim(callCtx, key, i.requester)
		cancel()
		if errors.Is(err, ErrUnavailable) {
			return r.finish(ctx, i.id, importFailed, "closed", importPending, importAccepted)
		}
		if err != nil {
			return peerError(err)
		}
		switch state {
		case ClaimDenied:
			return r.finish(ctx, i.id, importFailed, "denied", importPending, importAccepted)
		case ClaimPending:
			if _, err := r.DB.ExecContext(ctx, "UPDATE share_imports SET claim = ? WHERE id = ?", claimSent, i.id[:]); err != nil {
				return err
			}
			pause := 5 * time.Second
			if i.attempts > 24 { // первые две минуты человек ещё смотрит на экран
				pause = time.Minute
			}
			return r.later(ctx, i.id, pause)
		}
		if _, err := r.DB.ExecContext(ctx, "UPDATE share_imports SET claim = ?, attempts = 0, note = '', next_at = 0, progress_at = ? WHERE id = ?",
			claimGranted, r.now().Unix(), i.id[:]); err != nil {
			return err
		}
		return nil // дальше — отдельным подходом: загрузки идут не больше двух сразу
	}
	if i.state != importAccepted {
		return nil
	}
	return r.download(ctx, i, remote, key)
}

func (r *Receiver) dial(ctx context.Context, inv Invite) (*Remote, error) {
	ctx, cancel := context.WithTimeout(ctx, claimTimeout)
	defer cancel()
	remote, err := DialRemote(ctx, r.Transport, inv)
	return remote, peerError(err)
}

// peerError помечает ошибки связи с отправителем, чтобы приложение назвало причину.
func peerError(err error) error {
	if err == nil || errors.Is(err, ErrUnavailable) || errors.Is(err, ErrItemUnavailable) || errors.Is(err, ErrChanged) {
		return err
	}
	return errors.Join(ErrPeer, err)
}

func (r *Receiver) download(ctx context.Context, i importRow, remote *Remote, key [32]byte) error {
	items, err := r.items(ctx, i.id)
	if err != nil {
		return err
	}
	if err := r.markExisting(ctx, i, items); err != nil {
		return err
	}
	root, err := r.openLibrary(i.dir)
	if err != nil {
		return err
	}
	defer root.Close()
	if err := prepareQuarantine(root, i.id); err != nil {
		return err
	}
	callCtx, cancel := context.WithTimeout(ctx, claimTimeout)
	err = remote.Resume(callCtx, key)
	cancel()
	if err == nil {
		err = r.fetchAll(ctx, i, remote, root, items)
	}
	if errors.Is(err, ErrUnavailable) { // отправитель закрыл доступ или вышел срок
		return r.finish(ctx, i.id, importFailed, "closed", importAccepted)
	}
	if err != nil {
		return err
	}
	good := 0
	for _, it := range items {
		if it.state == itemReady || it.state == itemHave {
			good++
		}
	}
	if good == 0 {
		return r.finish(ctx, i.id, importFailed, "files", importAccepted)
	}
	r.release(ctx, remote)
	// С этого места связь с отправителем не нужна, секреты больше ни к чему.
	return decided(r.DB.ExecContext(ctx, `UPDATE share_imports SET state = 'publishing', secret_enc = '', attempts = 0, note = '', next_at = 0,
		progress_at = ? WHERE id = ? AND state = 'accepted'`, r.now().Unix(), i.id[:]))
}

// release сообщает отправителю, что всё получено. Не удалось — доступ закроет срок.
func (r *Receiver) release(ctx context.Context, remote *Remote) {
	for attempt := 0; attempt < 3 && ctx.Err() == nil; attempt++ {
		callCtx, cancel := context.WithTimeout(ctx, claimTimeout)
		err := remote.Done(callCtx)
		cancel()
		if err == nil || errors.Is(err, ErrUnavailable) {
			return
		}
		select {
		case <-ctx.Done():
		case <-time.After(time.Second << attempt):
		}
	}
	logger.Warn("[SHARE] Отправитель не подтвердил завершение: доступ закроется по сроку")
}

// markExisting отмечает треки, которые уже есть в выбранной библиотеке: качать их не нужно.
func (r *Receiver) markExisting(ctx context.Context, i importRow, items []importItem) error {
	nav, err := r.OpenNavidrome()
	if err != nil {
		return err
	}
	defer nav.Close()
	list := make([]Item, len(items))
	for n := range items {
		list[n] = items[n].meta
	}
	found, err := existing(ctx, nav, account{admin: true}, i.library, list)
	if err != nil {
		return err
	}
	for n, song := range found {
		if it := &items[n]; it.state == itemNew && it.offset == 0 {
			it.state, it.song = itemHave, song
			if err := r.saveItem(ctx, i.id, *it); err != nil {
				return err
			}
		}
	}
	return nil
}

// prepareQuarantine создаёт закрытую папку, которую не видит Navidrome.
func prepareQuarantine(root *os.Root, id [16]byte) error {
	for _, dir := range []string{quarantine, quarantineDir(id)} {
		if err := root.Mkdir(dir, 0o700); err != nil && !errors.Is(err, fs.ErrExist) {
			return err
		}
		if info, err := root.Lstat(dir); err != nil || !info.IsDir() {
			return fmt.Errorf("sharing: %s is not a folder", quarantine)
		}
	}
	f, err := root.OpenFile(filepath.Join(quarantine, ".ndignore"), os.O_WRONLY|os.O_CREATE, 0o600)
	if err != nil {
		return err
	}
	return f.Close()
}

// В карантине файлы получают свои имена: чужие имена и расширения на диск не попадают.
func partName(id [16]byte, position int, kind string) string {
	return filepath.Join(quarantineDir(id), fmt.Sprintf("%04d.%s", position, kind))
}

func (r *Receiver) fetchAll(ctx context.Context, i importRow, remote *Remote, root *os.Root, items []importItem) error {
	var left int64
	for _, it := range items {
		if it.state == itemNew {
			left += it.meta.Size - it.offset
		}
	}
	for n := range items {
		it := &items[n]
		if it.state != itemNew {
			continue
		}
		free, err := r.FreeSpace(root.Name())
		if err != nil {
			return err
		}
		if free < uint64(max(left, 0))+freeReserve {
			return errNoRoom
		}
		left -= it.meta.Size - it.offset
		if err := r.fetch(ctx, i, remote, root, it); err != nil {
			return err
		}
	}
	covers := map[string]bool{}
	for _, it := range items {
		if it.state != itemReady {
			continue
		}
		if album := matchKey("", it.meta.AlbumArtist, it.meta.Album); it.meta.Cover && !covers[album] {
			covers[album] = true
			if err := r.fetchSmall(ctx, i.id, remote, root, it.position, FileCover); err != nil {
				return err
			}
		}
		if it.meta.Lyrics {
			if err := r.fetchSmall(ctx, i.id, remote, root, it.position, FileLyrics); err != nil {
				return err
			}
		}
	}
	return nil
}

// restart начинает файл заново; после повторной неудачи файл пропускается, остальные продолжаются.
func (r *Receiver) restart(ctx context.Context, id [16]byte, it *importItem, why string) error {
	it.version, it.size, it.offset = [16]byte{}, 0, 0
	if it.failures++; it.failures >= maxFileFailures {
		logger.Warn("[SHARE] Приём %x: файл %d пропущен: %s", id[:4], it.position, why)
		it.state = itemSkipped
	}
	return r.saveItem(ctx, id, *it)
}

func (r *Receiver) skip(ctx context.Context, id [16]byte, it *importItem, why string) error {
	it.failures = maxFileFailures
	return r.restart(ctx, id, it, why)
}

// fetch докачивает один файл и проверяет его. Возвращает ошибку, только если продолжать приём сейчас нельзя.
func (r *Receiver) fetch(ctx context.Context, i importRow, remote *Remote, root *os.Root, it *importItem) error {
	name := partName(i.id, it.position, "part")
	// Полные права до umask: в папках с ACL файл должен унаследовать их целиком. Чужих сюда не пускает сама папка (0700).
	f, err := root.OpenFile(name, os.O_RDWR|os.O_CREATE, 0o666)
	if err != nil {
		return err
	}
	defer f.Close()
	drop := func(err error) error {
		if it.state == itemSkipped {
			_ = root.Remove(name)
		}
		return err
	}
	for it.state == itemNew {
		info, err := f.Stat()
		if err != nil {
			return err
		}
		if info.Size() < it.offset { // запись не дошла до диска
			it.version, it.size, it.offset = [16]byte{}, 0, 0
		}
		if err := f.Truncate(it.offset); err != nil {
			return err
		}
		done, err := r.fetchBody(ctx, i, remote, f, it)
		if err != nil {
			return err
		}
		if done {
			break
		}
	}
	if it.state != itemNew {
		return drop(nil)
	}

	callCtx, cancel := context.WithTimeout(ctx, callTimeout)
	want, size, err := remote.Digest(callCtx, uint32(it.position), FileAudio, it.version)
	cancel()
	switch {
	case errors.Is(err, ErrChanged):
		if err := r.restart(ctx, i.id, it, "изменился у отправителя"); err != nil || it.state != itemNew {
			return drop(err)
		}
		return r.fetch(ctx, i, remote, root, it)
	case errors.Is(err, ErrItemUnavailable):
		return drop(r.skip(ctx, i.id, it, "недоступен у отправителя"))
	case err != nil:
		return peerError(err)
	}
	got, stored, err := fileDigest(root, name) // читаем с диска: проверяется то, что действительно записано
	if err != nil {
		return err
	}
	if got != want || size != it.size || stored != it.size {
		if err := r.restart(ctx, i.id, it, "не совпала контрольная сумма"); err != nil || it.state != itemNew {
			return drop(err)
		}
		return r.fetch(ctx, i, remote, root, it)
	}
	if err := r.Probe(ctx, filepath.Join(root.Name(), name), it.meta.Ext); err != nil {
		if ctx.Err() != nil {
			return ctx.Err()
		}
		return drop(r.skip(ctx, i.id, it, "не похож на аудио: "+err.Error()))
	}
	it.state = itemReady
	_, err = r.DB.ExecContext(ctx, "UPDATE share_import_items SET state = ?, sha256 = ? WHERE import_id = ? AND position = ?", it.state, got[:], i.id[:], it.position)
	return err
}

// fetchBody качает файл до конца; false — файл начат заново или пропущен.
func (r *Receiver) fetchBody(ctx context.Context, i importRow, remote *Remote, f *os.File, it *importItem) (bool, error) {
	// После неудач куски меньше: по медленной сети большой может не успеть дойти.
	length := MaxChunk >> min(i.attempts, 5)
	for it.size == 0 || it.offset < it.size {
		callCtx, cancel := context.WithTimeout(ctx, callTimeout)
		c, err := remote.Read(callCtx, uint32(it.position), FileAudio, it.version, it.offset, length)
		cancel()
		switch {
		case errors.Is(err, ErrChanged):
			return false, r.restart(ctx, i.id, it, "изменился у отправителя")
		case errors.Is(err, ErrItemUnavailable):
			return false, r.skip(ctx, i.id, it, "недоступен у отправителя")
		case err != nil:
			return false, peerError(err)
		}
		if c.Size == 0 || c.Size > it.meta.Size { // больше, чем показали человеку и чем разрешил администратор
			return false, r.skip(ctx, i.id, it, "размер не совпадает со списком")
		}
		if it.size != 0 && (c.Version != it.version || c.Size != it.size) || len(c.Data) == 0 {
			return false, r.restart(ctx, i.id, it, "изменился у отправителя")
		}
		if _, err := f.WriteAt(c.Data, it.offset); err != nil {
			return false, err
		}
		if err := f.Sync(); err != nil {
			return false, err
		}
		it.version, it.size, it.offset = c.Version, c.Size, it.offset+int64(len(c.Data))
		if err := r.saveItem(ctx, i.id, *it); err != nil {
			return false, err
		}
		if _, err := r.DB.ExecContext(ctx, "UPDATE share_imports SET attempts = 0, note = '', progress_at = ? WHERE id = ?", r.now().Unix(), i.id[:]); err != nil {
			return false, err
		}
	}
	return true, nil
}

// fetchSmall получает обложку или текст. Они необязательны: негодный файл просто не добавляется.
func (r *Receiver) fetchSmall(ctx context.Context, id [16]byte, remote *Remote, root *os.Root, position int, kind byte) error {
	name, limit := partName(id, position, "cover"), int64(maxCover)
	if kind == FileLyrics {
		name, limit = partName(id, position, "lrc"), maxLyrics
	}
	if _, err := root.Lstat(name); err == nil {
		return nil
	}
	var data []byte
	var version [16]byte
	for size := int64(1); int64(len(data)) < size; {
		callCtx, cancel := context.WithTimeout(ctx, callTimeout)
		c, err := remote.Read(callCtx, uint32(position), kind, version, int64(len(data)), MaxChunk)
		cancel()
		if errors.Is(err, ErrItemUnavailable) || errors.Is(err, ErrChanged) {
			return nil
		}
		if err != nil {
			return peerError(err)
		}
		if c.Size > limit || len(c.Data) == 0 {
			return nil
		}
		size, version, data = c.Size, c.Version, append(data, c.Data...)
	}
	callCtx, cancel := context.WithTimeout(ctx, callTimeout)
	want, _, err := remote.Digest(callCtx, uint32(position), kind, version)
	cancel()
	if errors.Is(err, ErrItemUnavailable) || errors.Is(err, ErrChanged) {
		return nil
	}
	if err != nil {
		return peerError(err)
	}
	if sha256.Sum256(data) != want || kind == FileCover && coverExt(data) == "" || kind == FileLyrics && !plainText(data) {
		return nil
	}
	tmp := name + ".tmp"
	f, err := root.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o666)
	if err != nil {
		return err
	}
	_, err = f.Write(data)
	if err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return root.Rename(tmp, name)
}

// coverExt возвращает расширение картинки или пустую строку, если это не JPEG и не PNG разумного размера.
func coverExt(data []byte) string {
	info := metadata.DetectImageBytes(data)
	if !info.Valid || info.Width <= 0 || info.Height <= 0 || int64(info.Width)*int64(info.Height) > maxCoverPixels {
		return ""
	}
	return map[string]string{"jpeg": ".jpg", "png": ".png"}[info.Format]
}

func plainText(data []byte) bool {
	if !utf8.Valid(data) {
		return false
	}
	for _, b := range data {
		if b < 0x20 && b != '\n' && b != '\r' && b != '\t' {
			return false
		}
	}
	return true
}
