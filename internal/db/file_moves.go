package db

// Данный файл file_moves.go хранит журнал переноса файлов медиатеки в «Исполнитель/Альбом». Перенос идёт
// копированием: файлы копируются и сверяются (фаза copying), затем новое расположение и статус предложения
// записываются в базу одной транзакцией и исходники удаляются (deleting). По фазе после сбоя видно, что делать:
// copying откатывается (исходники целы), deleting доводится до конца (копии уже проверены).

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"path/filepath"
	"strings"
	"time"
)

const (
	FileMoveForward  = "forward"
	FileMoveBackward = "backward"

	// MaxFileMoveItems ограничивает один перенос: альбом со сканами укладывается с большим запасом.
	MaxFileMoveItems   = 2000
	maxFileMovePlanLen = 4 << 20
	maxFileMoveError   = 1 << 10
)

// FileMoveItem — один переносимый файл. Размер, SHA-256, права и время изменения сняты с исходника до копирования.
type FileMoveItem struct {
	From      string `json:"from"`
	To        string `json:"to"`
	TrackID   string `json:"trackId,omitempty"`
	Size      int64  `json:"size"`
	SHA256    string `json:"sha256"`
	Mode      uint32 `json:"mode"`
	ModTimeNS int64  `json:"mtimeNs"`
	Copied    bool   `json:"copied,omitempty"`
	Removed   bool   `json:"removed,omitempty"`
}

// FileMovePlan — всё, что нужно, чтобы довести, откатить или отменить перенос.
type FileMovePlan struct {
	Files       []FileMoveItem `json:"files"`
	CreatedDirs []string       `json:"createdDirs,omitempty"` // созданы этим переносом, сверху вниз
	CleanupDirs []string       `json:"cleanupDirs,omitempty"` // удаляются, если опустели; сначала самые глубокие
	RemovedDirs []string       `json:"removedDirs,omitempty"` // удалены этим переносом
	StopDir     string         `json:"stopDir"`               // выше этой папки ничего не удаляется
}

// FileMove — строка журнала.
type FileMove struct {
	ProposalID int64
	Direction  string
	Phase      string
	Plan       FileMovePlan
	LastError  string
	UpdatedAt  int64
}

// TrackPathChange — новое расположение трека после переноса.
type TrackPathChange struct {
	TrackID string
	Path    string
}

type FileMoveRepository struct{ db *sql.DB }

func NewFileMoveRepository(database *sql.DB) *FileMoveRepository {
	return &FileMoveRepository{db: database}
}

func (r *StagingRepository) FileMoveRepository() *FileMoveRepository {
	return NewFileMoveRepository(r.db)
}

// Validate проверяет план до записи в журнал: пути абсолютные и чистые, файлов не больше лимита.
func (p FileMovePlan) Validate() error {
	if len(p.Files) == 0 || len(p.Files) > MaxFileMoveItems {
		return fmt.Errorf("invalid number of files to move")
	}
	if !cleanAbsPath(p.StopDir) {
		return fmt.Errorf("invalid move root")
	}
	for _, item := range p.Files {
		if !cleanAbsPath(item.From) || !cleanAbsPath(item.To) || item.From == item.To || item.Size < 0 || len(item.SHA256) != 64 || len(item.TrackID) > 256 {
			return fmt.Errorf("invalid file move item")
		}
	}
	for _, dirs := range [][]string{p.CreatedDirs, p.CleanupDirs, p.RemovedDirs} {
		if len(dirs) > MaxFileMoveItems {
			return fmt.Errorf("too many folders in move plan")
		}
		for _, dir := range dirs {
			if !cleanAbsPath(dir) {
				return fmt.Errorf("invalid folder in move plan")
			}
		}
	}
	return nil
}

func cleanAbsPath(path string) bool {
	return path != "" && len(path) <= 16<<10 && filepath.IsAbs(path) && filepath.Clean(path) == path && !strings.ContainsRune(path, 0)
}

func encodeFileMovePlan(plan FileMovePlan) (string, error) {
	if err := plan.Validate(); err != nil {
		return "", err
	}
	raw, err := json.Marshal(plan)
	if err != nil {
		return "", err
	}
	if len(raw) > maxFileMovePlanLen {
		return "", fmt.Errorf("move plan too large")
	}
	return string(raw), nil
}

// Start открывает перенос. Повторный старт возможен только после завершённого или откатившегося переноса.
func (r *FileMoveRepository) Start(ctx context.Context, proposalID int64, direction string, plan FileMovePlan) error {
	if direction != FileMoveForward && direction != FileMoveBackward {
		return fmt.Errorf("invalid move direction")
	}
	raw, err := encodeFileMovePlan(plan)
	if err != nil {
		return err
	}
	result, err := r.db.ExecContext(ctx, `
		INSERT INTO file_moves(proposal_id, direction, phase, plan_json, last_error, updated_at) VALUES(?,?,'copying',?,'',?)
		ON CONFLICT(proposal_id) DO UPDATE SET direction=excluded.direction, phase='copying', plan_json=excluded.plan_json,
			last_error='', updated_at=excluded.updated_at
		WHERE file_moves.phase IN ('done','rolled_back')`, proposalID, direction, raw, time.Now().Unix())
	if err != nil {
		return fmt.Errorf("start file move: %w", err)
	}
	if n, _ := result.RowsAffected(); n != 1 {
		return fmt.Errorf("перенос уже выполняется")
	}
	return nil
}

// SavePlan сохраняет ход копирования или удаления, не меняя фазу.
func (r *FileMoveRepository) SavePlan(ctx context.Context, proposalID int64, plan FileMovePlan) error {
	raw, err := encodeFileMovePlan(plan)
	if err != nil {
		return err
	}
	_, err = r.db.ExecContext(ctx, `UPDATE file_moves SET plan_json=?, updated_at=? WHERE proposal_id=?`, raw, time.Now().Unix(), proposalID)
	return err
}

// CommitCopied одной транзакцией переводит треки на новые пути, меняет статус предложения и фазу на deleting.
// Вперёд: pending → applied; назад (отмена): applied → reverted.
func (r *FileMoveRepository) CommitCopied(ctx context.Context, proposalID int64, direction string, plan FileMovePlan, tracks []TrackPathChange) error {
	raw, err := encodeFileMovePlan(plan)
	if err != nil {
		return err
	}
	tx, err := r.db.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	now := time.Now().Unix()
	for _, change := range tracks {
		folder := filepath.Dir(change.Path)
		if _, err := tx.ExecContext(ctx, `UPDATE tracks SET file_path=?, folder_path=?, updated_at=? WHERE id=?`, change.Path, folder, now, change.TrackID); err != nil {
			return err
		}
		if _, err := tx.ExecContext(ctx, `UPDATE staging_changes SET folder_path=? WHERE scope='track' AND target_id=? AND status='pending'`, folder, change.TrackID); err != nil {
			return err
		}
	}
	var result sql.Result
	if direction == FileMoveForward {
		result, err = tx.ExecContext(ctx, `UPDATE staging_changes SET status='applied', applied_at=? WHERE id=? AND status='pending'`, now, proposalID)
	} else {
		result, err = tx.ExecContext(ctx, `UPDATE staging_changes SET status='reverted' WHERE id=? AND status='applied'`, proposalID)
	}
	if err != nil {
		return err
	}
	if n, _ := result.RowsAffected(); n != 1 {
		return fmt.Errorf("исправление уже не в том статусе")
	}
	result, err = tx.ExecContext(ctx, `UPDATE file_moves SET phase='deleting', plan_json=?, last_error='', updated_at=? WHERE proposal_id=? AND phase='copying' AND direction=?`,
		raw, now, proposalID, direction)
	if err != nil {
		return err
	}
	if n, _ := result.RowsAffected(); n != 1 {
		return fmt.Errorf("перенос не в фазе копирования")
	}
	return tx.Commit()
}

// SetPhase переводит перенос в done или rolled_back и запоминает причину ошибки.
func (r *FileMoveRepository) SetPhase(ctx context.Context, proposalID int64, phase string, plan FileMovePlan, cause error) error {
	if phase != "done" && phase != "rolled_back" && phase != "deleting" && phase != "copying" {
		return fmt.Errorf("invalid move phase")
	}
	raw, err := encodeFileMovePlan(plan)
	if err != nil {
		return err
	}
	_, err = r.db.ExecContext(ctx, `UPDATE file_moves SET phase=?, plan_json=?, last_error=?, updated_at=? WHERE proposal_id=?`,
		phase, raw, boundedMoveError(cause), time.Now().Unix(), proposalID)
	return err
}

func boundedMoveError(cause error) string {
	if cause == nil {
		return ""
	}
	message := strings.TrimSpace(cause.Error())
	if len(message) > maxFileMoveError {
		message = message[:maxFileMoveError]
	}
	return message
}

func (r *FileMoveRepository) Get(ctx context.Context, proposalID int64) (FileMove, error) {
	return scanFileMove(r.db.QueryRowContext(ctx, `SELECT proposal_id, direction, phase, plan_json, last_error, updated_at FROM file_moves WHERE proposal_id=?`, proposalID))
}

// ListUnfinished — переносы, прерванные сбоем или перезапуском.
func (r *FileMoveRepository) ListUnfinished(ctx context.Context) ([]FileMove, error) {
	return r.list(ctx, `phase IN ('copying','deleting')`)
}

// ListDoneForward — завершённые переносы в папки альбомов (не отменённые).
func (r *FileMoveRepository) ListDoneForward(ctx context.Context) ([]FileMove, error) {
	return r.list(ctx, `phase = 'done' AND direction = 'forward'`)
}

func (r *FileMoveRepository) list(ctx context.Context, where string) ([]FileMove, error) {
	rows, err := r.db.QueryContext(ctx, `SELECT proposal_id, direction, phase, plan_json, last_error, updated_at FROM file_moves WHERE `+where+` ORDER BY updated_at`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var out []FileMove
	for rows.Next() {
		move, err := scanFileMove(rows)
		if err != nil {
			return nil, err
		}
		out = append(out, move)
	}
	return out, rows.Err()
}

type fileMoveScanner interface{ Scan(...any) error }

func scanFileMove(row fileMoveScanner) (FileMove, error) {
	var move FileMove
	var raw string
	if err := row.Scan(&move.ProposalID, &move.Direction, &move.Phase, &raw, &move.LastError, &move.UpdatedAt); err != nil {
		return move, err
	}
	if err := json.Unmarshal([]byte(raw), &move.Plan); err != nil {
		return move, fmt.Errorf("decode move plan: %w", err)
	}
	return move, nil
}
