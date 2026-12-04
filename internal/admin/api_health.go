// Package admin реализует внутренний HTTP-сервер панели управления (:4535),
// предоставляющий REST API и современный веб-интерфейс для управления медиатекой.
//
// Данный файл api_health.go обрабатывает запросы Дашборда здоровья медиатеки (/api/v1/health)
// и запуск синхронизации с Navidrome или глубокого аудита папок (MusicBrainz / Cover Art).
package admin

import (
	"context"
	"database/sql"
	"errors"
	"net/http"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/keypool"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/musicmeta"
)

const maxAuditDuration = 24 * time.Hour

type metadataAuditStatus struct {
	Running      bool   `json:"running"`
	TrackID      string `json:"trackId,omitempty"`
	LimitFolders int    `json:"limitFolders,omitempty"`
	Done         int    `json:"done"`
	Total        int    `json:"total"`
	Resumed      bool   `json:"resumed,omitempty"` // дообработка отложенных папок
	Stopped      bool   `json:"stopped,omitempty"`
	Created      int    `json:"created"`
	Error        string `json:"error,omitempty"`
	Deferred     int    `json:"deferred"` // папок ждут восстановления лимита ИИ
	StartedAt    int64  `json:"startedAt,omitempty"`
	FinishedAt   int64  `json:"finishedAt,omitempty"`
}

func (s *AdminServer) handleHealth(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	stats, err := s.tracksRepo.GetHealthStats()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	issues, err := s.libraryIssues()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	alignerState := map[string]any{"configured": s.alignerCli != nil}
	if s.alignerCli != nil {
		ctx, cancel := context.WithTimeout(r.Context(), 2*time.Second)
		err := s.alignerCli.Healthy(ctx)
		cancel()
		alignerState["ok"] = err == nil
		if err != nil {
			alignerState["error"] = err.Error()
		}
	}

	var duplicates int64
	if s.scanner != nil {
		duplicates = s.scanner.Duplicates()
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"duplicates":   duplicates,
		"stats":        stats,
		"issues":       issues,
		"workerPaused": s.worker.IsPaused(),
		"serverTime":   time.Now().Unix(),
		"aligner":      alignerState,
	})
}

func (s *AdminServer) handleScanSync(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	if s.scanner == nil {
		writeJSONError(w, http.StatusServiceUnavailable, "metadata audit service unavailable")
		return
	}

	var navDB *sql.DB
	if s.openNavDB != nil {
		var err error
		navDB, err = s.openNavDB()
		if err == nil && navDB != nil {
			defer navDB.Close()
		}
	}

	synced, err := s.scanner.SyncFromNavidromeDB(navDB)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"status":       "ok",
		"syncedTracks": synced,
		"duplicates":   s.scanner.Duplicates(),
	})
}

func (s *AdminServer) handleScanAudit(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		s.auditMu.RLock()
		status := s.auditStatus
		status.Deferred = len(s.auditDeferred)
		s.auditMu.RUnlock()
		writeJSON(w, http.StatusOK, status)
		return
	}
	if r.Method == http.MethodDelete { // остановить проверку; найденное остаётся
		s.auditMu.RLock()
		cancel := s.auditCancel
		s.auditMu.RUnlock()
		s.clearDeferredAudits()
		if cancel != nil {
			cancel()
		}
		writeJSON(w, http.StatusOK, map[string]any{"status": "stopping"})
		return
	}
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		LimitFolders int    `json:"limitFolders"`
		TrackID      string `json:"trackId"`
	}
	if err := decodeJSONBody(r, &req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid audit request")
		return
	}
	req.TrackID = strings.TrimSpace(req.TrackID)
	if len(req.TrackID) > musicmeta.MaxIDBytes {
		writeJSONError(w, http.StatusBadRequest, "invalid track id")
		return
	}

	if req.LimitFolders < 0 {
		req.LimitFolders = 0 // вся медиатека
	}
	if req.LimitFolders > 500 {
		req.LimitFolders = 500
	}

	if !s.startMetadataAudit(req.TrackID, req.LimitFolders) {
		writeJSONError(w, http.StatusConflict, "Проверка уже идёт. Дождитесь её окончания или остановите.")
		return
	}

	writeJSON(w, http.StatusAccepted, map[string]any{
		"status":  "started",
		"message": "Глубокий аудит MusicBrainz и обложек запущен в фоне (Staging-режим)",
	})
}

func (s *AdminServer) startMetadataAudit(trackID string, limit int, folders ...string) bool {
	if s.scanner == nil {
		return false
	}
	s.auditMu.Lock()
	if s.auditStatus.Running {
		s.auditMu.Unlock()
		return false
	}
	s.auditStatus = metadataAuditStatus{Running: true, TrackID: trackID, LimitFolders: limit, StartedAt: time.Now().Unix()}
	// Верхняя граница на случай зависшего внешнего сервиса: вся медиатека при лимите MusicBrainz идёт часами.
	ctx, cancel := context.WithTimeout(context.Background(), maxAuditDuration)
	s.auditCancel = cancel
	s.auditMu.Unlock()

	go func(limit int, trackID string) {
		defer cancel()
		var created int
		var err error
		if trackID != "" {
			logger.Info("[AUDIT] Проверка трека %s...", trackID)
			created, err = s.scanner.RunTrackAudit(ctx, trackID)
			if keypool.AsLimit(err) != nil {
				err = nil
				if track, trackErr := s.tracksRepo.GetByID(trackID); trackErr == nil {
					s.deferAudit(deferredAudit{Folder: track.FolderPath, TrackID: trackID})
				}
			}
		} else {
			logger.Info("[AUDIT] Запуск глубокого аудита для %d папок...", limit)
			progress := func(done, total, created int) {
				s.auditMu.Lock()
				s.auditStatus.Done, s.auditStatus.Total, s.auditStatus.Created = done, total, created
				s.auditMu.Unlock()
			}
			deferred := func(folder string) {
				if ctx.Err() == nil {
					s.deferAudit(deferredAudit{Folder: folder})
				}
			}
			if len(folders) > 0 {
				created, err = s.scanner.RunFoldersAudit(ctx, folders, progress, deferred)
			} else {
				created, err = s.scanner.RunDeepAudit(ctx, limit, progress, deferred)
			}
		}
		// Раскладка по папкам — локальная проверка без сети: после полной проверки смотрим всю медиатеку, после трека — его папку.
		if s.layout != nil && err == nil {
			var moved int
			var layoutErr error
			if trackID != "" {
				moved, layoutErr = s.layout.ProposeForTracks(ctx, []string{trackID})
			} else if len(folders) == 0 {
				moved, layoutErr = s.layout.ProposeAll(ctx)
			}
			if layoutErr != nil {
				logger.Warn("[LAYOUT] Проверка расположения файлов: %v", layoutErr)
			}
			created += moved
		}
		// Привязка к MusicBrainz без других изменений применяется сама и в счёт найденного не идёт.
		if quiet := s.applyQuietLinks(context.Background()); quiet > 0 {
			created = max(0, created-quiet)
		}
		if err != nil {
			logger.Warn("[AUDIT] Ошибка при выполнении аудита: %v", err)
		} else {
			logger.Info("[AUDIT] Глубокий аудит завершен. Создано новых предложений: %d", created)
		}
		s.auditMu.Lock()
		s.auditStatus.Running = false
		s.auditCancel = nil
		s.auditStatus.Created = created
		s.auditStatus.FinishedAt = time.Now().Unix()
		if err == nil && trackID == "" && len(folders) == 0 && limit == 0 {
			s.rememberFullAudit()
		}
		if errors.Is(err, context.Canceled) {
			s.auditStatus.Stopped = true
		} else if errors.Is(err, context.DeadlineExceeded) {
			s.auditStatus.Error = "проверка не успела закончиться за отведённое время"
		} else if err != nil {
			s.auditStatus.Error = err.Error()
		}
		s.auditMu.Unlock()
	}(limit, trackID)
	return true
}
