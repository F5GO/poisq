// Package db отвечает за безопасное взаимодействие с базами данных SQLite (navidrome.db и poisq.db).
//
// Данный файл repo_staging.go реализует хранение и жизненный цикл предложений по рефакторингу
// метаданных и обложек (Staging-режим), включая сохранение слепка исходных тегов (original_tags_json)
// для мгновенного отката изменений (Undo).
package db

import (
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

// StagingChangeRecord описывает одно предложение по исправлению тегов, кодировки или обложки.
type StagingChangeRecord struct {
	ID               int64  `json:"id"`
	Scope            string `json:"scope"`            // "track" или "folder"
	TargetID         string `json:"targetId"`         // ID трека или путь папки
	FolderPath       string `json:"folderPath"`       // Путь к папке альбома
	ChangeType       string `json:"changeType"`       // "mojibake", "musicbrainz", "cover", "artist_canonical", "acoustid_match"
	Confidence       int    `json:"confidence"`       // 0..100
	CurrentJSON      string `json:"currentJson"`      // Текущие метаданные
	ProposedJSON     string `json:"proposedJson"`     // Предлагаемые метаданные
	OriginalTagsJSON string `json:"originalTagsJson"` // Слепок тегов до применения (для Undo)
	Status           string `json:"status"`           // "pending", "applied", "ignored", "reverted"
	CreatedAt        int64  `json:"createdAt"`
	AppliedAt        int64  `json:"appliedAt"`
	BatchID          string `json:"batchId,omitempty"`

	// Explicit — предложение запросил сам пользователь: прежний отказ его не скрывает.
	Explicit bool `json:"-"`
}

// ErrProposalDeclined — пользователь уже отклонил такое же автоматическое предложение.
var ErrProposalDeclined = errors.New("предложение уже отклонено пользователем")

// UnidentifiedChangeType — отметка «Трек не распознан»: тегов нет, применять нечего, трек распознаётся по звуку.
const UnidentifiedChangeType = "unidentified"

// autoChangeTypes создаёт сканер без участия пользователя, поэтому отказ от них надо помнить.
var autoChangeTypes = map[string]bool{"mojibake": true, "musicbrainz": true, "artist_canonical": true, "cover": true, "acoustid_match": true, UnidentifiedChangeType: true, FileMoveChangeType: true}

// FileMoveChangeType — перенос файлов в «Исполнитель/Альбом»; тегов не меняет.
const FileMoveChangeType = "file_move"

// ChangesTags — автоматическое исправление меняет теги: если разницы в тегах уже нет, оно устарело.
func ChangesTags(changeType string) bool {
	return IsAutoChange(changeType) && changeType != "cover" && changeType != UnidentifiedChangeType && changeType != FileMoveChangeType
}

// StagingRepository инкапсулирует операции с таблицей staging_changes.
type StagingRepository struct {
	db *sql.DB
}

// NewStagingRepository создает новый экземпляр репозитория Staging-предложений.
func NewStagingRepository(db *sql.DB) *StagingRepository {
	return &StagingRepository{db: db}
}

func (r *StagingRepository) MetadataRepository() *MetadataRepository {
	return NewMetadataRepository(r.db)
}

func (r *StagingRepository) Database() *sql.DB { return r.db }

func (r *StagingRepository) MediaEnrichmentRepository() *MediaEnrichmentRepository {
	return NewMediaEnrichmentRepository(r.db)
}

// CreateProposal сохраняет новое предложение в статусе pending, если аналогичное активное предложение еще не создано.
func (r *StagingRepository) CreateProposal(rec StagingChangeRecord) (int64, error) {
	var existingID int64
	err := r.db.QueryRow(`
		SELECT id FROM staging_changes
		WHERE target_id = ? AND change_type = ? AND status = 'pending'
		LIMIT 1
	`, rec.TargetID, rec.ChangeType).Scan(&existingID)
	if err == nil && existingID > 0 {
		_, err = r.db.Exec(`
			UPDATE staging_changes
			SET confidence = ?, current_json = ?, proposed_json = ?
			WHERE id = ?
		`, rec.Confidence, rec.CurrentJSON, rec.ProposedJSON, existingID)
		return existingID, err
	}
	if autoChangeTypes[rec.ChangeType] && !rec.Explicit {
		declined, err := r.declined(rec)
		if err != nil {
			return 0, err
		}
		if declined {
			return 0, ErrProposalDeclined
		}
	}

	now := time.Now().Unix()
	if rec.Scope == "" {
		rec.Scope = "track"
	}
	res, err := r.db.Exec(`
		INSERT INTO staging_changes (
			scope, target_id, folder_path, change_type, confidence,
			current_json, proposed_json, original_tags_json, status, created_at
		) VALUES (?, ?, ?, ?, ?, ?, ?, '{}', 'pending', ?)
	`, rec.Scope, rec.TargetID, rec.FolderPath, rec.ChangeType, rec.Confidence, rec.CurrentJSON, rec.ProposedJSON, now)
	if err != nil {
		return 0, err
	}
	return res.LastInsertId()
}

// declined сообщает, отклонял ли пользователь предложение с тем же смыслом.
func (r *StagingRepository) declined(rec StagingChangeRecord) (bool, error) {
	rows, err := r.db.Query(`
		SELECT proposed_json FROM staging_changes
		WHERE target_id = ? AND change_type = ? AND status = 'ignored'
		ORDER BY id DESC LIMIT 100
	`, rec.TargetID, rec.ChangeType)
	if err != nil {
		return false, err
	}
	defer rows.Close()
	want := proposalMeaning(rec.ChangeType, rec.ProposedJSON)
	for rows.Next() {
		var raw string
		if err := rows.Scan(&raw); err != nil {
			return false, err
		}
		if proposalMeaning(rec.ChangeType, raw) == want {
			return true, nil
		}
	}
	return false, rows.Err()
}

// proposalMeaning оставляет от предложения то, что увидит пользователь в файлах: пояснения и варианты меняются от проверки к проверке.
func proposalMeaning(changeType, raw string) string {
	var fields map[string]any
	if json.Unmarshal([]byte(raw), &fields) != nil {
		return raw
	}
	if changeType == "cover" {
		url, _ := fields["coverUrl"].(string)
		return url
	}
	delete(fields, "reason")
	delete(fields, "aliases")
	clean, _ := json.Marshal(fields)
	return string(clean)
}

// Restore возвращает отклонённое предложение в ожидающие.
func (r *StagingRepository) Restore(id int64) error {
	res, err := r.db.Exec(`
		UPDATE staging_changes SET status = 'pending'
		WHERE id = ? AND status = 'ignored' AND NOT EXISTS (
			SELECT 1 FROM staging_changes p
			WHERE p.target_id = staging_changes.target_id AND p.change_type = staging_changes.change_type AND p.status = 'pending')
	`, id)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return fmt.Errorf("предложение не отклонено или для этого трека уже есть ожидающее")
	}
	return nil
}

// PendingByTarget возвращает ожидающее предложение данного типа; sql.ErrNoRows — его нет.
func (r *StagingRepository) PendingByTarget(targetID, changeType string) (*StagingChangeRecord, error) {
	var id int64
	if err := r.db.QueryRow(`SELECT id FROM staging_changes WHERE target_id = ? AND change_type = ? AND status = 'pending' LIMIT 1`,
		targetID, changeType).Scan(&id); err != nil {
		return nil, err
	}
	return r.GetByID(id)
}

// SetBatch помечает применённое предложение пачкой, которую можно отменить целиком.
func (r *StagingRepository) SetBatch(id int64, batchID string) error {
	_, err := r.db.Exec(`UPDATE staging_changes SET batch_id = ? WHERE id = ? AND status = 'applied'`, batchID, id)
	return err
}

// LastBatch возвращает последнюю пачку, в которой ещё есть применённые изменения, и их число.
func (r *StagingRepository) LastBatch() (string, int, error) {
	var id string
	var n int
	err := r.db.QueryRow(`
		SELECT s.batch_id, COUNT(*) FROM staging_changes s
		WHERE s.status = 'applied' AND s.batch_id = (
			SELECT l.batch_id FROM staging_changes l JOIN writeback_transactions w ON w.proposal_id = l.id
			WHERE l.status = 'applied' AND l.batch_id != '' ORDER BY w.rowid DESC LIMIT 1)
		GROUP BY s.batch_id
	`).Scan(&id, &n)
	if errors.Is(err, sql.ErrNoRows) {
		return "", 0, nil
	}
	return id, n, err
}

// BatchIDs перечисляет применённые изменения пачки от новых к старым: в этом порядке их безопасно отменять.
func (r *StagingRepository) BatchIDs(batchID string) ([]int64, error) {
	rows, err := r.db.Query(`
		SELECT s.id FROM staging_changes s LEFT JOIN writeback_transactions w ON w.proposal_id = s.id
		WHERE s.status = 'applied' AND s.batch_id = ? AND s.batch_id != ''
		ORDER BY COALESCE(w.rowid, 0) DESC, s.id DESC
	`, batchID)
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

// GetByID возвращает запись Staging-предложения по его идентификатору.
func (r *StagingRepository) GetByID(id int64) (*StagingChangeRecord, error) {
	var s StagingChangeRecord
	err := r.db.QueryRow(`
		SELECT id, scope, target_id, folder_path, change_type, confidence,
		       current_json, proposed_json, original_tags_json, status, created_at, applied_at, batch_id
		FROM staging_changes WHERE id = ?
	`, id).Scan(
		&s.ID, &s.Scope, &s.TargetID, &s.FolderPath, &s.ChangeType, &s.Confidence,
		&s.CurrentJSON, &s.ProposedJSON, &s.OriginalTagsJSON, &s.Status, &s.CreatedAt, &s.AppliedAt, &s.BatchID,
	)
	if err != nil {
		return nil, err
	}
	return &s, nil
}

// List возвращает список предложений с фильтрацией по статусу (pending, applied, ignored, reverted).
func (r *StagingRepository) List(statusFilter string, limit int) ([]StagingChangeRecord, error) {
	return r.ListPage(statusFilter, 0, 0, limit)
}

// ListPage returns a deterministic keyset page ordered newest first.
func (r *StagingRepository) ListPage(statusFilter string, beforeCreatedAt, beforeID int64, limit int) ([]StagingChangeRecord, error) {
	if limit <= 0 || limit > 500 {
		limit = 200
	}

	var where string
	var args []any
	conditions := make([]string, 0, 2)
	order := "created_at"
	if statusFilter == "applied" { // история идёт по времени применения
		order = "applied_at"
	}
	if statusFilter != "" && statusFilter != "all" {
		conditions = append(conditions, `status = ?`)
		args = append(args, statusFilter)
	}
	if beforeCreatedAt > 0 && beforeID > 0 {
		conditions = append(conditions, `(`+order+` < ? OR (`+order+` = ? AND id < ?))`)
		args = append(args, beforeCreatedAt, beforeCreatedAt, beforeID)
	}
	if len(conditions) > 0 {
		where = ` WHERE ` + strings.Join(conditions, ` AND `)
	}
	return r.scanList(where+` ORDER BY `+order+` DESC, id DESC LIMIT ?`, append(args, limit)...)
}

func (r *StagingRepository) scanList(tail string, args ...any) ([]StagingChangeRecord, error) {
	rows, err := r.db.Query(`
		SELECT id, scope, target_id, folder_path, change_type, confidence,
		       current_json, proposed_json, original_tags_json, status, created_at, applied_at, batch_id
		FROM staging_changes`+tail, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var list []StagingChangeRecord
	for rows.Next() {
		var s StagingChangeRecord
		if err := rows.Scan(
			&s.ID, &s.Scope, &s.TargetID, &s.FolderPath, &s.ChangeType, &s.Confidence,
			&s.CurrentJSON, &s.ProposedJSON, &s.OriginalTagsJSON, &s.Status, &s.CreatedAt, &s.AppliedAt, &s.BatchID,
		); err != nil {
			return nil, err
		}
		list = append(list, s)
	}
	return list, rows.Err()
}

// Ignore отклоняет ожидающее предложение; применённое отклонить нельзя, его отменяют.
func (r *StagingRepository) Ignore(id int64) error {
	res, err := r.db.Exec(`UPDATE staging_changes SET status = 'ignored' WHERE id = ? AND status = 'pending'`, id)
	if err != nil {
		return err
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return fmt.Errorf("исправление уже не ждёт решения")
	}
	return nil
}

// IsAutoChange сообщает, что предложение создала проверка, а не пользователь.
func IsAutoChange(changeType string) bool { return autoChangeTypes[changeType] }

// MarkApplied сохраняет резервную копию исходных тегов (original_tags_json) и переводит предложение в статус applied.
func (r *StagingRepository) MarkApplied(id int64, originalTagsJSON string) error {
	_, err := r.db.Exec(`
		UPDATE staging_changes
		SET status = 'applied', original_tags_json = ?, applied_at = ?
		WHERE id = ?
	`, originalTagsJSON, time.Now().Unix(), id)
	return err
}

// MarkStatus обновляет статус предложения (например, 'ignored' или 'reverted' после Undo).
func (r *StagingRepository) MarkStatus(id int64, status string) error {
	_, err := r.db.Exec(`UPDATE staging_changes SET status = ? WHERE id = ?`, status, id)
	return err
}

// UpdateProposedJSON обновляет предложенные данные (proposed_json) для предложения.
func (r *StagingRepository) UpdateProposedJSON(id int64, proposedJSON string) error {
	_, err := r.db.Exec(`UPDATE staging_changes SET proposed_json = ? WHERE id = ?`, proposedJSON, id)
	return err
}

// UpdateCurrentJSON обновляет снимок текущего состояния (current_json) для предложения.
func (r *StagingRepository) UpdateCurrentJSON(id int64, currentJSON string) error {
	_, err := r.db.Exec(`UPDATE staging_changes SET current_json = ? WHERE id = ?`, currentJSON, id)
	return err
}

// ClearPendingCoverProposals удаляет не примененные предложения обложек (change_type = 'cover' и status = 'pending'),
// позволяя запустить чистый аудит обложек заново с учетом новых локаторов.
func (r *StagingRepository) ClearPendingCoverProposals() (int64, error) {
	res, err := r.db.Exec(`DELETE FROM staging_changes WHERE change_type = 'cover' AND status = 'pending'`)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// ClearAllPending удаляет все не примененные предложения Staging для полной перезагрузки очереди.
func (r *StagingRepository) ClearAllPending() (int64, error) {
	res, err := r.db.Exec(`DELETE FROM staging_changes WHERE status = 'pending'`)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}
