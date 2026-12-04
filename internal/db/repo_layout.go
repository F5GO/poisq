package db

// Данный файл repo_layout.go отдаёт раскладке медиатеки лёгкие строки треков (без текстов песен)
// и сведения об ожидающих исправлениях, по которым раскладка решает, предлагать ли перенос.

import (
	"context"
	"strings"
)

// LayoutTrack — теги трека, от которых зависит его место в «Исполнитель/Альбом/файл».
type LayoutTrack struct {
	ID          string
	FilePath    string
	Artist      string
	Album       string
	AlbumArtist string
	Title       string
	TrackNumber int
	DiscNumber  int
	DiscTotal   int
	Year        int
}

// ListLayoutTracks читает треки без тяжёлых колонок: все или только из указанных папок.
func (r *TrackRepository) ListLayoutTracks(ctx context.Context, folders []string) ([]LayoutTrack, error) {
	query := `
		SELECT t.id, t.file_path, t.artist, t.album, t.album_artist, t.title, t.track_number, t.year,
		       COALESCE(m.disc_number, 0), COALESCE(m.disc_total, 0)
		FROM tracks t LEFT JOIN track_metadata m ON m.track_id = t.id`
	var args []any
	if folders != nil {
		if len(folders) == 0 || len(folders) > 500 {
			return nil, nil
		}
		query += ` WHERE t.folder_path IN (?` + strings.Repeat(",?", len(folders)-1) + `)`
		for _, folder := range folders {
			args = append(args, folder)
		}
	}
	rows, err := r.db.QueryContext(ctx, query+` ORDER BY t.file_path`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []LayoutTrack
	for rows.Next() {
		var t LayoutTrack
		if err := rows.Scan(&t.ID, &t.FilePath, &t.Artist, &t.Album, &t.AlbumArtist, &t.Title, &t.TrackNumber, &t.Year, &t.DiscNumber, &t.DiscTotal); err != nil {
			return nil, err
		}
		out = append(out, t)
	}
	return out, rows.Err()
}

// CountUnderPath считает треки внутри папки (без LIKE: имена папок могут содержать % и _).
func (r *TrackRepository) CountUnderPath(ctx context.Context, dir string) (int, error) {
	prefix := strings.TrimSuffix(dir, "/") + "/"
	var n int
	err := r.db.QueryRowContext(ctx, `SELECT COUNT(*) FROM tracks WHERE substr(file_path, 1, ?) = ?`, len(prefix), prefix).Scan(&n)
	return n, err
}

// PendingTrackTargets — треки, у которых ждёт решения исправление одного из указанных типов.
func (r *StagingRepository) PendingTrackTargets(ctx context.Context, changeTypes []string) (map[string]bool, error) {
	out := map[string]bool{}
	if len(changeTypes) == 0 {
		return out, nil
	}
	args := make([]any, len(changeTypes))
	for i, t := range changeTypes {
		args[i] = t
	}
	rows, err := r.db.QueryContext(ctx, `SELECT DISTINCT target_id FROM staging_changes
		WHERE status = 'pending' AND scope = 'track' AND change_type IN (?`+strings.Repeat(",?", len(changeTypes)-1)+`)`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id string
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		out[id] = true
	}
	return out, rows.Err()
}

// PendingByType — ожидающие исправления одного типа: target_id → id.
func (r *StagingRepository) PendingByType(ctx context.Context, changeType string) (map[string]int64, error) {
	rows, err := r.db.QueryContext(ctx, `SELECT target_id, id FROM staging_changes WHERE status = 'pending' AND change_type = ?`, changeType)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[string]int64{}
	for rows.Next() {
		var target string
		var id int64
		if err := rows.Scan(&target, &id); err != nil {
			return nil, err
		}
		out[target] = id
	}
	return out, rows.Err()
}

// FolderReleaseIDs — самые частые MBID релиза и группы релизов у треков папки (из тегов или подтверждённых исправлений).
func (r *TrackRepository) FolderReleaseIDs(ctx context.Context, folder string) (release, group string, err error) {
	rows, err := r.db.QueryContext(ctx, `
		SELECT e.id_type, e.value FROM metadata_external_ids e JOIN tracks t ON e.scope = 'track' AND e.scope_id = t.id
		WHERE t.folder_path = ? AND e.position = 0 AND e.id_type IN ('musicbrainz_release', 'musicbrainz_release_group') AND e.value != ''
		GROUP BY e.id_type, e.value ORDER BY COUNT(*) DESC, e.value`, folder)
	if err != nil {
		return "", "", err
	}
	defer rows.Close()
	for rows.Next() {
		var idType, value string
		if err := rows.Scan(&idType, &value); err != nil {
			return "", "", err
		}
		if idType == "musicbrainz_release" && release == "" {
			release = value
		} else if idType == "musicbrainz_release_group" && group == "" {
			group = value
		}
	}
	return release, group, rows.Err()
}

// PendingProposalsInFolder — тела ожидающих исправлений одного типа для папки.
func (r *StagingRepository) PendingProposalsInFolder(ctx context.Context, changeType, folder string) ([]string, error) {
	rows, err := r.db.QueryContext(ctx, `SELECT proposed_json FROM staging_changes WHERE status = 'pending' AND change_type = ? AND folder_path = ? LIMIT 50`, changeType, folder)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []string
	for rows.Next() {
		var raw string
		if err := rows.Scan(&raw); err != nil {
			return nil, err
		}
		out = append(out, raw)
	}
	return out, rows.Err()
}
