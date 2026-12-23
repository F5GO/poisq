package sharing

import (
	"context"
	"database/sql"
	"errors"
	"path/filepath"
	"strings"
)

// Права и пути берутся из базы Navidrome на каждое обращение, без кеша. Любая ошибка запроса, в том числе
// незнакомая схема, — отказ.

var errNotAllowed = errors.New("sharing: not allowed by the library")

type account struct {
	id    string
	admin bool
}

// findAccount требует ровно одного пользователя с таким именем.
func findAccount(ctx context.Context, nav *sql.DB, name string) (account, error) {
	rows, err := nav.QueryContext(ctx, "SELECT id, is_admin FROM user WHERE user_name = ? COLLATE NOCASE LIMIT 2", name)
	if err != nil {
		return account{}, err
	}
	defer rows.Close()
	var a account
	n := 0
	for ; rows.Next(); n++ {
		if err := rows.Scan(&a.id, &a.admin); err != nil {
			return account{}, err
		}
	}
	if err := rows.Err(); err != nil {
		return account{}, err
	}
	if n != 1 || a.id == "" {
		return account{}, errNotAllowed
	}
	return a, nil
}

// allowedSongs — условие «трек на месте, и его библиотека доступна пользователю». Параметры: админ, id пользователя.
const allowedSongs = ` f.missing = 0 AND (? OR EXISTS (
	SELECT 1 FROM user_library a WHERE a.user_id = ? AND a.library_id = f.library_id))`

const songColumns = `SELECT f.id, l.path, f.path, f.title, f.artist, f.album, f.album_artist,
	f.track_number, f.disc_number, f.year, CAST(f.duration AS INTEGER)
	FROM media_file f JOIN library l ON l.id = f.library_id`

type song struct {
	id, libraryPath, filePath string
	item                      Item
}

func scanSong(row interface{ Scan(...any) error }) (song, error) {
	var s song
	i := &s.item
	err := row.Scan(&s.id, &s.libraryPath, &s.filePath, &i.Title, &i.Artist, &i.Album, &i.AlbumArtist,
		&i.Track, &i.Disc, &i.Year, &i.Duration)
	return s, err
}

func findSong(ctx context.Context, nav *sql.DB, a account, id string) (song, error) {
	s, err := scanSong(nav.QueryRowContext(ctx, songColumns+" WHERE f.id = ? AND"+allowedSongs, id, a.admin, a.id))
	if errors.Is(err, sql.ErrNoRows) {
		return song{}, errNotAllowed
	}
	return s, err
}

// collect возвращает название и доступные пользователю треки выбранного; skipped — сколько пропущено.
func collect(ctx context.Context, nav *sql.DB, a account, kind, id string) (title string, songs []song, skipped int, err error) {
	var query string
	var total int
	switch kind {
	case KindTrack:
		s, err := findSong(ctx, nav, a, id)
		if err != nil {
			return "", nil, 0, err
		}
		return s.item.Title, []song{s}, 0, nil
	case KindAlbum:
		if err := nav.QueryRowContext(ctx, "SELECT COUNT(*) FROM media_file WHERE album_id = ?", id).Scan(&total); err != nil {
			return "", nil, 0, err
		}
		query = songColumns + " WHERE f.album_id = ? AND" + allowedSongs + " ORDER BY f.disc_number, f.track_number, f.path, f.id LIMIT ?"
	case KindPlaylist:
		err := nav.QueryRowContext(ctx, "SELECT name FROM playlist WHERE id = ? AND (public OR owner_id = ? OR ?)", id, a.id, a.admin).Scan(&title)
		if errors.Is(err, sql.ErrNoRows) {
			return "", nil, 0, errNotAllowed
		}
		if err != nil {
			return "", nil, 0, err
		}
		if err := nav.QueryRowContext(ctx, "SELECT COUNT(*) FROM playlist_tracks WHERE playlist_id = ?", id).Scan(&total); err != nil {
			return "", nil, 0, err
		}
		query = songColumns + " JOIN playlist_tracks p ON p.media_file_id = f.id WHERE p.playlist_id = ? AND" + allowedSongs + " ORDER BY p.id LIMIT ?"
	default:
		return "", nil, 0, errNotAllowed
	}
	rows, err := nav.QueryContext(ctx, query, id, a.admin, a.id, MaxItems+1)
	if err != nil {
		return "", nil, 0, err
	}
	defer rows.Close()
	for rows.Next() {
		s, err := scanSong(rows)
		if err != nil {
			return "", nil, 0, err
		}
		songs = append(songs, s)
	}
	if err := rows.Err(); err != nil {
		return "", nil, 0, err
	}
	if len(songs) == 0 {
		return "", nil, 0, errNotAllowed // недоступное неотличимо от несуществующего
	}
	if len(songs) > MaxItems {
		return "", nil, 0, ErrTooLarge
	}
	if kind == KindAlbum {
		title = songs[0].item.Album
	}
	return title, songs, total - len(songs), nil
}

// relativePath переводит путь из базы Navidrome в путь внутри медиатеки poisq. Файлы вне неё не отдаются.
func (s *Service) relativePath(libraryPath, filePath string) (string, error) {
	if !filepath.IsAbs(filePath) { // Navidrome до 0.55 хранил полный путь
		filePath = filepath.Join(libraryPath, filePath)
	}
	if rel, ok := insideMusic(s.musicPaths, filePath); ok && rel != "." {
		return rel, nil
	}
	return "", errNotAllowed
}

// musicRoots — корень медиатеки и он же без символических ссылок.
func musicRoots(path string) []string {
	root := filepath.Clean(path)
	if resolved, err := filepath.EvalSymlinks(root); err == nil && resolved != root {
		return []string{root, resolved}
	}
	return []string{root}
}

// insideMusic возвращает путь относительно корня медиатеки; для самого корня — ".".
func insideMusic(roots []string, path string) (string, bool) {
	path = filepath.Clean(path)
	for _, root := range roots {
		if path == root {
			return ".", true
		}
		if rel, ok := strings.CutPrefix(path, strings.TrimSuffix(root, "/")+"/"); ok && filepath.IsLocal(rel) {
			return rel, true
		}
	}
	return "", false
}
