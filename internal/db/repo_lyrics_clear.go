package db

import (
	"encoding/json"
	"fmt"
	"time"
)

// StudioLyricsFile — .lrc, который записала сама Studio (не лежал в папке до неё).
type StudioLyricsFile struct {
	TrackID  string
	FilePath string
	Content  string
}

// LyricsClearReport — сколько удалено при очистке найденных текстов.
type LyricsClearReport struct {
	Tracks     int64 `json:"tracks"`
	Candidates int64 `json:"candidates"`
	Jobs       int64 `json:"jobs"`
}

// foundLyricsWhere выбирает треки с текстом, найденным или сохранённым Studio. Текст из собственного .lrc
// пользователя (local_lrc) не считается найденным: он остаётся вместе с файлом.
const foundLyricsWhere = `active_source != 'local_lrc' AND (lyrics_status != 'none' OR active_lyrics != '')
	AND id NOT IN (SELECT value FROM json_each(?))`

// StudioLyricsFiles возвращает .lrc, записанные Studio: их можно удалить вместе с найденными текстами.
func (r *TrackRepository) StudioLyricsFiles() ([]StudioLyricsFile, error) {
	rows, err := r.db.Query(`SELECT id, file_path, active_lyrics FROM tracks
		WHERE lrc_file_synced = 1 AND active_source NOT IN ('', 'local_lrc') AND file_path != ''`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []StudioLyricsFile
	for rows.Next() {
		var f StudioLyricsFile
		if err := rows.Scan(&f.TrackID, &f.FilePath, &f.Content); err != nil {
			return nil, err
		}
		out = append(out, f)
	}
	return out, rows.Err()
}

// ClearFoundLyrics одной транзакцией убирает найденные Studio тексты, кандидатов и очередь поиска текстов.
// Треки из keep не трогаются: их .lrc не удалось убрать, и база должна остаться согласованной с файлом.
func (r *TrackRepository) ClearFoundLyrics(keep []string) (LyricsClearReport, error) {
	var report LyricsClearReport
	if keep == nil {
		keep = []string{}
	}
	keepJSON, err := json.Marshal(keep)
	if err != nil {
		return report, err
	}
	tx, err := r.db.Begin()
	if err != nil {
		return report, err
	}
	defer tx.Rollback()

	count := func(target *int64, query string, args ...any) error {
		res, err := tx.Exec(query, args...)
		if err != nil {
			return err
		}
		*target, err = res.RowsAffected()
		return err
	}
	var ignored int64
	steps := []struct {
		target *int64
		query  string
		args   []any
	}{
		{&report.Jobs, `DELETE FROM lyrics_jobs`, nil},
		{&report.Candidates, `DELETE FROM provider_cache`, nil},
		{&ignored, `DELETE FROM lrc_confidence WHERE track_id IN (SELECT id FROM tracks WHERE ` + foundLyricsWhere + `)`, []any{string(keepJSON)}},
		{&ignored, `DELETE FROM lrc_corrections WHERE track_id IN (SELECT id FROM tracks WHERE ` + foundLyricsWhere + `)`, []any{string(keepJSON)}},
		{&report.Tracks, `UPDATE tracks SET lyrics_status = 'none', active_source = '', active_lyrics = '', lrc_file_synced = 0, updated_at = ?
			WHERE ` + foundLyricsWhere, []any{time.Now().Unix(), string(keepJSON)}},
	}
	for _, step := range steps {
		if err := count(step.target, step.query, step.args...); err != nil {
			return LyricsClearReport{}, fmt.Errorf("очистка текстов: %w", err)
		}
	}
	return report, tx.Commit()
}
