// Package admin реализует внутренний HTTP-сервер панели управления (:4535),
// предоставляющий REST API и современный веб-интерфейс для управления медиатекой.
//
// Данный файл api_staging.go реализует эндпоинты Staging-экрана рефакторинга:
// просмотр предложений от MusicBrainz, Mojibake Fixer и Cover Fetcher, а также
// применение правок [Применить], отклонение [Игнорировать] и откат [Откатить (Undo)].
package admin

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"regexp"
	"strconv"
	"strings"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/metadata"
	"github.com/F5GO/poisq/internal/musicmeta"
	"github.com/F5GO/poisq/internal/tagger"
)

// stagingItem дополняет предложение тем, что нужно показать пользователю: трек и реальные изменения полей.
type stagingItem struct {
	db.StagingChangeRecord
	Changes      []musicmeta.FieldChange `json:"changes,omitempty"`
	ChangesError string                  `json:"changesError,omitempty"`
	TrackTitle   string                  `json:"trackTitle,omitempty"`
	TrackArtist  string                  `json:"trackArtist,omitempty"`
}

func (s *AdminServer) handleStagingList(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	statusFilter := r.URL.Query().Get("status")
	if statusFilter == "" {
		statusFilter = "pending"
	}

	limit := 100
	if raw := r.URL.Query().Get("limit"); raw != "" {
		if parsed, err := strconv.Atoi(raw); err == nil && parsed >= 1 && parsed <= 300 {
			limit = parsed
		}
	}
	var beforeCreatedAt, beforeID int64
	if cursor := r.URL.Query().Get("cursor"); cursor != "" {
		parts := strings.Split(cursor, ":")
		if len(parts) != 2 {
			writeJSONError(w, http.StatusBadRequest, "invalid staging cursor")
			return
		}
		beforeCreatedAt, _ = strconv.ParseInt(parts[0], 10, 64)
		beforeID, _ = strconv.ParseInt(parts[1], 10, 64)
		if beforeCreatedAt <= 0 || beforeID <= 0 {
			writeJSONError(w, http.StatusBadRequest, "invalid staging cursor")
			return
		}
	}
	filter := db.StagingFilter{Status: statusFilter, Category: r.URL.Query().Get("category"), Sure: r.URL.Query().Get("sure"), TrackID: r.URL.Query().Get("trackId")}
	if r.URL.Query().Get("group") == "1" {
		s.writeStagingGroups(w, r, filter)
		return
	}
	items, err := s.stagingRepo.ListPage(statusFilter, beforeCreatedAt, beforeID, limit)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	cleanItems := s.stagingViews(r.Context(), items)

	nextCursor := ""
	if len(items) == limit {
		last := items[len(items)-1]
		at := last.CreatedAt
		if statusFilter == "applied" {
			at = last.AppliedAt
		}
		nextCursor = fmt.Sprintf("%d:%d", at, last.ID)
	}
	batchID, batchCount, err := s.stagingRepo.LastBatch()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	seen := map[string]bool{}
	var batches []string
	for _, item := range items {
		if item.BatchID != "" && !seen[item.BatchID] {
			seen[item.BatchID] = true
			batches = append(batches, item.BatchID)
		}
	}
	batchCounts, err := s.stagingRepo.BatchCounts(batches)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"items": cleanItems, "nextCursor": nextCursor, "batches": batchCounts,
		"lastBatch": map[string]any{"id": batchID, "count": batchCount},
	})
}

const (
	stagingGroupsPage   = 20
	stagingGroupPreview = 200 // столько исправлений одного альбома показывается сразу
)

type stagingGroupView struct {
	db.StagingGroup
	Items []stagingItem `json:"items"`
}

// writeStagingGroups отдаёт страницу исправлений, сгруппированных по альбомам.
func (s *AdminServer) writeStagingGroups(w http.ResponseWriter, r *http.Request, filter db.StagingFilter) {
	var after *string
	if q := r.URL.Query(); q.Has("after") {
		value := q.Get("after")
		after = &value
	}
	if !filter.Valid() || after != nil && len(*after) > 4096 {
		writeJSONError(w, http.StatusBadRequest, "invalid staging filter")
		return
	}
	groups, err := s.stagingRepo.ListGroups(filter, after, stagingGroupsPage)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	views := make([]stagingGroupView, 0, len(groups))
	for _, group := range groups {
		f := filter
		f.Folder = &group.Folder
		items, err := s.stagingRepo.ListFiltered(f, stagingGroupPreview)
		if err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		view := stagingGroupView{StagingGroup: group, Items: s.stagingViews(r.Context(), items)}
		view.Total -= len(items) - len(view.Items) // устаревшие сняты при показе
		if view.Total > 0 {
			views = append(views, view)
		}
	}
	next := ""
	if len(groups) == stagingGroupsPage {
		next = groups[len(groups)-1].Folder
	}
	counts, err := s.stagingRepo.Counts(filter)
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"groups": views, "next": next, "counts": counts})
}

// stagingViews дополняет предложения реальными изменениями и названиями треков. Предложения проверки, которым менять
// уже нечего, снимаются и в список не попадают.
func (s *AdminServer) stagingViews(ctx context.Context, items []db.StagingChangeRecord) []stagingItem {
	// Для предложений по обложкам:
	// 1. Проверяем актуальное состояние папки на диске (надежный поиск с нормализацией дефисов и родительских папок).
	// 2. Очищаем от старых караоке/трибьют обложек, заменяя их на подлинные релизы исполнителя.
	cleanItems := make([]stagingItem, 0, len(items))
	for _, item := range items {
		if item.Status == "pending" && item.ChangeType == "cover" && item.FolderPath != "" {
			// 1. Проверка локальной обложки на диске (или встроенной в теги аудиофайла)
			var cur map[string]any
			if err := json.Unmarshal([]byte(item.CurrentJSON), &cur); err == nil {
				hasCov, _ := cur["hasCover"].(bool)
				existingFile, _ := cur["existingFile"].(string)
				root := ""
				if s.guard != nil {
					root = s.guard.Root()
				}
				if !hasCov || existingFile == "" {
					if foundFile := metadata.FindCoverAnywhere(root, item.FolderPath); foundFile != "" {
						cur["hasCover"] = true
						cur["existingFile"] = foundFile
						dim := metadata.DetectImageDimensions(foundFile)
						cur["width"] = dim.Width
						cur["height"] = dim.Height
						if updatedBytes, err := json.Marshal(cur); err == nil {
							item.CurrentJSON = string(updatedBytes)
							_ = s.stagingRepo.UpdateCurrentJSON(item.ID, string(updatedBytes))
						}
					} else {
						targetDir := metadata.ResolveFuzzyDirectory(root, item.FolderPath)
						if targetDir == "" {
							targetDir = item.FolderPath
						}
						if imgBytes, _ := metadata.ExtractCoverFromAudioOrDir(targetDir); len(imgBytes) > 0 {
							cur["hasCover"] = true
							cur["existingFile"] = targetDir
							if updatedBytes, err := json.Marshal(cur); err == nil {
								item.CurrentJSON = string(updatedBytes)
								_ = s.stagingRepo.UpdateCurrentJSON(item.ID, string(updatedBytes))
							}
						}
					}
				}
			}

			// 2. Проверка предлагаемой обложки на караоке / трибьюты
			var prop map[string]any
			if err := json.Unmarshal([]byte(item.ProposedJSON), &prop); err == nil {
				propURL, _ := prop["coverUrl"].(string)
				propArtist, _ := prop["artist"].(string)
				propAlbum, _ := prop["album"].(string)

				isDisallowed := metadata.IsDisallowedCoverRelease(propArtist, propAlbum, propArtist, propAlbum)
				if !isDisallowed {
					lowerURL := strings.ToLower(propURL)
					for _, kw := range metadata.DisallowedCoverKeywords {
						if strings.Contains(lowerURL, kw) {
							isDisallowed = true
							break
						}
					}
				}

				if isDisallowed || propURL == "" {
					// Ищем подлинные варианты через CoverFetcher
					fetcher := metadata.NewCoverFetcher(s.guard)
					cands := fetcher.FindCoverCandidates(ctx, "", propArtist, propAlbum, 8)
					if len(cands) > 0 {
						best := cands[0]
						var alts []*metadata.CoverCandidate
						if len(cands) > 1 {
							alts = cands[1:]
						}
						prop["coverUrl"] = best.URL
						prop["source"] = best.Source
						prop["width"] = best.Width
						prop["height"] = best.Height
						prop["alternatives"] = alts
						prop["reason"] = "Обложка высокого разрешения (" + best.Source + ")"
						if upBytes, err := json.Marshal(prop); err == nil {
							item.ProposedJSON = string(upBytes)
							_ = s.stagingRepo.UpdateProposedJSON(item.ID, string(upBytes))
						}
					} else {
						// Если подлинных обложек нет, исключаем это некорректное предложение
						_ = s.stagingRepo.MarkStatus(item.ID, "ignored")
						continue
					}
				}
			}
		}
		view := stagingItem{StagingChangeRecord: item}
		if s.stagingSvc != nil {
			changes, err := s.stagingSvc.ProposalChanges(ctx, item)
			if err != nil {
				view.ChangesError = "не удалось сравнить теги: " + err.Error()
			}
			view.Changes = changes
			if err == nil && len(changes) == 0 && item.Status == "pending" && db.ChangesTags(item.ChangeType) {
				if err := s.stagingRepo.MarkStatus(item.ID, "obsolete"); err == nil {
					continue
				}
			}
		}
		if track, err := s.tracksRepo.GetByID(item.TargetID); item.Scope == "track" && err == nil {
			view.TrackTitle, view.TrackArtist = track.Title, track.Artist
		}
		cleanItems = append(cleanItems, view)
	}
	return cleanItems
}

func (s *AdminServer) handleStagingApply(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		ID       int64   `json:"id"`
		IDs      []int64 `json:"ids"`
		CoverURL string  `json:"coverUrl,omitempty"`
		// BatchID объединяет изменения, применённые одним действием, чтобы отменить их вместе.
		BatchID string `json:"batchId,omitempty"`
	}
	if err := decodeJSONBody(r, &req); err != nil {
		writeJSONError(w, http.StatusBadRequest, "invalid request body")
		return
	}
	if req.BatchID != "" && !batchIDPattern.MatchString(req.BatchID) {
		writeJSONError(w, http.StatusBadRequest, "invalid batch id")
		return
	}

	targets := req.IDs
	if req.ID > 0 {
		targets = append(targets, req.ID)
	}
	if len(targets) == 0 || len(targets) > maxStagingTargets {
		writeJSONError(w, http.StatusBadRequest, "укажите от 1 до 500 предложений")
		return
	}
	if req.CoverURL != "" && len(targets) > 1 {
		writeJSONError(w, http.StatusBadRequest, "свою обложку можно выбрать только для одного предложения")
		return
	}

	// Запись в файл доводится до конца, даже если пользователь закрыл страницу.
	ctx := context.WithoutCancel(r.Context())
	applied := 0
	failed := make([]stagingFailure, 0)
	for _, id := range targets {
		err := s.stagingSvc.ApplyProposalWithCustomCover(ctx, id, req.CoverURL)
		if err != nil {
			failed = append(failed, stagingFailure{ID: id, Error: err.Error()})
		} else {
			applied++
		}
		if req.BatchID != "" { // ошибка после записи файла тоже оставляет изменение применённым
			if err := s.stagingRepo.SetBatch(id, req.BatchID); err != nil {
				logger.Warn("[STAGING] Не удалось отметить пачку для предложения #%d: %v", id, err)
			}
		}
	}
	writeStagingResult(w, "applied", applied, failed)
}

const maxStagingTargets = 500

var batchIDPattern = regexp.MustCompile(`^[0-9a-f]{32}$`)

type stagingFailure struct {
	ID    int64  `json:"id"`
	Name  string `json:"name,omitempty"`
	Error string `json:"error"`
}

// writeStagingResult отвечает ошибкой, только если не удалось ничего; частичные ошибки перечисляются в failed.
func writeStagingResult(w http.ResponseWriter, key string, done int, failed []stagingFailure) {
	if done == 0 && len(failed) > 0 {
		writeJSONError(w, http.StatusBadRequest, failed[0].Error)
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"status": "ok", key: done, "failed": failed})
}

// handleStagingRestore возвращает отклонённое предложение в ожидающие.
func (s *AdminServer) handleStagingRestore(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	var req struct {
		ID int64 `json:"id"`
	}
	if err := decodeJSONBody(r, &req); err != nil || req.ID <= 0 {
		writeJSONError(w, http.StatusBadRequest, "invalid proposal id")
		return
	}
	if err := s.stagingRepo.Restore(req.ID); err != nil {
		writeJSONError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"status": "pending"})
}

func (s *AdminServer) handleStagingIgnore(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		ID int64 `json:"id"`
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.ID <= 0 {
		writeJSONError(w, http.StatusBadRequest, "invalid proposal id")
		return
	}

	if err := s.stagingSvc.IgnoreProposal(req.ID); err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{"status": "ignored"})
}

func (s *AdminServer) handleStagingUndo(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	var req struct {
		ID      int64  `json:"id"`
		BatchID string `json:"batchId"`
	}
	if err := decodeJSONBody(r, &req); err != nil || (req.ID <= 0 && !batchIDPattern.MatchString(req.BatchID)) {
		writeJSONError(w, http.StatusBadRequest, "invalid proposal id")
		return
	}
	ctx := context.WithoutCancel(r.Context())
	ids := []int64{req.ID}
	if req.BatchID != "" {
		var err error
		if ids, err = s.stagingRepo.BatchIDs(req.BatchID); err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
		if len(ids) == 0 {
			writeJSONError(w, http.StatusBadRequest, "в этой группе нет применённых изменений")
			return
		}
	}

	reverted := 0
	failed := make([]stagingFailure, 0)
	for _, id := range ids {
		if err := s.stagingSvc.UndoProposal(ctx, id); err != nil {
			failed = append(failed, stagingFailure{ID: id, Error: err.Error()})
		} else {
			reverted++
		}
	}
	writeStagingResult(w, "reverted", reverted, failed)
}

// handleStagingClearCovers сбрасывает все незавершенные предложения обложек в Staging,
// позволяя запустить повторный аудит обложек с чистого листа.
func (s *AdminServer) handleStagingClearCovers(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	deleted, err := s.stagingRepo.ClearPendingCoverProposals()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"status":  "cleared",
		"deleted": deleted,
		"message": "Очередь предложений обложек успешно очищена",
	})
}

// handleStagingClearAll полностью очищает очередь pending-предложений в Staging.
func (s *AdminServer) handleStagingClearAll(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	deleted, err := s.stagingRepo.ClearAllPending()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"status":  "cleared",
		"deleted": deleted,
		"message": "Вся очередь Staging очищена",
	})
}

func (s *AdminServer) handleTrackTags(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	var req struct {
		TrackID string `json:"trackId"`
		tagger.CanonicalTagSet
	}
	if err := json.NewDecoder(r.Body).Decode(&req); err != nil || req.TrackID == "" {
		writeJSONError(w, http.StatusBadRequest, "invalid request body")
		return
	}
	if req.Year < 0 || req.Year > 9999 {
		writeJSONError(w, http.StatusBadRequest, "некорректный год")
		return
	}
	id, err := s.stagingSvc.ApplyManualEdit(r.Context(), req.TrackID, req.CanonicalTagSet)
	if err != nil {
		writeJSONError(w, http.StatusBadRequest, err.Error())
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{"status": "ok", "stagingId": id})
}
