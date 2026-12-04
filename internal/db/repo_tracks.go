// Package db отвечает за безопасное взаимодействие с базами данных SQLite (navidrome.db и poisq.db).
//
// Данный файл repo_tracks.go управляет таблицей tracks в poisq.db: синхронизирует
// каталог файлов из Navidrome, хранит статусы текстов (none, plain, synced, verified),
// параметры обложек и предоставляет агрегированную статистику здоровья медиатеки.
package db

import (
	"context"
	"database/sql"
	"fmt"
	"path/filepath"
	"sort"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/musicmeta"
)

// TrackRecord представляет состояние одного трека медиатеки в poisq.db.
type TrackRecord struct {
	ID            string `json:"id"`
	FilePath      string `json:"filePath"`
	FolderPath    string `json:"folderPath"`
	Artist        string `json:"artist"`
	Album         string `json:"album"`
	AlbumArtist   string `json:"albumArtist"`
	Title         string `json:"title"`
	TrackNumber   int    `json:"trackNumber"`
	Year          int    `json:"year"`
	Duration      int    `json:"duration"`
	LangCode      string `json:"langCode"`
	HasCover      bool   `json:"hasCover"`
	CoverWidth    int    `json:"coverWidth"`
	CoverHeight   int    `json:"coverHeight"`
	IsMojibake    bool   `json:"isMojibake"`
	LyricsStatus  string `json:"lyricsStatus"`
	ActiveSource  string `json:"activeSource"`
	ActiveLyrics  string `json:"activeLyrics"`
	LyricsBody    string `json:"lyricsBody"`
	LrcFileSynced bool   `json:"lrcFileSynced"`
	UpdatedAt     int64  `json:"updatedAt"`
}

// LibraryHealthStats содержит сводную статистику здоровья медиатеки для Дашборда.
type LibraryHealthStats struct {
	TotalTracks    int `json:"totalTracks"`
	TotalFolders   int `json:"totalFolders"`
	MissingCovers  int `json:"missingCovers"`
	LowResCovers   int `json:"lowResCovers"`
	MojibakeTracks int `json:"mojibakeTracks"`
	LyricsNone     int `json:"lyricsNone"`
	LyricsPlain    int `json:"lyricsPlain"`
	LyricsSynced   int `json:"lyricsSynced"`
	LyricsVerified int `json:"lyricsVerified"`
	PendingStaging int `json:"pendingStaging"`
	PendingJobs    int `json:"pendingJobs"`
}

// TrackRepository управляет записями треков в poisq.db.
type TrackRepository struct {
	db *sql.DB
}

type ArtistIdentityRelease struct {
	Title string
	Year  int
}

type ArtistIdentityContext struct {
	Albums []ArtistIdentityRelease
	Tracks []string
	Years  []int
}

// NewTrackRepository создает экземпляр репозитория треков.
func NewTrackRepository(db *sql.DB) *TrackRepository {
	return &TrackRepository{db: db}
}

// ArtistIdentityContext возвращает только ограниченный каталоговый контекст артиста без путей и текстов песен.
// Альбом считается альбомом артиста, только если артист указан в album_artist
// (или album_artist пуст): гостевой трек на чужом альбоме добавляет в контекст
// только сам трек, иначе чужой альбом ломает определение артиста и биографию.
func (r *TrackRepository) ArtistIdentityContext(ctx context.Context, artistName string, albumLimit, trackLimit int) (ArtistIdentityContext, error) {
	artistName = strings.TrimSpace(artistName)
	if artistName == "" || len(artistName) > 2048 {
		return ArtistIdentityContext{}, fmt.Errorf("недопустимое имя исполнителя")
	}
	albumLimit = max(1, min(albumLimit, 30))
	trackLimit = max(1, min(trackLimit, 50))
	rows, err := r.db.QueryContext(ctx, `
		SELECT kind, value, year FROM (
			SELECT 'album' AS kind, album AS value, MIN(year) AS year
			FROM tracks
			WHERE (album_artist = ? OR (album_artist = '' AND artist = ?)) AND album != ''
			GROUP BY album
			ORDER BY MIN(year), album
			LIMIT ?
		)
		UNION ALL
		SELECT kind, value, year FROM (
			SELECT 'track' AS kind, title AS value, MIN(year) AS year
			FROM tracks
			WHERE (artist = ? OR album_artist = ?) AND title != ''
			GROUP BY title
			ORDER BY MIN(year), MIN(track_number), title
			LIMIT ?
		)`, artistName, artistName, albumLimit, artistName, artistName, trackLimit)
	if err != nil {
		return ArtistIdentityContext{}, fmt.Errorf("чтение контекста исполнителя: %w", err)
	}
	defer rows.Close()

	result := ArtistIdentityContext{
		Albums: make([]ArtistIdentityRelease, 0, albumLimit),
		Tracks: make([]string, 0, trackLimit),
	}
	years := make(map[int]struct{})
	for rows.Next() {
		var kind, value string
		var year int
		if err := rows.Scan(&kind, &value, &year); err != nil {
			return ArtistIdentityContext{}, fmt.Errorf("разбор контекста исполнителя: %w", err)
		}
		switch kind {
		case "album":
			result.Albums = append(result.Albums, ArtistIdentityRelease{Title: value, Year: year})
		case "track":
			result.Tracks = append(result.Tracks, value)
		}
		if year > 0 {
			years[year] = struct{}{}
		}
	}
	if err := rows.Err(); err != nil {
		return ArtistIdentityContext{}, fmt.Errorf("чтение строк контекста исполнителя: %w", err)
	}
	result.Years = make([]int, 0, len(years))
	for year := range years {
		result.Years = append(result.Years, year)
	}
	sort.Ints(result.Years)
	if len(result.Albums) == 0 && len(result.Tracks) == 0 {
		return r.collaborativeIdentityContext(ctx, artistName, albumLimit, trackLimit)
	}
	return result, nil
}

func (r *TrackRepository) collaborativeIdentityContext(ctx context.Context, artistName string, albumLimit, trackLimit int) (ArtistIdentityContext, error) {
	escaped := strings.NewReplacer(`\`, `\\`, `%`, `\%`, `_`, `\_`).Replace(artistName)
	pattern := "%" + escaped + "%"
	rows, err := r.db.QueryContext(ctx, `
		SELECT artist, album_artist, album, title, year
		FROM tracks
		WHERE artist LIKE ? ESCAPE '\' OR album_artist LIKE ? ESCAPE '\'
		ORDER BY year, track_number, title
		LIMIT 200`, pattern, pattern)
	if err != nil {
		return ArtistIdentityContext{}, fmt.Errorf("чтение совместного контекста исполнителя: %w", err)
	}
	defer rows.Close()

	result := ArtistIdentityContext{
		Albums: make([]ArtistIdentityRelease, 0, albumLimit),
		Tracks: make([]string, 0, trackLimit),
	}
	seenAlbums := make(map[string]struct{}, albumLimit)
	seenTracks := make(map[string]struct{}, trackLimit)
	years := make(map[int]struct{})
	for rows.Next() {
		var artist, albumArtist, album, title string
		var year int
		if err := rows.Scan(&artist, &albumArtist, &album, &title, &year); err != nil {
			return ArtistIdentityContext{}, fmt.Errorf("разбор совместного контекста исполнителя: %w", err)
		}
		if !containsArtistToken(artist, artistName) && !containsArtistToken(albumArtist, artistName) {
			continue
		}
		// A guest appearance on another artist's album must not make that
		// album part of this artist's identity or biography evidence.
		ownAlbum := containsArtistToken(albumArtist, artistName) || (strings.TrimSpace(albumArtist) == "" && containsArtistToken(artist, artistName))
		if album != "" && ownAlbum && len(result.Albums) < albumLimit {
			if _, ok := seenAlbums[album]; !ok {
				seenAlbums[album] = struct{}{}
				result.Albums = append(result.Albums, ArtistIdentityRelease{Title: album, Year: year})
			}
		}
		if title != "" && len(result.Tracks) < trackLimit {
			if _, ok := seenTracks[title]; !ok {
				seenTracks[title] = struct{}{}
				result.Tracks = append(result.Tracks, title)
			}
		}
		if year > 0 {
			years[year] = struct{}{}
		}
	}
	if err := rows.Err(); err != nil {
		return ArtistIdentityContext{}, fmt.Errorf("чтение строк совместного контекста исполнителя: %w", err)
	}
	result.Years = make([]int, 0, len(years))
	for year := range years {
		result.Years = append(result.Years, year)
	}
	sort.Ints(result.Years)
	return result, nil
}

var artistCreditReplacer = strings.NewReplacer(
	" feat. ", "\x00",
	" ft. ", "\x00",
	" featuring ", "\x00",
	" with ", "\x00",
	"•", "\x00",
	",", "\x00",
	";", "\x00",
	"&", "\x00",
	"/", "\x00",
	"×", "\x00",
)

func containsArtistToken(credit, target string) bool {
	if strings.EqualFold(strings.TrimSpace(credit), target) {
		return true
	}
	normalized := artistCreditReplacer.Replace(credit)
	for _, part := range strings.Split(normalized, "\x00") {
		if strings.EqualFold(strings.TrimSpace(part), target) {
			return true
		}
	}
	return false
}

// UpsertTrack добавляет или обновляет базовые метаданные трека (не затирая уже найденные тексты).
func (r *TrackRepository) UpsertTrack(t TrackRecord) error {
	now := time.Now().Unix()
	if t.FolderPath == "" && t.FilePath != "" {
		t.FolderPath = filepath.Dir(t.FilePath)
	}
	if t.LyricsStatus == "" {
		t.LyricsStatus = "none"
	}

	hasCoverInt := 0
	if t.HasCover {
		hasCoverInt = 1
	}
	mojibakeInt := 0
	if t.IsMojibake {
		mojibakeInt = 1
	}
	lrcSyncedInt := 0
	if t.LrcFileSynced {
		lrcSyncedInt = 1
	}

	// Navidrome мог выдать файлу новый ID (после переноса или правки тегов): данные Studio переходят на него.
	if t.FilePath != "" {
		if err := r.adoptTrackPath(t.FilePath, t.ID); err != nil {
			return err
		}
	}

	_, err := r.db.Exec(`
		INSERT INTO tracks (
			id, file_path, folder_path, artist, album, album_artist, title,
			track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
			is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(id) DO UPDATE SET
			file_path = excluded.file_path,
			folder_path = excluded.folder_path,
			artist = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='credits' AND (source='audio_file' OR locked=1)) THEN tracks.artist ELSE excluded.artist END,
			album = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='album' AND (source='audio_file' OR locked=1)) THEN tracks.album ELSE excluded.album END,
			album_artist = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='credits' AND (source='audio_file' OR locked=1)) THEN tracks.album_artist ELSE excluded.album_artist END,
			title = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='title' AND (source='audio_file' OR locked=1)) THEN tracks.title ELSE excluded.title END,
			track_number = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='track_number' AND (source='audio_file' OR locked=1)) THEN tracks.track_number ELSE excluded.track_number END,
			year = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='release_date' AND (source='audio_file' OR locked=1)) THEN tracks.year ELSE excluded.year END,
			duration = excluded.duration,
			has_cover = CASE WHEN excluded.has_cover = 1 THEN 1 ELSE tracks.has_cover END,
			cover_width = CASE WHEN excluded.cover_width > 0 THEN excluded.cover_width ELSE tracks.cover_width END,
			cover_height = CASE WHEN excluded.cover_height > 0 THEN excluded.cover_height ELSE tracks.cover_height END,
			is_mojibake = excluded.is_mojibake,
			updated_at = excluded.updated_at
	`,
		t.ID, t.FilePath, t.FolderPath, t.Artist, t.Album, t.AlbumArtist, t.Title,
		t.TrackNumber, t.Year, t.Duration, t.LangCode, hasCoverInt, t.CoverWidth, t.CoverHeight,
		mojibakeInt, t.LyricsStatus, t.ActiveSource, t.ActiveLyrics, lrcSyncedInt, now,
	)
	if err != nil {
		return err
	}
	return r.syncNormalizedLegacy(t, true)
}

// UpsertTracksBatch пакетно сохраняет срез записей треков внутри единой транзакции SQLite,
// предотвращая зависание и снижая нагрузку на диск в десятки раз при первичной синхронизации.
func (r *TrackRepository) UpsertTracksBatch(tracks []TrackRecord) error {
	if len(tracks) == 0 {
		return nil
	}

	tx, err := r.db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	// Смена ID трека переписывает ссылки во многих таблицах: внешние ключи сверяются при фиксации транзакции.
	if _, err := tx.Exec(`PRAGMA defer_foreign_keys = ON`); err != nil {
		return err
	}

	stmt, err := tx.Prepare(`
		INSERT INTO tracks (
			id, file_path, folder_path, artist, album, album_artist, title,
			track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
			is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
		ON CONFLICT(id) DO UPDATE SET
			file_path = excluded.file_path,
			folder_path = excluded.folder_path,
			artist = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='credits' AND (source='audio_file' OR locked=1)) THEN tracks.artist ELSE excluded.artist END,
			album = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='album' AND (source='audio_file' OR locked=1)) THEN tracks.album ELSE excluded.album END,
			album_artist = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='credits' AND (source='audio_file' OR locked=1)) THEN tracks.album_artist ELSE excluded.album_artist END,
			title = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='title' AND (source='audio_file' OR locked=1)) THEN tracks.title ELSE excluded.title END,
			track_number = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='track_number' AND (source='audio_file' OR locked=1)) THEN tracks.track_number ELSE excluded.track_number END,
			year = CASE WHEN EXISTS (SELECT 1 FROM metadata_field_state WHERE scope='track' AND scope_id=tracks.id AND field='release_date' AND (source='audio_file' OR locked=1)) THEN tracks.year ELSE excluded.year END,
			duration = excluded.duration,
			has_cover = CASE WHEN excluded.has_cover = 1 THEN 1 ELSE tracks.has_cover END,
			cover_width = CASE WHEN excluded.cover_width > 0 THEN excluded.cover_width ELSE tracks.cover_width END,
			cover_height = CASE WHEN excluded.cover_height > 0 THEN excluded.cover_height ELSE tracks.cover_height END,
			is_mojibake = excluded.is_mojibake,
			updated_at = excluded.updated_at
	`)
	if err != nil {
		return err
	}
	defer stmt.Close()

	now := time.Now().Unix()
	for _, t := range tracks {
		hasCoverInt := 0
		if t.HasCover {
			hasCoverInt = 1
		}
		mojibakeInt := 0
		if t.IsMojibake {
			mojibakeInt = 1
		}
		lrcSyncedInt := 0
		if t.LrcFileSynced {
			lrcSyncedInt = 1
		}
		status := t.LyricsStatus
		if status == "" {
			status = "none"
		}

		if t.FilePath != "" {
			if err := adoptTrackPathTx(tx, t.FilePath, t.ID); err != nil {
				return err
			}
		}
		_, err := stmt.Exec(
			t.ID, t.FilePath, t.FolderPath, t.Artist, t.Album, t.AlbumArtist, t.Title,
			t.TrackNumber, t.Year, t.Duration, t.LangCode, hasCoverInt, t.CoverWidth, t.CoverHeight,
			mojibakeInt, status, t.ActiveSource, t.ActiveLyrics, lrcSyncedInt, now,
		)
		if err != nil {
			return err
		}
	}

	if err := tx.Commit(); err != nil {
		return err
	}
	for _, track := range tracks {
		if err := r.syncNormalizedLegacy(track, true); err != nil {
			return err
		}
	}
	return nil
}

// UpdateLyrics обновляет статус, источник и содержимое текста для трека.
func (r *TrackRepository) UpdateLyrics(trackID, status, source, content, langCode string, lrcWritten bool) error {
	now := time.Now().Unix()
	lrcInt := 0
	if lrcWritten {
		lrcInt = 1
	}
	_, err := r.db.Exec(`
		UPDATE tracks
		SET lyrics_status = ?, active_source = ?, active_lyrics = ?,
		    lang_code = CASE WHEN ? != '' THEN ? ELSE lang_code END,
		    lrc_file_synced = ?, updated_at = ?
		WHERE id = ?
	`, status, source, content, langCode, langCode, lrcInt, now, trackID)
	return err
}

// syncNormalizedLegacy updates only the legacy-compatible projection of an
// already materialized normalized document. Rich fields remain untouched.
func (r *TrackRepository) syncNormalizedLegacy(track TrackRecord, preserveAuthoritative bool) error {
	var exists int
	err := r.db.QueryRow(`SELECT 1 FROM track_metadata WHERE track_id=?`, track.ID).Scan(&exists)
	if err == sql.ErrNoRows {
		return nil
	}
	if err != nil {
		return err
	}
	repo := NewMetadataRepository(r.db)
	doc, err := repo.GetTrackDocument(context.Background(), track.ID)
	if err != nil {
		return err
	}
	current := doc.Clone()
	doc = musicmeta.ApplyLegacy(doc, musicmeta.LegacyTrack{
		TrackID: track.ID, Artist: track.Artist, Album: track.Album, AlbumArtist: track.AlbumArtist,
		Title: track.Title, Year: track.Year, TrackNumber: track.TrackNumber,
	})
	if preserveAuthoritative {
		preserve := func(field musicmeta.Field) bool {
			state, ok := current.FieldStates[field]
			return ok && (state.Locked || state.Source == musicmeta.SourceAudioFile)
		}
		if preserve(musicmeta.FieldTitle) {
			doc.Title = current.Title
		}
		if preserve(musicmeta.FieldAlbum) {
			doc.Album = current.Album
		}
		if preserve(musicmeta.FieldTrackNumber) {
			doc.TrackNumber = current.TrackNumber
		}
		if preserve(musicmeta.FieldReleaseDate) {
			doc.ReleaseDate = current.ReleaseDate
		}
		if preserve(musicmeta.FieldCredits) {
			doc.Credits = current.Credits
		}
	}
	return repo.PutTrackDocument(context.Background(), doc)
}

// ClearLyrics полностью удаляет сохраненный или сгенерированный текст у трека и сбрасывает статус в 'none'.
func (r *TrackRepository) ClearLyrics(trackID string) error {
	now := time.Now().Unix()
	_, err := r.db.Exec(`
		UPDATE tracks
		SET lyrics_status = 'none', active_source = '', active_lyrics = '',
		    lrc_file_synced = 0, updated_at = ?
		WHERE id = ?
	`, now, trackID)
	return err
}

// UpdateMetadata обновляет теги трека в poisq.db после применения Staging-предложения или отката.
func (r *TrackRepository) UpdateMetadata(trackID, artist, album, albumArtist, title string, year int, isMojibake bool) error {
	track, err := r.GetByID(trackID)
	if err != nil {
		return err
	}
	return r.UpdateMetadataFull(trackID, artist, album, albumArtist, title, year, track.TrackNumber, isMojibake)
}

func (r *TrackRepository) UpdateMetadataFull(trackID, artist, album, albumArtist, title string, year, trackNumber int, isMojibake bool) error {
	now := time.Now().Unix()
	mojibakeInt := 0
	if isMojibake {
		mojibakeInt = 1
	}
	_, err := r.db.Exec(`
		UPDATE tracks
		SET artist = ?, album = ?, album_artist = ?, title = ?, year = ?, track_number = ?, is_mojibake = ?, updated_at = ?
		WHERE id = ?
	`, artist, album, albumArtist, title, year, trackNumber, mojibakeInt, now, trackID)
	if err != nil {
		return err
	}
	track, err := r.GetByID(trackID)
	if err != nil {
		return err
	}
	return r.syncNormalizedLegacy(*track, false)
}

// UpdateCoverInfo обновляет сведения об обложке трека или папки.
func (r *TrackRepository) UpdateCoverInfo(folderPath string, hasCover bool, width, height int) error {
	hasInt := 0
	if hasCover {
		hasInt = 1
	}
	_, err := r.db.Exec(`
		UPDATE tracks
		SET has_cover = ?, cover_width = ?, cover_height = ?, updated_at = ?
		WHERE folder_path = ?
	`, hasInt, width, height, time.Now().Unix(), folderPath)
	return err
}

// GetByID возвращает трек по его ID.
func (r *TrackRepository) GetByID(id string) (*TrackRecord, error) {
	row := r.db.QueryRow(`
		SELECT id, file_path, folder_path, artist, album, album_artist, title,
		       track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
		       is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		FROM tracks WHERE id = ?
	`, id)
	return scanTrackRow(row)
}

// ListByFolder возвращает все треки одной папки альбома.
func (r *TrackRepository) ListByFolder(folderPath string) ([]TrackRecord, error) {
	rows, err := r.db.Query(`
		SELECT id, file_path, folder_path, artist, album, album_artist, title,
		       track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
		       is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		FROM tracks WHERE folder_path = ?
	`, folderPath)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var list []TrackRecord
	for rows.Next() {
		t, err := scanTrackRows(rows)
		if err != nil {
			return nil, err
		}
		list = append(list, *t)
	}
	return list, rows.Err()
}

// ListTracks возвращает недавно изменённые треки с фильтром по статусу и вхождению строки.
func (r *TrackRepository) ListTracks(statusFilter string, searchQuery string, limit int) ([]TrackRecord, error) {
	return r.ListTracksPage(TrackFilter{Status: statusFilter, contains: strings.TrimSpace(searchQuery), Sort: "updated", Desc: true}, limit, 0)
}

// TrackFilter — условия списка медиатеки. nil в Artist/Album/AlbumArtist — без ограничения, пустая строка — «не указан».
type TrackFilter struct {
	Status      string
	Artist      *string
	Album       *string
	AlbumArtist *string // исполнитель альбома, а если он не задан, исполнитель трека
	Sort        string  // ключ trackSorts; пусто — по исполнителю и альбому
	Desc        bool

	contains string // вхождение в исполнителя, название, альбом или путь
}

// albumOwner объединяет треки одного альбома, даже когда исполнители треков разные (сборники, дуэты).
const albumOwner = "COALESCE(NULLIF(album_artist, ''), artist)"

// trackSorts — разрешённые сортировки: первый столбец меняет направление, остальные держат альбом по порядку.
var trackSorts = map[string][2]string{
	"artist":   {"artist COLLATE NOCASE", "album COLLATE NOCASE, track_number, title COLLATE NOCASE"},
	"title":    {"title COLLATE NOCASE", "artist COLLATE NOCASE, album COLLATE NOCASE"},
	"album":    {"album COLLATE NOCASE", albumOwner + " COLLATE NOCASE, track_number, title COLLATE NOCASE"},
	"duration": {"duration", "artist COLLATE NOCASE, title COLLATE NOCASE"},
	"lyrics":   {"CASE lyrics_status WHEN 'verified' THEN 3 WHEN 'synced' THEN 2 WHEN 'instrumental' THEN 2 WHEN 'plain' THEN 1 ELSE 0 END", "artist COLLATE NOCASE, album COLLATE NOCASE, track_number"},
	"updated":  {"updated_at", "artist COLLATE NOCASE, album COLLATE NOCASE, track_number"},
}

// ValidTrackSort сообщает, поддерживается ли сортировка.
func ValidTrackSort(name string) bool {
	_, ok := trackSorts[name]
	return name == "" || ok
}

func (f TrackFilter) where() (string, []any) {
	where, args := statusCondition(f.Status)
	for _, c := range []struct {
		column string
		value  *string
	}{{"artist", f.Artist}, {"album", f.Album}, {albumOwner, f.AlbumArtist}} {
		if c.value != nil {
			where += " AND " + c.column + " = ?"
			args = append(args, *c.value)
		}
	}
	if f.contains != "" {
		like := "%" + f.contains + "%"
		where += " AND (artist LIKE ? OR title LIKE ? OR album LIKE ? OR file_path LIKE ?)"
		args = append(args, like, like, like, like)
	}
	return where, args
}

func (f TrackFilter) orderBy() string {
	s, ok := trackSorts[f.Sort]
	if !ok {
		s = trackSorts["artist"]
	}
	if f.Desc {
		s[0] += " DESC"
	}
	return s[0] + ", " + s[1] + ", id"
}

// statusCondition — условие фильтра медиатеки. Проверенный текст тоже с таймингами.
func statusCondition(status string) (string, []any) {
	switch status {
	case "", "all":
		return "", nil
	case "mojibake":
		return " AND is_mojibake = 1", nil
	case "no_cover":
		return " AND (has_cover = 0 OR (cover_width > 0 AND cover_width < 500))", nil
	case "synced":
		return " AND lyrics_status IN ('synced', 'verified')", nil
	case "uncertain":
		// Строки, времени которых не стоит верить: их помечает выравнивание, а проверка в редакторе снимает.
		return ` AND lyrics_status IN ('synced', 'verified') AND id IN (SELECT c.track_id FROM lrc_confidence c
			WHERE json_valid(c.lines_json) AND EXISTS (SELECT 1 FROM json_each(c.lines_json) e WHERE json_extract(e.value, '$.level') = 'low'))`, nil
	case "ready":
		return ` AND lyrics_status IN ('synced', 'verified', 'instrumental')`, nil
	case "none":
		return " AND lyrics_status IN ('none', '')", nil
	default:
		return " AND lyrics_status = ?", []any{status}
	}
}

// CountTracks — число треков под фильтром медиатеки.
func (r *TrackRepository) CountTracks(f TrackFilter) (int, error) {
	where, args := f.where()
	var n int
	err := r.db.QueryRow("SELECT COUNT(*) FROM tracks WHERE 1=1"+where, args...).Scan(&n)
	return n, err
}

// TrackGroup — исполнитель или альбом с числом треков.
type TrackGroup struct {
	Artist     string `json:"artist"`
	Album      string `json:"album,omitempty"`
	FolderPath string `json:"folderPath,omitempty"`
	Count      int    `json:"count"`
	Described  bool   `json:"described,omitempty"` // у исполнителя есть биография
}

// ListGroups собирает исполнителей или альбомы по всей медиатеке, не больше limit.
func (r *TrackRepository) ListGroups(byAlbum bool, f TrackFilter, limit int) ([]TrackGroup, error) {
	where, args := f.where()
	query := "SELECT artist, '', '', COUNT(*) FROM tracks WHERE 1=1" + where + " GROUP BY artist ORDER BY artist LIMIT ?"
	if byAlbum {
		query = "SELECT " + albumOwner + " AS owner, album, MIN(folder_path), COUNT(*) FROM tracks WHERE 1=1" + where + " GROUP BY owner, album ORDER BY album, owner LIMIT ?"
	}
	rows, err := r.db.Query(query, append(args, limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []TrackGroup{}
	for rows.Next() {
		var g TrackGroup
		if err := rows.Scan(&g.Artist, &g.Album, &g.FolderPath, &g.Count); err != nil {
			return nil, err
		}
		out = append(out, g)
	}
	return out, rows.Err()
}

// ListTracksPage — страница списка с места offset.
func (r *TrackRepository) ListTracksPage(f TrackFilter, limit, offset int) ([]TrackRecord, error) {
	if limit <= 0 {
		limit = 100
	} else if limit > 2000 {
		limit = 2000
	}
	where, args := f.where()
	rows, err := r.db.Query(`
		SELECT id, file_path, folder_path, artist, album, album_artist, title,
		       track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
		       is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		FROM tracks WHERE 1=1`+where+` ORDER BY `+f.orderBy()+` LIMIT ? OFFSET ?`, append(args, limit, max(offset, 0))...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	list := []TrackRecord{}
	for rows.Next() {
		t, err := scanTrackRows(rows)
		if err != nil {
			return nil, err
		}
		list = append(list, *t)
	}
	return list, rows.Err()
}

// BulkTarget — сведения о треке, нужные массовому действию.
type BulkTarget struct {
	ID           string
	FolderPath   string
	LyricsStatus string
	JobStatus    string // статус задачи трека в очереди, пусто — задачи нет
}

const bulkTargetQuery = `SELECT t.id, t.folder_path, t.lyrics_status, COALESCE(j.status, '')
	FROM tracks t LEFT JOIN lyrics_jobs j ON j.track_id = t.id WHERE t.id IN (`

// BulkTargets возвращает все треки под фильтром, не больше limit.
func (r *TrackRepository) BulkTargets(f TrackFilter, limit int) ([]BulkTarget, error) {
	where, args := f.where()
	return r.scanBulkTargets(bulkTargetQuery+"SELECT id FROM tracks WHERE 1=1"+where+" ORDER BY id LIMIT ?) ORDER BY t.artist, t.album, t.track_number, t.id", append(args, limit)...)
}

// BulkTargetsByIDs возвращает выбранные треки; неизвестные ID пропускаются.
func (r *TrackRepository) BulkTargetsByIDs(ids []string) ([]BulkTarget, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	args := make([]any, len(ids))
	for i, id := range ids {
		args[i] = id
	}
	return r.scanBulkTargets(bulkTargetQuery+"?"+strings.Repeat(",?", len(ids)-1)+") ORDER BY t.artist, t.album, t.track_number, t.id", args...)
}

func (r *TrackRepository) scanBulkTargets(query string, args ...any) ([]BulkTarget, error) {
	rows, err := r.db.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []BulkTarget
	for rows.Next() {
		var t BulkTarget
		if err := rows.Scan(&t.ID, &t.FolderPath, &t.LyricsStatus, &t.JobStatus); err != nil {
			return nil, err
		}
		out = append(out, t)
	}
	return out, rows.Err()
}

// ListTracksAfterID returns a stable keyset page for complete background audits.
func (r *TrackRepository) ListTracksAfterID(afterID string, limit int) ([]TrackRecord, error) {
	if limit < 1 {
		limit = 500
	}
	if limit > 2000 {
		limit = 2000
	}
	rows, err := r.db.Query(`
		SELECT id, file_path, folder_path, artist, album, album_artist, title,
		       track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
		       is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		FROM tracks WHERE id > ? ORDER BY id ASC LIMIT ?`, afterID, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	list := make([]TrackRecord, 0, limit)
	for rows.Next() {
		track, err := scanTrackRows(rows)
		if err != nil {
			return nil, err
		}
		list = append(list, *track)
	}
	return list, rows.Err()
}

// GetHealthStats вычисляет полную статистику здоровья медиатеки для Дашборда.
func (r *TrackRepository) GetHealthStats() (LibraryHealthStats, error) {
	var s LibraryHealthStats
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks`).Scan(&s.TotalTracks)
	_ = r.db.QueryRow(`SELECT COUNT(DISTINCT folder_path) FROM tracks WHERE folder_path != ''`).Scan(&s.TotalFolders)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE has_cover = 0`).Scan(&s.MissingCovers)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE has_cover = 1 AND cover_width > 0 AND (cover_width < 500 OR cover_height < 500)`).Scan(&s.LowResCovers)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE is_mojibake = 1`).Scan(&s.MojibakeTracks)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE lyrics_status = 'none'`).Scan(&s.LyricsNone)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE lyrics_status = 'plain'`).Scan(&s.LyricsPlain)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE lyrics_status = 'synced'`).Scan(&s.LyricsSynced)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM tracks WHERE lyrics_status = 'verified'`).Scan(&s.LyricsVerified)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM staging_changes WHERE status = 'pending'`).Scan(&s.PendingStaging)
	_ = r.db.QueryRow(`SELECT COUNT(*) FROM lyrics_jobs WHERE status IN ('pending', 'running', 'waiting_quota')`).Scan(&s.PendingJobs)
	return s, nil
}

func scanTrackRow(row *sql.Row) (*TrackRecord, error) {
	var t TrackRecord
	var hasCover, isMojibake, lrcSynced int
	err := row.Scan(
		&t.ID, &t.FilePath, &t.FolderPath, &t.Artist, &t.Album, &t.AlbumArtist, &t.Title,
		&t.TrackNumber, &t.Year, &t.Duration, &t.LangCode, &hasCover, &t.CoverWidth, &t.CoverHeight,
		&isMojibake, &t.LyricsStatus, &t.ActiveSource, &t.ActiveLyrics, &lrcSynced, &t.UpdatedAt,
	)
	if err != nil {
		return nil, err
	}
	t.HasCover = hasCover == 1
	t.IsMojibake = isMojibake == 1
	t.LrcFileSynced = lrcSynced == 1
	t.LyricsBody = t.ActiveLyrics
	return &t, nil
}

func scanTrackRows(rows *sql.Rows) (*TrackRecord, error) {
	var t TrackRecord
	var hasCover, isMojibake, lrcSynced int
	err := rows.Scan(
		&t.ID, &t.FilePath, &t.FolderPath, &t.Artist, &t.Album, &t.AlbumArtist, &t.Title,
		&t.TrackNumber, &t.Year, &t.Duration, &t.LangCode, &hasCover, &t.CoverWidth, &t.CoverHeight,
		&isMojibake, &t.LyricsStatus, &t.ActiveSource, &t.ActiveLyrics, &lrcSynced, &t.UpdatedAt,
	)
	if err != nil {
		return nil, err
	}
	t.HasCover = hasCover == 1
	t.IsMojibake = isMojibake == 1
	t.LrcFileSynced = lrcSynced == 1
	t.LyricsBody = t.ActiveLyrics
	return &t, nil
}

// SearchRow — облегчённая запись трека (без текстов песен) для построения поискового индекса.
type SearchRow struct {
	ID       string
	Artist   string
	Album    string
	Title    string
	FilePath string
}

// ListSearchRows возвращает все треки (с фильтром по статусу) только с полями, нужными для умного поиска.
func (r *TrackRepository) ListSearchRows(f TrackFilter) ([]SearchRow, error) {
	query := `SELECT id, artist, album || ' ' || album_artist, title, file_path FROM tracks WHERE 1=1`
	where, args := f.where()
	query += where

	rows, err := r.db.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var out []SearchRow
	for rows.Next() {
		var sr SearchRow
		if err := rows.Scan(&sr.ID, &sr.Artist, &sr.Album, &sr.Title, &sr.FilePath); err != nil {
			return nil, err
		}
		out = append(out, sr)
	}
	return out, rows.Err()
}

// ListByIDs возвращает полные записи треков в порядке переданных идентификаторов.
func (r *TrackRepository) ListByIDs(ids []string) ([]TrackRecord, error) {
	if len(ids) == 0 {
		return nil, nil
	}
	placeholders := strings.TrimSuffix(strings.Repeat("?,", len(ids)), ",")
	args := make([]any, len(ids))
	for i, id := range ids {
		args[i] = id
	}
	rows, err := r.db.Query(`
		SELECT id, file_path, folder_path, artist, album, album_artist, title,
		       track_number, year, duration, lang_code, has_cover, cover_width, cover_height,
		       is_mojibake, lyrics_status, active_source, active_lyrics, lrc_file_synced, updated_at
		FROM tracks WHERE id IN (`+placeholders+`)`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	byID := make(map[string]TrackRecord, len(ids))
	for rows.Next() {
		t, err := scanTrackRows(rows)
		if err != nil {
			return nil, err
		}
		byID[t.ID] = *t
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	out := make([]TrackRecord, 0, len(ids))
	for _, id := range ids {
		if t, ok := byID[id]; ok {
			out = append(out, t)
		}
	}
	return out, nil
}
