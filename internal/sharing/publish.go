package sharing

import (
	"context"
	"database/sql"
	"errors"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/metadata"
	"github.com/F5GO/poisq/internal/securetransport"
	"github.com/F5GO/poisq/internal/security"
)

// Раскладка проверенных файлов по медиатеке. Место записывается в базу до переноса, перенос — жёсткая ссылка, которая
// не заменяет существующий файл, поэтому после сбоя раскладка просто повторяется.

const maxNameCopies = 99

func layoutTrack(i Item) db.LayoutTrack {
	return db.LayoutTrack{Title: i.Title, Artist: i.Artist, Album: i.Album, AlbumArtist: i.AlbumArtist, TrackNumber: i.Track, DiscNumber: i.Disc, Year: i.Year}
}

func (r *Receiver) publish(ctx context.Context, i importRow) error {
	items, err := r.items(ctx, i.id)
	if err != nil {
		return err
	}
	root, err := r.openLibrary(i.dir)
	if err != nil {
		return err
	}
	defer root.Close()
	tracks := make([]db.LayoutTrack, len(items))
	for n, it := range items {
		tracks[n] = layoutTrack(it.meta)
	}
	placer := r.Layout.PlaceReceived(ctx, root.Name(), tracks)
	for n := range items {
		it := &items[n]
		if it.state != itemReady {
			continue
		}
		if err := ctx.Err(); err != nil {
			return err
		}
		if err := r.placeItem(ctx, i.id, root, placer, it); err != nil {
			return err
		}
	}
	for _, it := range items {
		if it.state == itemPublished {
			r.placeSidecars(i.id, root, it)
		}
	}
	tx, err := r.DB.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	now := r.now().Unix()
	if err := decided(tx.ExecContext(ctx, `UPDATE share_imports SET state = 'indexing', attempts = 0, note = '', next_at = 0, progress_at = ?
		WHERE id = ? AND state = 'publishing'`, now, i.id[:])); err != nil {
		return err
	}
	if _, err := tx.ExecContext(ctx, `INSERT INTO share_peers (installation, root_key, imports, last_at) VALUES (?, ?, 1, ?)
		ON CONFLICT(installation) DO UPDATE SET root_key = excluded.root_key, imports = imports + 1, last_at = excluded.last_at`,
		i.installation, i.root, now); err != nil {
		return err
	}
	if err := tx.Commit(); err != nil {
		return err
	}
	r.discard(ctx, i.id)
	return nil
}

// placeItem даёт файлу место. Одинаковый файл не дублируется, другой с тем же именем не трогается: новый получает « (2)».
func (r *Receiver) placeItem(ctx context.Context, id [16]byte, root *os.Root, placer *metadata.ReceivedPlacer, it *importItem) error {
	part := partName(id, it.position, "part")
	sum, size, err := fileDigest(root, part)
	if errors.Is(err, fs.ErrNotExist) {
		// Файл уже переименован, а сбой случился до записи в базу.
		if it.target != "" {
			if _, err := root.Lstat(it.target); err == nil {
				it.state = itemPublished
				return r.saveItem(ctx, id, *it)
			}
		}
		it.state = itemSkipped
		return r.saveItem(ctx, id, *it)
	}
	if err != nil {
		return err
	}
	track := layoutTrack(it.meta)
	dir, err := filepath.Rel(root.Name(), placer.Dir(track))
	if err != nil || !filepath.IsLocal(dir) {
		return errNotAllowed
	}
	if err := makeDirs(root, dir); err != nil {
		return err
	}
	for copy := 1; copy <= maxNameCopies; copy++ {
		it.target = filepath.Join(dir, placer.Name(track, copy)+it.meta.Ext)
		if info, err := root.Lstat(it.target); err == nil {
			if !info.Mode().IsRegular() || info.Size() != size {
				continue
			}
			if have, _, err := fileDigest(root, it.target); err != nil || have != sum {
				continue
			}
			it.state = itemPublished
			return r.saveItem(ctx, id, *it)
		} else if !errors.Is(err, fs.ErrNotExist) {
			return err
		}
		if err := r.saveItem(ctx, id, *it); err != nil {
			return err
		}
		err := place(root, part, it.target)
		if errors.Is(err, fs.ErrExist) {
			copy-- // имя заняли только что: сверяем этот же файл
			continue
		}
		if err != nil {
			return err
		}
		it.state = itemPublished
		return r.saveItem(ctx, id, *it)
	}
	it.state = itemSkipped
	return r.saveItem(ctx, id, *it)
}

// place переносит файл карантина на место, не заменяя существующий.
func place(root *os.Root, part, target string) error {
	security.AdoptOwnership(filepath.Join(root.Name(), part), filepath.Join(root.Name(), target))
	err := root.Link(part, target)
	if err == nil || errors.Is(err, fs.ErrExist) {
		return err
	}
	// Файловая система без жёстких ссылок: переименование после проверки, что имя свободно.
	if _, statErr := root.Lstat(target); statErr == nil {
		return fs.ErrExist
	}
	return root.Rename(part, target)
}

// makeDirs создаёт недостающие папки с правами родительских. Выйти за пределы библиотеки не даёт os.Root.
func makeDirs(root *os.Root, dir string) error {
	parts := strings.Split(filepath.Clean(dir), string(filepath.Separator))
	for n := range parts {
		current := filepath.Join(parts[:n+1]...)
		err := root.Mkdir(current, 0o777)
		if err == nil {
			security.AdoptDir(filepath.Join(root.Name(), current))
			continue
		}
		if !errors.Is(err, fs.ErrExist) {
			return err
		}
		if info, err := root.Stat(current); err != nil || !info.IsDir() {
			return errors.New("sharing: a file is in place of a folder")
		}
	}
	return nil
}

// placeSidecars добавляет текст и обложку, если своих рядом нет. Их неудача приёму не мешает.
func (r *Receiver) placeSidecars(id [16]byte, root *os.Root, it importItem) {
	warn := func(err error) {
		if err != nil && !errors.Is(err, fs.ErrNotExist) && !errors.Is(err, fs.ErrExist) {
			logger.Warn("[SHARE] Приём %x: файл рядом с треком не добавлен: %v", id[:4], err)
		}
	}
	lyrics := partName(id, it.position, "lrc")
	if _, err := root.Lstat(lyrics); err == nil {
		warn(place(root, lyrics, strings.TrimSuffix(it.target, filepath.Ext(it.target))+".lrc"))
	}
	cover, dir := partName(id, it.position, "cover"), filepath.Dir(it.target)
	if _, err := root.Lstat(cover); err != nil {
		return
	}
	if _, err := findCover(root, dir); !errors.Is(err, fs.ErrNotExist) {
		warn(err)
		return
	}
	data, err := root.ReadFile(cover)
	if err != nil {
		warn(err)
		return
	}
	if ext := coverExt(data); ext != "" {
		warn(place(root, cover, filepath.Join(dir, "cover"+ext)))
	}
}

// index ждёт, пока Navidrome найдёт новые файлы, и создаёт плейлист того, кто просил.
func (r *Receiver) index(ctx context.Context, i importRow) error {
	items, err := r.items(ctx, i.id)
	if err != nil {
		return err
	}
	nav, err := r.OpenNavidrome()
	if err != nil {
		return err
	}
	defer nav.Close()
	waiting := false
	var libraryPath string
	if err := nav.QueryRowContext(ctx, "SELECT path FROM library WHERE id = ?", i.library).Scan(&libraryPath); err != nil && !errors.Is(err, sql.ErrNoRows) {
		return err
	}
	for n := range items {
		it := &items[n]
		if it.state != itemPublished || it.song != "" {
			continue
		}
		err := nav.QueryRowContext(ctx, "SELECT id FROM media_file WHERE library_id = ? AND path IN (?, ?) AND missing = 0",
			i.library, filepath.ToSlash(it.target), filepath.Join(libraryPath, it.target)).Scan(&it.song)
		if errors.Is(err, sql.ErrNoRows) {
			waiting = true
			continue
		}
		if err == nil {
			err = r.saveItem(ctx, i.id, *it)
		}
		if err != nil {
			return err
		}
	}
	now := r.now()
	if waiting && now.Sub(time.Unix(i.progress, 0)) < indexPatience {
		if now.Sub(time.Unix(i.scanAt, 0)) >= rescanEvery {
			if err := r.Library.StartScan(ctx, i.approverDevice); err != nil { // тогда ждём планового сканирования
				logger.Warn("[SHARE] Navidrome не начал сканирование: %v", err)
			}
			if _, err := r.DB.ExecContext(ctx, "UPDATE share_imports SET scan_at = ? WHERE id = ?", now.Unix(), i.id[:]); err != nil {
				return err
			}
		}
		return r.later(ctx, i.id, min(3*time.Second<<min(i.attempts/3, 5), time.Minute))
	}
	note := ""
	if waiting {
		note = "scan"
	}
	if i.kind == KindPlaylist && i.playlist == "" {
		err := r.playlist(ctx, nav, i, items)
		if err != nil && !errors.Is(err, securetransport.ErrDeviceUnknown) && i.attempts < 10 {
			return err
		}
		if err != nil {
			logger.Warn("[SHARE] Плейлист приёма %x не создан: %v", i.id[:4], err)
			note = "playlist"
		}
	}
	return r.finish(ctx, i.id, importDone, note, importIndexing)
}

func (r *Receiver) playlist(ctx context.Context, nav *sql.DB, i importRow, items []importItem) error {
	a, err := findAccount(ctx, nav, i.requester)
	if errors.Is(err, errNotAllowed) || err == nil && a.id != i.requesterID {
		return securetransport.ErrDeviceUnknown
	}
	if err != nil {
		return err
	}
	var songs []string
	for _, it := range items {
		if it.meta.Same > 0 && it.meta.Same <= len(items) {
			it = items[it.meta.Same-1]
		}
		if it.song == "" {
			continue
		}
		if _, err := findSong(ctx, nav, a, it.song); errors.Is(err, errNotAllowed) {
			continue // библиотека этому пользователю не видна
		} else if err != nil {
			return err
		}
		songs = append(songs, it.song)
	}
	if len(songs) == 0 {
		return nil
	}
	name := i.title
	if name == "" {
		name = "poisq"
	}
	id := ""
	if i.playlistTried { // ответ мог потеряться, а плейлист — появиться
		err := nav.QueryRowContext(ctx, "SELECT id FROM playlist WHERE owner_id = ? AND name = ? LIMIT 1", a.id, name).Scan(&id)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
	}
	if id == "" {
		if _, err := r.DB.ExecContext(ctx, "UPDATE share_imports SET playlist_tried = 1 WHERE id = ?", i.id[:]); err != nil {
			return err
		}
		if id, err = r.Library.CreatePlaylist(ctx, i.requesterDevice, name, songs); id == "" {
			if err == nil {
				err = errors.New("sharing: library returned no playlist")
			}
			return err
		} else if err != nil {
			logger.Warn("[SHARE] Плейлист создан, но не закрыт: %v", err)
		}
	}
	_, err = r.DB.ExecContext(ctx, "UPDATE share_imports SET playlist_id = ? WHERE id = ?", id, i.id[:])
	return err
}
