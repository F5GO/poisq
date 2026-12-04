package admin

// Данный файл api_acoustic.go — распознавание треков по звуку (Chromaprint + AcoustID) в Studio:
// состояние функции, согласие на отправку отпечатков, проверка трека и всей медиатеки.

import (
	"context"
	"errors"
	"net/http"
	"strings"

	"github.com/F5GO/poisq/internal/metadata"
	"github.com/F5GO/poisq/internal/musicmeta"
)

// SetAcousticIdentification подключает сервис распознавания по звуку.
func (s *AdminServer) SetAcousticIdentification(service *metadata.AcousticIdentificationService) {
	s.acoustic = service
}

// handleAcoustic: GET — состояние (и итог по треку при ?trackId=), PUT — включить или выключить.
func (s *AdminServer) handleAcoustic(w http.ResponseWriter, r *http.Request) {
	if s.acoustic == nil {
		writeJSONError(w, http.StatusServiceUnavailable, "acoustic identification is unavailable")
		return
	}
	switch r.Method {
	case http.MethodGet:
		response := map[string]any{"status": s.acoustic.Status(r.Context())}
		if trackID := strings.TrimSpace(r.URL.Query().Get("trackId")); trackID != "" {
			if len(trackID) > musicmeta.MaxIDBytes {
				writeJSONError(w, http.StatusBadRequest, "invalid track id")
				return
			}
			record, candidates, err := s.acoustic.TrackState(r.Context(), trackID)
			if err != nil {
				writeJSONError(w, http.StatusInternalServerError, "could not read acoustic state")
				return
			}
			response["track"], response["candidates"] = record, candidates
		}
		writeJSON(w, http.StatusOK, response)
	case http.MethodPut:
		var req struct {
			Enabled *bool `json:"enabled"`
		}
		if err := decodeJSONBody(r, &req); err != nil || req.Enabled == nil {
			writeJSONError(w, http.StatusBadRequest, "invalid settings request")
			return
		}
		if err := s.acoustic.SetEnabled(*req.Enabled); err != nil {
			writeJSONError(w, http.StatusInternalServerError, "could not save setting")
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"status": s.acoustic.Status(r.Context())})
	default:
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
	}
}

// handleAcousticIdentify распознаёт один трек по запросу пользователя и сразу возвращает итог.
func (s *AdminServer) handleAcousticIdentify(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost || s.acoustic == nil {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed or service unavailable")
		return
	}
	var req struct {
		TrackID       string `json:"trackId"`
		RecordingMBID string `json:"recordingMbid"`
	}
	if err := decodeJSONBody(r, &req); err != nil || strings.TrimSpace(req.TrackID) == "" || len(req.TrackID) > musicmeta.MaxIDBytes || len(req.RecordingMBID) > 64 {
		writeJSONError(w, http.StatusBadRequest, "invalid identify request")
		return
	}
	track, err := s.tracksRepo.GetByID(req.TrackID)
	if err != nil {
		writeJSONError(w, http.StatusNotFound, "track not found")
		return
	}
	if req.RecordingMBID != "" {
		id, err := s.acoustic.ProposeCandidate(r.Context(), *track, req.RecordingMBID)
		if err != nil {
			writeAcousticError(w, err)
			return
		}
		writeJSON(w, http.StatusOK, map[string]any{"status": "matched", "proposalId": id})
		return
	}
	outcome, err := s.acoustic.IdentifyTrack(r.Context(), *track, true)
	if err != nil {
		writeAcousticError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, outcome)
}

// writeAcousticError переводит ошибки распознавания в понятные сообщения без подробностей провайдера.
func writeAcousticError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, metadata.ErrFingerprinterUnavailable):
		writeJSONError(w, http.StatusServiceUnavailable, "В образе нет fpcalc. Обновите образ poisq.")
	case errors.Is(err, metadata.ErrAcousticDisabled):
		writeJSONError(w, http.StatusConflict, "Распознавание по звуку выключено. Включите его в настройках ключей.")
	case errors.Is(err, metadata.ErrAcoustIDNoKey):
		writeJSONError(w, http.StatusConflict, "Добавьте ключ приложения AcoustID в настройках ключей.")
	case errors.Is(err, metadata.ErrAcoustIDKeyRejected):
		writeJSONError(w, http.StatusBadGateway, "AcoustID не принял ключ приложения.")
	case errors.Is(err, metadata.ErrAcoustIDUserKeyRejected):
		writeJSONError(w, http.StatusBadGateway, "AcoustID не принял пользовательский ключ.")
	case errors.Is(err, metadata.ErrAcoustIDUserKeyRequired):
		writeJSONError(w, http.StatusConflict, "AcoustID теперь требует пользовательский ключ. Добавьте его в настройках ключей.")
	case errors.Is(err, metadata.ErrAcoustIDRateLimited):
		writeJSONError(w, http.StatusTooManyRequests, "AcoustID просит подождать. Повторите через минуту.")
	case errors.Is(err, metadata.ErrAcoustIDUnavailable), errors.Is(err, context.DeadlineExceeded):
		writeJSONError(w, http.StatusBadGateway, "AcoustID сейчас недоступен.")
	default:
		writeJSONError(w, http.StatusUnprocessableEntity, err.Error())
	}
}
