// Package admin реализует внутренний HTTP-сервер панели управления (:4535),
// предоставляющий REST API и современный веб-интерфейс для управления медиатекой.
//
// Данный файл api_lyrics.go реализует эндпоинты Менеджера LRC: фильтрацию треков,
// мгновенное переключение между сохраненными ответами 5 провайдеров из provider_cache,
// ручную правку таймингов (с атомарной записью .lrc рядом с треком) и постановку задач в очередь.
package admin

import (
	"database/sql"
	"encoding/json"
	"errors"
	"net/http"
	"strconv"
	"strings"

	"github.com/F5GO/poisq/internal/aligner"
	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/lyrics"
	"github.com/F5GO/poisq/internal/search"
)

func (s *AdminServer) handleTracksList(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	filter, ok := trackFilter(r.URL.Query())
	if !ok {
		writeJSONError(w, http.StatusBadRequest, "invalid track filter")
		return
	}
	search := r.URL.Query().Get("q")
	limit := 500
	if rawLimit := strings.TrimSpace(r.URL.Query().Get("limit")); rawLimit != "" {
		if parsed, lerr := strconv.Atoi(rawLimit); lerr == nil && parsed > 0 {
			limit = min(parsed, 2000)
		}
	}

	offset, _ := strconv.Atoi(r.URL.Query().Get("offset"))

	var tracks []db.TrackRecord
	var total int
	var err error
	if strings.TrimSpace(search) == "" {
		if tracks, err = s.tracksRepo.ListTracksPage(filter, limit, offset); err == nil {
			total, err = s.tracksRepo.CountTracks(filter)
		}
	} else {
		// Поиск ранжирует всю медиатеку и отдаёт лучшие совпадения одной страницей.
		tracks, err = s.smartSearchTracks(filter, search, limit)
		total = len(tracks)
	}
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	ids := make([]string, len(tracks))
	for i, t := range tracks {
		ids[i] = t.ID
	}
	jobs := map[string]string{}
	if s.jobRepo != nil {
		if jobs, err = s.jobRepo.ActiveByTracks(ids); err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"tracks": tracks, "total": total, "jobs": jobs})
}

// maxLibraryGroups ограничивает ответ: столько карточек на одной странице уже не читают.
const maxLibraryGroups = 5000

// handleTrackGroups отдаёт исполнителей (kind=artists) или альбомы (kind=albums) по всей медиатеке.
func (s *AdminServer) handleTrackGroups(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	kind := r.URL.Query().Get("kind")
	if kind != "artists" && kind != "albums" {
		writeJSONError(w, http.StatusBadRequest, "kind must be artists or albums")
		return
	}
	filter, ok := trackFilter(r.URL.Query())
	if !ok {
		writeJSONError(w, http.StatusBadRequest, "invalid track filter")
		return
	}
	groups, err := s.tracksRepo.ListGroups(kind == "albums", filter, maxLibraryGroups)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	if kind == "artists" && s.biographies != nil {
		described, err := s.biographies.DescribedArtists(r.Context())
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		for i := range groups {
			groups[i].Described = described[strings.TrimSpace(groups[i].Artist)]
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{"groups": groups})
}

func (s *AdminServer) handleLyricsCache(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	trackID := strings.TrimSpace(r.URL.Query().Get("trackId"))
	if trackID == "" {
		writeJSONError(w, http.StatusBadRequest, "trackId is required")
		return
	}

	track, err := s.tracksRepo.GetByID(trackID)
	if err != nil {
		writeJSONError(w, http.StatusNotFound, "track not found")
		return
	}

	cached, err := s.cacheRepo.ListByTrack(trackID)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"track":      track,
		"candidates": cached,
		"confidence": s.confidenceFor(track.ID),
	})
}

func (s *AdminServer) handleLyricsSave(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		TrackID  string `json:"trackId"`
		Source   string `json:"source"`
		Content  string `json:"content"`
		Verified bool   `json:"verified"`
		// Confidence — актуальная уверенность по строкам после правок в редакторе (необязательно).
		Confidence json.RawMessage `json:"confidence"`
		// Corrections — ручные правки времени строк «было → стало» (необязательно).
		Corrections []db.Correction `json:"corrections"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid request body")
		return
	}

	track, err := s.tracksRepo.GetByID(req.TrackID)
	if err != nil {
		writeJSONError(w, http.StatusNotFound, "track not found")
		return
	}

	content := strings.TrimSpace(req.Content)
	if content == "" {
		writeJSONError(w, http.StatusBadRequest, "текст не может быть пустым")
		return
	}

	source := strings.TrimSpace(req.Source)
	if source == "" {
		source = "manual_edit"
	}

	status := "plain"
	if len(lyrics.ParseLRC(content)) > 0 { // «Проверен» бывает только текст с таймингами
		status = "synced"
		if req.Verified {
			status = "verified"
		}
	}

	// Атомарно сохраняем .lrc файл прямо рядом с аудиофайлом, чтобы Navidrome сразу его подтянул
	lrcWritten := false
	lrcPath, writeErr := s.lrcWriter.WriteForAudioFile(track.FilePath, content)
	if writeErr == nil {
		lrcWritten = true
	}

	if err := s.tracksRepo.UpdateLyrics(track.ID, status, source, content, track.LangCode, lrcWritten); err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	s.storeEditorFeedback(track.ID, req.Confidence, req.Corrections)

	writeJSON(w, http.StatusOK, map[string]any{
		"status":     status,
		"lrcWritten": lrcWritten,
		"lrcPath":    lrcPath,
		"writeError": errString(writeErr),
	})
}

func (s *AdminServer) handleLyricsDelete(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost && r.Method != http.MethodDelete {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		TrackID string `json:"trackId"`
	}
	if r.Method == http.MethodDelete {
		req.TrackID = strings.TrimSpace(r.URL.Query().Get("trackId"))
	} else {
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			writeJSONError(w, http.StatusBadRequest, "invalid request body")
			return
		}
	}

	trackID := strings.TrimSpace(req.TrackID)
	if trackID == "" {
		writeJSONError(w, http.StatusBadRequest, "trackId is required")
		return
	}

	track, err := s.tracksRepo.GetByID(trackID)
	if err != nil {
		writeJSONError(w, http.StatusNotFound, "track not found")
		return
	}

	var lrcDeletedPath string
	var delErr error
	if s.lrcWriter != nil && track.FilePath != "" {
		lrcDeletedPath, delErr = s.lrcWriter.DeleteForAudioFile(track.FilePath)
	}

	if err := s.tracksRepo.ClearLyrics(track.ID); err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	_ = s.cacheRepo.DeleteAllByTrack(track.ID)
	if s.confidence != nil {
		_ = s.confidence.Delete(track.ID)
	}

	logger.Info("[API] Удален текст и файл .lrc для трека «%s — %s» (%s)", track.Artist, track.Title, track.ID)
	writeJSON(w, http.StatusOK, map[string]any{
		"ok":         true,
		"status":     "none",
		"lrcDeleted": lrcDeletedPath,
		"deleteErr":  errString(delErr),
	})
}

func (s *AdminServer) handleLyricsEnqueue(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		TrackID    string `json:"trackId"`
		JobType    string `json:"jobType"` // "tournament", "ai_consensus", "whisper_karaoke", "full_pipeline"
		EnqueueAll bool   `json:"enqueueAll"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid request body")
		return
	}
	if req.JobType == "" {
		req.JobType = "full_pipeline"
	}

	if req.JobType == "whisper_karaoke" && (s.keyPool == nil || !s.keyPool.HasKeys("groq")) {
		writeJSONError(w, http.StatusBadRequest, "Для таймингов нужен ключ Groq. Добавьте его в «Настройки → Сервисы и ключи».")
		return
	}

	logger.Info("[API] Постановка задачи в очередь: trackId=%s, jobType=%s, enqueueAll=%v", req.TrackID, req.JobType, req.EnqueueAll)

	enqueued := 0
	if req.EnqueueAll {
		targets, err := s.tracksRepo.BulkTargets(db.TrackFilter{Status: "none"}, 500)
		if err == nil {
			ids := make([]string, len(targets))
			for i, t := range targets {
				ids[i] = t.ID
			}
			enqueued, err = s.jobRepo.EnqueueMany(ids, req.JobType, 1)
		}
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
	} else if strings.TrimSpace(req.TrackID) != "" {
		if err := s.jobRepo.Enqueue(strings.TrimSpace(req.TrackID), req.JobType, 10); err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		enqueued = 1
	}

	s.worker.Wake()
	writeJSON(w, http.StatusOK, map[string]any{
		"status":   "queued",
		"enqueued": enqueued,
	})
}

func (s *AdminServer) handleJobsList(w http.ResponseWriter, r *http.Request) {
	// ?trackId= — задача одного трека для баннера на странице «Тексты», без выборки всей очереди.
	if trackID := strings.TrimSpace(r.URL.Query().Get("trackId")); r.Method == http.MethodGet && trackID != "" {
		job, err := s.jobRepo.GetByTrack(trackID)
		if errors.Is(err, sql.ErrNoRows) {
			writeJSON(w, http.StatusOK, map[string]any{"job": nil})
			return
		}
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		stage := ""
		if s.worker != nil {
			stage = s.worker.JobStage(job.ID)
		}
		writeJSON(w, http.StatusOK, map[string]any{"job": job, "stage": stage})
		return
	}
	if r.Method == http.MethodDelete {
		idStr := r.URL.Query().Get("id")
		if idStr != "" {
			if id, err := strconv.ParseInt(idStr, 10, 64); err == nil && id > 0 {
				_ = s.jobRepo.DeleteJob(id)
				if s.worker != nil {
					s.worker.StopJob(id)
				}
			}
		}
	} else if r.Method == http.MethodPost {
		var req struct {
			Paused bool `json:"paused"`
		}
		if err := json.NewDecoder(r.Body).Decode(&req); err == nil {
			if err := s.setQueuePaused(req.Paused); err != nil {
				writeJSONError(w, http.StatusInternalServerError, err.Error())
				return
			}
		}
	}

	q := r.URL.Query()
	view := db.JobView(q.Get("view"))
	if view == "" {
		view = db.JobsActive
	}
	offset, _ := strconv.Atoi(q.Get("offset"))
	if !view.Valid() || offset < 0 || offset > 1_000_000 {
		writeJSONError(w, http.StatusBadRequest, "invalid jobs view")
		return
	}
	jobs, err := s.jobRepo.ListView(view, jobsPage, offset)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	views, statuses, err := s.jobRepo.CountViews()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	stages := make(map[int64]string)
	logs := make(map[int64][]string)
	if s.worker != nil {
		for _, j := range jobs {
			if stage := s.worker.JobStage(j.ID); stage != "" {
				stages[j.ID] = stage
			}
		}
		// Журнал нужен только раскрытым задачам.
		for i, raw := range strings.Split(q.Get("logs"), ",") {
			if id, err := strconv.ParseInt(raw, 10, 64); err == nil && i < jobsPage {
				logs[id] = s.worker.GetJobLogs(id)
			}
		}
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"jobs": jobs, "stages": stages, "jobLogs": logs, "counts": views, "statuses": statuses,
		"paused": s.worker != nil && s.worker.IsPaused(),
	})
}

const jobsPage = 100

// handleJobAction обрабатывает индивидуальные команды над задачами очереди:
// "pause" — приостановить конкретную задачу;
// "resume" — возобновить конкретную задачу;
// "retry" — сбросить счетчики и перезапустить задачу;
// "delete" — удалить задачу из очереди.
func (s *AdminServer) handleJobAction(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost && r.Method != http.MethodDelete {
		writeJSONError(w, http.StatusMethodNotAllowed, "Разрешены только POST и DELETE")
		return
	}

	var req struct {
		ID     int64  `json:"id"`
		Action string `json:"action"` // "pause", "resume", "retry", "delete"
		Stage  string `json:"stage"`  // "resume" (с последнего этапа) или "restart" (заново с 1 этапа)
	}

	if r.Method == http.MethodDelete {
		idStr := r.URL.Query().Get("id")
		if idStr != "" {
			req.ID, _ = strconv.ParseInt(idStr, 10, 64)
			req.Action = "delete"
		}
	} else {
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			writeJSONError(w, http.StatusBadRequest, "Неверный формат JSON запроса")
			return
		}
	}

	if bulk := map[string]func() (int64, error){
		"retry-problems": s.jobRepo.RetryProblems, "clear-done": s.jobRepo.ClearDone, "cancel-pending": s.jobRepo.CancelPending,
	}[req.Action]; bulk != nil {
		n, err := bulk()
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		if s.worker != nil {
			s.worker.Wake()
		}
		writeJSON(w, http.StatusOK, map[string]any{"ok": true, "count": n})
		return
	}
	if req.ID <= 0 {
		writeJSONError(w, http.StatusBadRequest, "Не указан корректный ID задачи")
		return
	}

	var err error
	switch req.Action {
	case "pause":
		err = s.jobRepo.PauseJob(req.ID)
		if err == nil && s.worker != nil {
			s.worker.StopJob(req.ID)
		}
		logger.Info("[API] Задача #%d приостановлена пользователем", req.ID)
	case "resume":
		err = s.jobRepo.ResumeJob(req.ID)
		if err == nil && s.worker != nil {
			s.worker.Wake()
		}
		logger.Info("[API] Задача #%d возобновлена пользователем", req.ID)
	case "retry":
		if req.Stage == "restart" {
			if jobRec, jErr := s.jobRepo.GetByID(req.ID); jErr == nil && jobRec != nil {
				_ = s.cacheRepo.Delete(jobRec.TrackID, "whisper_raw")
				_ = s.cacheRepo.Delete(jobRec.TrackID, "whisper_words_v2")
				_ = s.cacheRepo.Delete(jobRec.TrackID, "whisper_words_v3")
				logger.Info("[API] Задача #%d: очищен промежуточный кэш Whisper для трека %s (перезапуск с 1 этапа)", req.ID, jobRec.TrackID)
			}
			if s.worker != nil {
				s.worker.ClearJobLogs(req.ID)
			}
		}
		err = s.jobRepo.RetryJob(req.ID)
		if err == nil && s.worker != nil {
			s.worker.Wake()
		}
		logger.Info("[API] Задача #%d перезапущена пользователем (режим этапа: %s)", req.ID, req.Stage)
	case "delete":
		err = s.jobRepo.DeleteJob(req.ID)
		if s.worker != nil {
			s.worker.StopJob(req.ID)
			s.worker.ClearJobLogs(req.ID)
		}
		logger.Info("[API] Задача #%d удалена пользователем", req.ID)
	default:
		writeJSONError(w, http.StatusBadRequest, "Неизвестное действие: "+req.Action)
		return
	}

	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "Ошибка выполнения действия: "+err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"ok":     true,
		"id":     req.ID,
		"action": req.Action,
	})
}

func errString(err error) string {
	if err == nil {
		return ""
	}
	return err.Error()
}

// smartSearchTracks ищет по библиотеке с учётом регистра, смешанных алфавитов («МакSим»), транслитерации,
// смены раскладки и мелких опечаток (см. internal/search/library_match.go).
func (s *AdminServer) smartSearchTracks(filter db.TrackFilter, query string, limit int) ([]db.TrackRecord, error) {
	rows, err := s.tracksRepo.ListSearchRows(filter)
	if err != nil {
		return nil, err
	}
	ids := make([]string, len(rows))
	keys := make([]search.LibraryKey, len(rows))
	for i, r := range rows {
		ids[i] = r.ID
		keys[i] = search.BuildLibraryKey(r.Artist, r.Title, r.Album, r.FilePath)
	}
	ranked := search.RankByQuery(search.PrepareLibraryQuery(query), ids, keys, limit)
	order := make([]string, len(ranked))
	for i, r := range ranked {
		order[i] = r.ID
	}
	logger.Info("[STUDIO-SEARCH] запрос %q: найдено %d из %d треков", query, len(ranked), len(rows))
	return s.tracksRepo.ListByIDs(order)
}

// SetConfidenceRepository подключает хранилище уверенности по строкам и ручных правок.
func (s *AdminServer) SetConfidenceRepository(repo *db.ConfidenceRepository) {
	s.confidence = repo
}

// SetAlignerClient подключает клиент сервиса выравнивания (nil — сервис не настроен); нужен для статуса в /health.
func (s *AdminServer) SetAlignerClient(c *aligner.Client) {
	s.alignerCli = c
}

// confidenceFor возвращает сохранённую уверенность трека в виде {lines, summary} или nil.
func (s *AdminServer) confidenceFor(trackID string) any {
	if s.confidence == nil {
		return nil
	}
	rec, err := s.confidence.Get(trackID)
	if err != nil || rec == nil {
		return nil
	}
	var lines, summary json.RawMessage = json.RawMessage(rec.LinesJSON), json.RawMessage(rec.SummaryJSON)
	return map[string]any{"lines": lines, "summary": summary, "updatedAt": rec.UpdatedAt}
}

// storeEditorFeedback сохраняет из запроса сохранения актуальную уверенность и ручные правки времени.
// Ошибки только логируются: сам .lrc уже записан, обратная связь не должна ломать сохранение.
func (s *AdminServer) storeEditorFeedback(trackID string, confidence json.RawMessage, corrections []db.Correction) {
	if s.confidence == nil {
		return
	}
	trimmedConf := strings.TrimSpace(string(confidence))
	if trimmedConf == "" || trimmedConf == "null" {
		// При ручном сохранении без массива confidence (например, из сырого редактора) сбрасываем устаревшую уверенность.
		if err := s.confidence.Delete(trackID); err != nil {
			logger.Warn("[API] Не удалось удалить устаревшую уверенность трека %s: %v", trackID, err)
		}
	} else {
		var probe []map[string]any
		if json.Unmarshal(confidence, &probe) == nil {
			summaryJSON := "{}"
			if existing, gerr := s.confidence.Get(trackID); gerr == nil && existing != nil && strings.TrimSpace(existing.SummaryJSON) != "" {
				summaryJSON = existing.SummaryJSON
			}
			if err := s.confidence.Set(trackID, string(confidence), summaryJSON); err != nil {
				logger.Warn("[API] Не удалось сохранить уверенность по строкам трека %s: %v", trackID, err)
			}
		}
	}
	if len(corrections) > 0 {
		clean := make([]db.Correction, 0, len(corrections))
		for _, c := range corrections {
			if strings.TrimSpace(c.LineText) != "" {
				clean = append(clean, c)
			}
		}
		if err := s.confidence.AddCorrections(trackID, clean); err != nil {
			logger.Warn("[API] Не удалось сохранить правки таймингов трека %s: %v", trackID, err)
		}
	}
}

// handleLyricsClearAll убирает все тексты, которые нашла или сохранила Studio: из базы, очереди и .lrc,
// записанные ею самой. Собственные .lrc пользователя и тексты из них остаются. .lrc, который после записи
// кто-то изменил, тоже остаётся, и трек с ним не очищается, чтобы база не разошлась с файлом.
func (s *AdminServer) handleLyricsClearAll(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	var request struct{}
	if err := decodeStrictAdminJSON(w, r, &request); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid request body")
		return
	}
	// Выполняющийся поиск останавливается заранее, иначе он допишет текст сразу после очистки.
	if s.jobRepo != nil && s.worker != nil {
		if jobs, err := s.jobRepo.ListView(db.JobsActive, 1, 0); err == nil && len(jobs) == 1 && jobs[0].Status == "running" {
			s.worker.StopJob(jobs[0].ID)
		}
	}
	files, err := s.tracksRepo.StudioLyricsFiles()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	var keep []string
	deleted, kept := 0, 0
	for _, f := range files {
		if s.lrcWriter == nil {
			keep = append(keep, f.TrackID)
			continue
		}
		removed, err := s.lrcWriter.DeleteIfUnchanged(f.FilePath, f.Content)
		if err != nil {
			if !errors.Is(err, lyrics.ErrLRCChanged) {
				logger.Warn("[API] .lrc трека %s не удалён: %v", f.TrackID, err)
			}
			keep = append(keep, f.TrackID)
			kept++
			continue
		}
		if removed {
			deleted++
		}
	}
	report, err := s.tracksRepo.ClearFoundLyrics(keep)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	logger.Info("[API] Очищены найденные тексты: треков %d, файлов .lrc удалено %d, оставлено %d", report.Tracks, deleted, kept)
	writeJSON(w, http.StatusOK, map[string]any{
		"status": "ok", "cleared": report, "lrcDeleted": deleted, "lrcKept": kept,
	})
}
