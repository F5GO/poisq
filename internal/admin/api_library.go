// Package admin реализует внутренний HTTP-сервер панели управления (:4535).
//
// Данный файл api_library.go обслуживает страницу «Медиатека»: условия списка и массовые действия над треками.
package admin

import (
	"context"
	"net/http"
	"net/url"
	"slices"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/musicmeta"
)

const (
	maxBulkIDs     = 2000  // столько треков можно отметить вручную
	maxBulkTargets = 50000 // верхняя граница действия «со всеми»
	maxFilterBytes = 1024
)

var trackStatuses = []string{"", "all", "none", "plain", "synced", "verified", "instrumental", "mojibake", "no_cover", "uncertain", "ready"}

func validTrackFilter(f db.TrackFilter) bool {
	if !slices.Contains(trackStatuses, f.Status) || !db.ValidTrackSort(f.Sort) {
		return false
	}
	for _, v := range []*string{f.Artist, f.Album, f.AlbumArtist} {
		if v != nil && len(*v) > maxFilterBytes {
			return false
		}
	}
	return true
}

// trackFilter читает условия списка из адреса; ok=false — недопустимое значение.
func trackFilter(q url.Values) (f db.TrackFilter, ok bool) {
	param := func(name string) *string {
		if !q.Has(name) {
			return nil
		}
		v := q.Get(name)
		return &v
	}
	f = db.TrackFilter{
		Status: q.Get("status"), Sort: q.Get("sort"), Desc: q.Get("dir") == "desc",
		Artist: param("artist"), Album: param("album"), AlbumArtist: param("albumArtist"),
	}
	return f, validTrackFilter(f)
}

// libraryIssues считает треки, с которыми что-то надо сделать; условия те же, что у фильтров списка.
func (s *AdminServer) libraryIssues() (map[string]int, error) {
	out := make(map[string]int, 4)
	for _, status := range []string{"none", "plain", "uncertain", "ready", "no_cover", "mojibake"} {
		n, err := s.tracksRepo.CountTracks(db.TrackFilter{Status: status})
		if err != nil {
			return nil, err
		}
		out[status] = n
	}
	return out, nil
}

// handleTracksBulk выполняет действие над отмеченными треками (ids) или над всеми под фильтром (all).
// Треки, которым действие не нужно, пропускаются и попадают в отчёт: найденный текст массово не перезаписывается.
func (s *AdminServer) handleTracksBulk(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	var req struct {
		Action      string   `json:"action"` // lyrics, timings, audit
		IDs         []string `json:"ids"`
		All         bool     `json:"all"`
		Status      string   `json:"status"`
		Artist      *string  `json:"artist"`
		Album       *string  `json:"album"`
		AlbumArtist *string  `json:"albumArtist"`
	}
	if err := decodeJSONBody(r, &req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid bulk request")
		return
	}
	filter := db.TrackFilter{Status: req.Status, Artist: req.Artist, Album: req.Album, AlbumArtist: req.AlbumArtist}
	if req.All == (len(req.IDs) > 0) || len(req.IDs) > maxBulkIDs || !validTrackFilter(filter) ||
		slices.ContainsFunc(req.IDs, func(id string) bool { return id == "" || len(id) > musicmeta.MaxIDBytes }) {
		writeJSONError(w, http.StatusBadRequest, "invalid bulk request")
		return
	}

	var wantStatus, jobType string
	switch req.Action {
	case "lyrics":
		wantStatus, jobType = "none", "tournament"
	case "timings":
		wantStatus, jobType = "plain", "whisper_karaoke"
		if s.keyPool == nil || !s.keyPool.HasKeys("groq") {
			writeJSONError(w, http.StatusBadRequest, "Для создания таймингов нужен ключ Groq. Добавьте его в «Настройки → Сервисы и ключи».")
			return
		}
	case "audit":
	case "loudness":
		if s.analysisSvc == nil {
			writeJSONError(w, http.StatusServiceUnavailable, "audio analysis service unavailable")
			return
		}
	default:
		writeJSONError(w, http.StatusBadRequest, "unknown bulk action")
		return
	}

	var targets []db.BulkTarget
	var err error
	if req.All {
		targets, err = s.tracksRepo.BulkTargets(filter, maxBulkTargets)
	} else {
		targets, err = s.tracksRepo.BulkTargetsByIDs(req.IDs)
	}
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	if req.Action == "audit" {
		seen := map[string]bool{}
		var folders []string
		for _, t := range targets {
			if t.FolderPath != "" && !seen[t.FolderPath] {
				seen[t.FolderPath] = true
				folders = append(folders, t.FolderPath)
			}
		}
		if len(folders) > 0 && !s.startMetadataAudit("", 0, folders...) {
			writeJSONError(w, http.StatusConflict, "Проверка уже идёт. Дождитесь её окончания или остановите в «Исправлениях».")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"folders": len(folders)})
		return
	}

	if req.Action == "loudness" {
		if !s.startLoudnessBatch(targets) {
			writeJSONError(w, http.StatusConflict, "Громкость уже измеряется. Дождитесь окончания.")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"queued": len(targets)})
		return
	}

	var ids []string
	unneeded, notFound := 0, 0
	for _, t := range targets {
		status := t.LyricsStatus
		if status == "" {
			status = "none"
		}
		switch {
		case status != wantStatus:
			unneeded++
		case req.All && req.Action == "lyrics" && t.JobStatus == "not_found":
			notFound++ // уже искали; повторить можно, отметив трек
		default:
			ids = append(ids, t.ID)
		}
	}
	priority := 5
	if req.All {
		priority = 1
	}
	queued, err := s.jobRepo.EnqueueMany(ids, jobType, priority)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	s.worker.Wake()
	writeJSON(w, http.StatusOK, map[string]any{
		"queued": queued, "active": len(ids) - queued, "unneeded": unneeded, "notFound": notFound,
		"paused": s.worker.IsPaused(),
	})
}

// maxLoudnessBatch ограничивает измерение на случай зависшего декодера.
const maxLoudnessBatch = 12 * time.Hour

type loudnessBatch struct {
	Running bool `json:"running"`
	Done    int  `json:"done"`
	Total   int  `json:"total"`
	Failed  int  `json:"failed"`
}

// startLoudnessBatch измеряет громкость треков по одному, деля с одиночными измерениями общий предел нагрузки.
func (s *AdminServer) startLoudnessBatch(targets []db.BulkTarget) bool {
	s.analysisJobMu.Lock()
	defer s.analysisJobMu.Unlock()
	if s.loudness.Running {
		return false
	}
	s.loudness = loudnessBatch{Running: len(targets) > 0, Total: len(targets)}
	if len(targets) == 0 {
		return true
	}
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), maxLoudnessBatch)
		defer cancel()
		for _, target := range targets {
			err := s.measureLoudness(ctx, target.ID)
			s.analysisJobMu.Lock()
			s.loudness.Done++
			if err != nil {
				s.loudness.Failed++
			}
			s.analysisJobMu.Unlock()
		}
		s.analysisJobMu.Lock()
		s.loudness.Running = false
		s.analysisJobMu.Unlock()
	}()
	return true
}

func (s *AdminServer) measureLoudness(ctx context.Context, trackID string) (err error) {
	select {
	case s.analysisSlots <- struct{}{}:
		defer func() { <-s.analysisSlots }()
	case <-ctx.Done():
		return ctx.Err()
	}
	track, err := s.tracksRepo.GetByID(trackID)
	if err != nil {
		return err
	}
	_, err = s.analysisSvc.AnalyzeTrack(ctx, *track)
	return err
}
