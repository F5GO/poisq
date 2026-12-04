// Package db отвечает за безопасное взаимодействие с базами данных SQLite.
//
// Данный файл repo_staging_groups.go отбирает исправления для экрана «Исправления»: фильтры, группы по альбомам
// (папкам) и состав пачек. Группа никогда не разрывается между страницами.
package db

import (
	"sort"
	"strings"
)

// SureConfidence — с этой уверенности автоматическое исправление считается надёжным.
const SureConfidence = 90

// stagingCategories объединяет технические типы изменений в понятные разделы.
var stagingCategories = map[string][]string{
	"encoding": {"mojibake"},
	"tags":     {"musicbrainz", "artist_canonical", "acoustid_match", UnidentifiedChangeType},
	"covers":   {"cover", "artwork"},
	"manual":   {"manual"},
	"files":    {"audio_gain", "nfo_export"},
	"layout":   {FileMoveChangeType},
}

// StagingCategory возвращает раздел типа изменения.
func StagingCategory(changeType string) string {
	for name, types := range stagingCategories {
		for _, t := range types {
			if t == changeType {
				return name
			}
		}
	}
	return "other"
}

// StagingFilter — условия списка исправлений.
type StagingFilter struct {
	Status   string
	Category string // ключ stagingCategories, пусто — все
	Sure     string // "yes" — надёжные, "check" — требуют проверки, пусто — все
	Folder   *string
	TrackID  string
}

// Valid проверяет значения, пришедшие извне.
func (f StagingFilter) Valid() bool {
	_, known := stagingCategories[f.Category]
	return (f.Category == "" || known) && (f.Sure == "" || f.Sure == "yes" || f.Sure == "check") &&
		(f.Status == "pending" || f.Status == "applied" || f.Status == "ignored") &&
		len(f.TrackID) <= 512 && (f.Folder == nil || len(*f.Folder) <= 4096)
}

const autoTypesSQL = "('mojibake', 'musicbrainz', 'artist_canonical', 'cover', 'acoustid_match')"

func (f StagingFilter) where() (string, []any) {
	where, args := " WHERE status = ?", []any{f.Status}
	if types := stagingCategories[f.Category]; len(types) > 0 {
		where += " AND change_type IN (?" + strings.Repeat(",?", len(types)-1) + ")"
		for _, t := range types {
			args = append(args, t)
		}
	}
	switch f.Sure {
	case "yes":
		where += " AND (confidence >= ? OR change_type NOT IN " + autoTypesSQL + ")"
		args = append(args, SureConfidence)
	case "check":
		where += " AND confidence < ? AND change_type IN " + autoTypesSQL
		args = append(args, SureConfidence)
	}
	if f.Folder != nil {
		where += " AND folder_path = ?"
		args = append(args, *f.Folder)
	}
	if f.TrackID != "" {
		where += " AND target_id = ?"
		args = append(args, f.TrackID)
	}
	return where, args
}

// StagingGroup — исправления одного альбома.
type StagingGroup struct {
	Folder string `json:"folder"`
	Album  string `json:"album"`
	Artist string `json:"artist"`
	Total  int    `json:"total"`
}

// ListGroups возвращает следующие группы после папки after (nil — сначала) с подписью альбома.
func (r *StagingRepository) ListGroups(f StagingFilter, after *string, limit int) ([]StagingGroup, error) {
	where, args := f.where()
	if after != nil {
		where += " AND folder_path > ?"
		args = append(args, *after)
	}
	rows, err := r.db.Query(`
		SELECT g.folder_path, g.n,
		       COALESCE((SELECT album FROM tracks t WHERE t.folder_path = g.folder_path GROUP BY album ORDER BY COUNT(*) DESC, album LIMIT 1), ''),
		       COALESCE((SELECT `+albumOwner+` AS owner FROM tracks t WHERE t.folder_path = g.folder_path GROUP BY owner ORDER BY COUNT(*) DESC, owner LIMIT 1), '')
		FROM (SELECT folder_path, COUNT(*) AS n FROM staging_changes`+where+` GROUP BY folder_path ORDER BY folder_path LIMIT ?) g
		ORDER BY g.folder_path`, append(args, limit)...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := []StagingGroup{}
	for rows.Next() {
		var g StagingGroup
		if err := rows.Scan(&g.Folder, &g.Total, &g.Album, &g.Artist); err != nil {
			return nil, err
		}
		out = append(out, g)
	}
	return out, rows.Err()
}

// ListFiltered возвращает исправления под фильтром, не больше limit.
func (r *StagingRepository) ListFiltered(f StagingFilter, limit int) ([]StagingChangeRecord, error) {
	where, args := f.where()
	return r.scanList(where+" ORDER BY change_type, target_id, id LIMIT ?", append(args, limit)...)
}

// FilteredIDs перечисляет исправления под фильтром, не больше limit.
func (r *StagingRepository) FilteredIDs(f StagingFilter, limit int) ([]int64, error) {
	where, args := f.where()
	return r.queryIDs("SELECT id FROM staging_changes"+where+" ORDER BY id LIMIT ?", append(args, limit)...)
}

// applyOrder — порядок записи, когда у трека несколько исправлений: правка пользователя последняя и поэтому главнее.
const applyOrder = `CASE change_type WHEN 'artist_canonical' THEN 0 WHEN 'musicbrainz' THEN 1 WHEN 'mojibake' THEN 2
	WHEN 'audio_gain' THEN 3 WHEN 'manual' THEN 4 WHEN 'nfo_export' THEN 6 ELSE 5 END`

// OrderForApply оставляет из ids исправления в нужном статусе и расставляет их в безопасном порядке записи.
func (r *StagingRepository) OrderForApply(ids []int64, status string) ([]int64, error) {
	var out []int64
	for start := 0; start < len(ids); start += 500 {
		chunk := ids[start:min(start+500, len(ids))]
		args := []any{status}
		for _, id := range chunk {
			args = append(args, id)
		}
		// Порядок важен только внутри одного трека или папки, поэтому части не смешиваются.
		part, err := r.queryIDs("SELECT id FROM staging_changes WHERE status = ? AND id IN (?"+strings.Repeat(",?", len(chunk)-1)+")", args...)
		if err != nil {
			return nil, err
		}
		out = append(out, part...)
	}
	if len(out) < 2 {
		return out, nil
	}
	ranks := make(map[int64]int, len(out))
	rows, err := r.db.Query("SELECT id, ROW_NUMBER() OVER (ORDER BY folder_path, "+applyOrder+", target_id, id) FROM staging_changes WHERE status = ?", status)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id int64
		var rank int
		if err := rows.Scan(&id, &rank); err != nil {
			return nil, err
		}
		ranks[id] = rank
	}
	sort.Slice(out, func(i, j int) bool { return ranks[out[i]] < ranks[out[j]] })
	return out, rows.Err()
}

// WithoutChangeType убирает из ids исправления указанного типа (например, отметки «Трек не распознан»
// из пачки «Применить»: применять в них нечего).
func (r *StagingRepository) WithoutChangeType(ids []int64, changeType string) ([]int64, error) {
	skip := map[int64]bool{}
	for start := 0; start < len(ids); start += 500 {
		chunk := ids[start:min(start+500, len(ids))]
		args := []any{changeType}
		for _, id := range chunk {
			args = append(args, id)
		}
		part, err := r.queryIDs("SELECT id FROM staging_changes WHERE change_type = ? AND id IN (?"+strings.Repeat(",?", len(chunk)-1)+")", args...)
		if err != nil {
			return nil, err
		}
		for _, id := range part {
			skip[id] = true
		}
	}
	out := make([]int64, 0, len(ids))
	for _, id := range ids {
		if !skip[id] {
			out = append(out, id)
		}
	}
	return out, nil
}

// OrderForUndo расставляет применённые исправления от новых к старым: иначе отмена упёрлась бы в более позднюю правку файла.
func (r *StagingRepository) OrderForUndo(ids []int64) ([]int64, error) {
	ordered, err := r.queryIDs(`SELECT s.id FROM staging_changes s LEFT JOIN writeback_transactions w ON w.proposal_id = s.id
		WHERE s.status = 'applied' GROUP BY s.id ORDER BY COALESCE(MAX(w.rowid), 0) DESC, s.id DESC`)
	if err != nil {
		return nil, err
	}
	wanted := make(map[int64]bool, len(ids))
	for _, id := range ids {
		wanted[id] = true
	}
	out := ordered[:0]
	for _, id := range ordered {
		if wanted[id] {
			out = append(out, id)
		}
	}
	return out, nil
}

// StagingCounts — числа для фильтров: по разделам (с учётом надёжности) и по надёжности (с учётом раздела).
type StagingCounts struct {
	Total      int            `json:"total"`
	Categories map[string]int `json:"categories"`
	Sure       int            `json:"sure"`
	Check      int            `json:"check"`
	// Unidentified — сколько из Total составляют пометки «Трек не распознан»: применять в них нечего.
	Unidentified int `json:"unidentified"`
	// Moves — сколько из Total составляют переносы файлов: «Применить все» по тегам их не запускает.
	Moves int `json:"moves"`
}

// Counts считает исправления для каждого варианта фильтра.
func (r *StagingRepository) Counts(f StagingFilter) (StagingCounts, error) {
	out := StagingCounts{Categories: map[string]int{}}
	base := StagingFilter{Status: f.Status, Folder: f.Folder, TrackID: f.TrackID}
	where, args := base.where()
	rows, err := r.db.Query("SELECT change_type, CASE WHEN confidence >= ? OR change_type NOT IN "+autoTypesSQL+
		" THEN 1 ELSE 0 END AS sure, COUNT(*) FROM staging_changes"+where+" GROUP BY change_type, sure", append([]any{SureConfidence}, args...)...)
	if err != nil {
		return out, err
	}
	defer rows.Close()
	for rows.Next() {
		var changeType string
		var sure, n int
		if err := rows.Scan(&changeType, &sure, &n); err != nil {
			return out, err
		}
		category := StagingCategory(changeType)
		sureFits := f.Sure == "" || (f.Sure == "yes") == (sure == 1)
		categoryFits := f.Category == "" || f.Category == category
		if sureFits {
			out.Categories[category] += n
		}
		if categoryFits && sure == 1 {
			out.Sure += n
		} else if categoryFits {
			out.Check += n
		}
		if sureFits && categoryFits {
			out.Total += n
			switch changeType {
			case UnidentifiedChangeType:
				out.Unidentified += n
			case FileMoveChangeType:
				out.Moves += n
			}
		}
	}
	return out, rows.Err()
}

// BatchCounts возвращает, сколько применённых изменений осталось в каждой из пачек.
func (r *StagingRepository) BatchCounts(batches []string) (map[string]int, error) {
	out := map[string]int{}
	if len(batches) == 0 {
		return out, nil
	}
	args := make([]any, len(batches))
	for i, b := range batches {
		args[i] = b
	}
	rows, err := r.db.Query("SELECT batch_id, COUNT(*) FROM staging_changes WHERE status = 'applied' AND batch_id IN (?"+
		strings.Repeat(",?", len(batches)-1)+") GROUP BY batch_id", args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id string
		var n int
		if err := rows.Scan(&id, &n); err != nil {
			return nil, err
		}
		out[id] = n
	}
	return out, rows.Err()
}

func (r *StagingRepository) queryIDs(query string, args ...any) ([]int64, error) {
	rows, err := r.db.Query(query, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var ids []int64
	for rows.Next() {
		var id int64
		if err := rows.Scan(&id); err != nil {
			return nil, err
		}
		ids = append(ids, id)
	}
	return ids, rows.Err()
}
