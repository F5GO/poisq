// Package admin реализует внутренний HTTP-сервер панели управления (:4535).
//
// Данный файл api_tasks.go собирает всё, что сейчас делается в фоне, в одну сводку для панели «Задачи».
package admin

import (
	"net/http"

	"github.com/F5GO/poisq/internal/db"
)

func (s *AdminServer) handleTasks(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	out := map[string]any{}
	if s.jobRepo != nil {
		views, statuses, err := s.jobRepo.CountViews()
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		lyrics := map[string]any{"active": views[db.JobsActive], "waiting": statuses["waiting_quota"], "paused": s.worker != nil && s.worker.IsPaused(), "failed": statuses["failed"]}
		if statuses["running"] > 0 {
			if jobs, err := s.jobRepo.ListView(db.JobsActive, 1, 0); err == nil && len(jobs) == 1 && jobs[0].Status == "running" {
				stage := ""
				if s.worker != nil {
					stage = s.worker.JobStage(jobs[0].ID)
				}
				lyrics["current"] = map[string]any{"id": jobs[0].ID, "trackId": jobs[0].TrackID, "title": jobs[0].Title, "artist": jobs[0].Artist, "stage": stage, "jobType": jobs[0].JobType}
			}
		}
		out["lyrics"] = lyrics
	}
	s.auditMu.RLock()
	audit := s.auditStatus
	audit.Deferred = len(s.auditDeferred)
	s.auditMu.RUnlock()
	s.batchMu.Lock()
	batch := s.batch
	s.batchMu.Unlock()
	batch.Failures = nil
	s.analysisJobMu.Lock()
	out["loudness"] = s.loudness
	s.analysisJobMu.Unlock()
	out["audit"], out["fixes"] = audit, batch
	if s.biographies != nil {
		queued, current, err := s.biographies.ActiveJobs(r.Context())
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		out["biographies"] = map[string]any{"active": queued, "current": current}
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, out)
}
