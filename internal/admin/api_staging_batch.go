// Package admin реализует внутренний HTTP-сервер панели управления (:4535).
//
// Данный файл api_staging_batch.go выполняет действия над многими исправлениями в фоне: вкладку можно закрыть,
// ход виден после возврата, работу можно остановить, а применённое отменить целиком.
package admin

import (
	"context"
	"crypto/rand"
	"encoding/hex"
	"fmt"
	"net/http"
	"path/filepath"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
)

const (
	maxBatchTargets  = 50000
	maxBatchFailures = 100
	maxBatchCovers   = 500
	maxCoverURLBytes = 2048
)

type stagingBatch struct {
	Running    bool             `json:"running"`
	Action     string           `json:"action,omitempty"`
	BatchID    string           `json:"batchId,omitempty"`
	Done       int              `json:"done"`
	Total      int              `json:"total"`
	Succeeded  int              `json:"succeeded"`
	Unneeded   int              `json:"unneeded"` // изменений уже не осталось
	FailedN    int              `json:"failed"`
	Failures   []stagingFailure `json:"failures"`
	Stopped    bool             `json:"stopped,omitempty"`
	Generation int64            `json:"generation"`
}

// handleStagingBatch: POST запускает действие, GET показывает ход, DELETE останавливает после текущего файла.
func (s *AdminServer) handleStagingBatch(w http.ResponseWriter, r *http.Request) {
	switch r.Method {
	case http.MethodGet:
		s.batchMu.Lock()
		state := s.batch
		state.Failures = append([]stagingFailure{}, s.batch.Failures...)
		s.batchMu.Unlock()
		writeJSON(w, http.StatusOK, state)
		return
	case http.MethodDelete:
		s.batchMu.Lock()
		s.batchStop = true
		s.batchMu.Unlock()
		writeJSON(w, http.StatusOK, map[string]string{"status": "stopping"})
		return
	case http.MethodPost:
	default:
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		Action   string           `json:"action"` // apply, ignore, restore, undo
		IDs      []int64          `json:"ids"`
		All      bool             `json:"all"` // все под фильтром
		Category string           `json:"category"`
		Sure     string           `json:"sure"`
		Folder   *string          `json:"folder"`
		TrackID  string           `json:"trackId"`
		BatchID  string           `json:"batchId"` // для undo: вся пачка
		Covers   map[int64]string `json:"covers"`  // обложки, выбранные вместо предложенных
	}
	if err := decodeJSONBody(r, &req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid batch request")
		return
	}
	status := map[string]string{"apply": "pending", "ignore": "pending", "restore": "ignored", "undo": "applied"}[req.Action]
	filter := db.StagingFilter{Status: status, Category: req.Category, Sure: req.Sure, Folder: req.Folder, TrackID: req.TrackID}
	ways := 0
	for _, used := range []bool{len(req.IDs) > 0, req.All, req.BatchID != ""} {
		if used {
			ways++
		}
	}
	valid := status != "" && ways == 1 && filter.Valid() && len(req.IDs) <= maxBatchTargets && len(req.Covers) <= maxBatchCovers &&
		(req.BatchID == "" || req.Action == "undo" && batchIDPattern.MatchString(req.BatchID)) &&
		(len(req.Covers) == 0 || req.Action == "apply")
	for _, url := range req.Covers {
		valid = valid && len(url) <= maxCoverURLBytes
	}
	if !valid {
		writeJSONError(w, http.StatusBadRequest, "invalid batch request")
		return
	}

	ids, err := req.IDs, error(nil)
	if req.All {
		ids, err = s.stagingRepo.FilteredIDs(filter, maxBatchTargets)
	} else if req.BatchID != "" {
		ids, err = s.stagingRepo.BatchIDs(req.BatchID)
	}
	if err == nil {
		if req.Action == "undo" {
			ids, err = s.stagingRepo.OrderForUndo(ids)
		} else {
			ids, err = s.stagingRepo.OrderForApply(ids, status)
		}
	}
	if err == nil && req.Action == "apply" {
		before := len(ids)
		ids, err = s.stagingRepo.WithoutChangeType(ids, db.UnidentifiedChangeType)
		// «Применить все» по тегам не переносит файлы: переносы подтверждают в разделе «Расположение».
		if err == nil && req.All && filter.Category != "layout" {
			ids, err = s.stagingRepo.WithoutChangeType(ids, db.FileMoveChangeType)
		}
		if err == nil && len(ids) == 0 && before > 0 {
			writeJSONError(w, http.StatusBadRequest, "Здесь нечего применять: нераспознанные треки сначала распознают по звуку, а переносы файлов подтверждают в разделе «Расположение».")
			return
		}
	}
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if len(ids) == 0 {
		writeJSONError(w, http.StatusBadRequest, "Таких исправлений уже нет. Обновите страницу.")
		return
	}
	if !s.startStagingBatch(req.Action, ids, req.Covers) {
		writeJSONError(w, http.StatusConflict, "Другое действие ещё выполняется. Дождитесь его окончания.")
		return
	}
	writeJSON(w, http.StatusAccepted, map[string]any{"total": len(ids)})
}

func (s *AdminServer) startStagingBatch(action string, ids []int64, covers map[int64]string) bool {
	var raw [16]byte
	if _, err := rand.Read(raw[:]); err != nil {
		return false
	}
	s.batchMu.Lock()
	defer s.batchMu.Unlock()
	if s.batch.Running {
		return false
	}
	s.batchStop = false
	s.batch = stagingBatch{Running: true, Action: action, Total: len(ids), Generation: s.batch.Generation + 1}
	if action == "apply" {
		s.batch.BatchID = hex.EncodeToString(raw[:])
	}
	go s.runStagingBatch(action, s.batch.BatchID, ids, covers)
	return true
}

func (s *AdminServer) runStagingBatch(action, batchID string, ids []int64, covers map[int64]string) {
	defer func() {
		if p := recover(); p != nil { // один повреждённый файл не должен ронять сервис и оставлять вечное «выполняется»
			logger.Error("[STAGING] Паника при выполнении пачки: %v", p)
		}
		s.batchMu.Lock()
		s.batch.Running = false
		s.batchMu.Unlock()
	}()
	for _, id := range ids {
		s.batchMu.Lock()
		if s.batchStop {
			s.batch.Stopped = true
			s.batchMu.Unlock()
			return
		}
		s.batchMu.Unlock()
		unneeded, err := s.runStagingAction(context.Background(), action, batchID, id, covers[id])
		s.batchMu.Lock()
		s.batch.Done++
		switch {
		case err != nil:
			s.batch.FailedN++
			if len(s.batch.Failures) < maxBatchFailures {
				s.batch.Failures = append(s.batch.Failures, stagingFailure{ID: id, Name: s.stagingName(id), Error: err.Error()})
			}
		case unneeded:
			s.batch.Unneeded++
		default:
			s.batch.Succeeded++
		}
		s.batchMu.Unlock()
	}
}

func (s *AdminServer) runStagingAction(ctx context.Context, action, batchID string, id int64, cover string) (unneeded bool, err error) {
	defer func() {
		if p := recover(); p != nil {
			logger.Error("[STAGING] Паника в исправлении #%d: %v", id, p)
			err = fmt.Errorf("внутренняя ошибка обработки файла")
		}
	}()
	switch action {
	case "ignore":
		return false, s.stagingRepo.Ignore(id)
	case "restore":
		return false, s.stagingRepo.Restore(id)
	case "undo":
		return false, s.stagingSvc.UndoProposal(ctx, id)
	}
	rec, err := s.stagingRepo.GetByID(id)
	if err != nil {
		return false, err
	}
	// Предыдущее исправление того же трека могло уже записать это значение: перезаписывать файл незачем.
	if db.ChangesTags(rec.ChangeType) && rec.Status == "pending" {
		if changes, err := s.stagingSvc.ProposalChanges(ctx, *rec); err == nil && len(changes) == 0 {
			return true, s.stagingRepo.MarkStatus(id, "obsolete")
		}
	}
	err = s.stagingSvc.ApplyProposalWithCustomCover(ctx, id, cover)
	if batchErr := s.stagingRepo.SetBatch(id, batchID); batchErr != nil { // ошибка после записи файла тоже оставляет изменение применённым
		logger.Warn("[STAGING] Не удалось отметить пачку для предложения #%d: %v", id, batchErr)
	}
	return false, err
}

// stagingName подписывает исправление для списка ошибок.
func (s *AdminServer) stagingName(id int64) string {
	rec, err := s.stagingRepo.GetByID(id)
	if err != nil {
		return ""
	}
	if rec.Scope == "track" {
		if track, err := s.tracksRepo.GetByID(rec.TargetID); err == nil {
			return track.Artist + " — " + track.Title
		}
	}
	return filepath.Base(rec.FolderPath)
}
