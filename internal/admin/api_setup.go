// Package admin реализует внутренний HTTP-сервер панели управления (:4535).
//
// Данный файл api_setup.go сообщает, что уже настроено: по нему Studio показывает «Начало работы» и объясняет,
// какие возможности закрыты без ключа. Здесь же хранится пауза очереди, чтобы она переживала перезапуск.
package admin

import (
	"context"
	"net/http"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/cast"
	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/keypool"
	"github.com/F5GO/poisq/internal/logger"
)

const (
	setupSettingKey      = "setup_state" // active — показывать «Начало работы», done — скрыто
	lastAuditSettingKey  = "last_full_audit"
	queuePauseSettingKey = "queue_paused"
)

// setupServices — сервисы, ключи которых открывают возможности Studio.
var setupServices = []string{"groq", "gemini", "yandex", "tavily", "lastfm", "discogs"}

type serviceState struct {
	Configured bool  `json:"configured"`
	Working    bool  `json:"working"`
	LimitUntil int64 `json:"limitUntil,omitempty"`
}

func (s *AdminServer) handleSetup(w http.ResponseWriter, r *http.Request) {
	if s.poisqDB == nil || s.keyPool == nil {
		writeJSONError(w, http.StatusServiceUnavailable, "Studio ещё запускается")
		return
	}
	switch r.Method {
	case http.MethodGet:
	case http.MethodPost:
		var req struct {
			Show bool `json:"show"`
		}
		if err := decodeJSONBody(r, &req); err != nil {
			writeJSONError(w, http.StatusBadRequest, "invalid setup request")
			return
		}
		value := "done"
		if req.Show {
			value = "active"
		}
		if err := db.SetSetting(s.poisqDB, setupSettingKey, value); err != nil {
			writeJSONError(w, http.StatusInternalServerError, err.Error())
			return
		}
	default:
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}

	show, err := s.setupActive()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	keys, err := s.keyPool.ListKeys()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	services := make(map[string]*serviceState, len(setupServices))
	for _, name := range setupServices {
		services[name] = &serviceState{}
	}
	castToken, account := false, false
	for _, k := range keys {
		castToken = castToken || k.Provider == cast.TokenProvider
		account = account || k.Provider == navidromeAccountProvider
		if st := services[k.Provider]; st != nil {
			st.Configured = true
			st.Working = st.Working || k.Status != "invalid" && k.Status != "decrypt_error"
		}
	}
	for _, name := range []string{"groq", "gemini"} {
		if lim := s.keyPool.Limit(name, keypool.ScopeText); lim != nil && !lim.Overloaded {
			services[name].LimitUntil = lim.RetryAt.Unix()
		}
	}
	tracks, err := s.tracksRepo.CountTracks(db.TrackFilter{})
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, err.Error())
		return
	}
	lastAudit, _ := db.GetSetting(s.poisqDB, lastAuditSettingKey)
	out := map[string]any{
		"show": show, "tracks": tracks, "catalogOk": s.catalogAvailable(r.Context()), "services": services,
		"cast": castToken, "navidromeAccount": account, "aligner": s.alignerCli != nil, "audited": lastAudit != "",
		"secureEnabled": false, "devices": 0,
	}
	if s.secureTransport != nil {
		enabled, _, _ := s.secureTransport.State()
		out["secureEnabled"] = enabled
	}
	var devices int
	if err := s.poisqDB.QueryRowContext(r.Context(), "SELECT COUNT(*) FROM secure_devices").Scan(&devices); err == nil {
		out["devices"] = devices
	}
	w.Header().Set("Cache-Control", "no-store")
	writeJSON(w, http.StatusOK, out)
}

// setupActive решает один раз: новой установке «Начало работы» показывается, уже работающей — нет.
func (s *AdminServer) setupActive() (bool, error) {
	value, err := db.GetSetting(s.poisqDB, setupSettingKey)
	if err != nil {
		return false, err
	}
	if value == "" {
		var used bool
		if err := s.poisqDB.QueryRow(`SELECT EXISTS(SELECT 1 FROM api_keys) OR EXISTS(SELECT 1 FROM lyrics_jobs)
			OR EXISTS(SELECT 1 FROM staging_changes WHERE status IN ('applied', 'ignored', 'reverted'))`).Scan(&used); err != nil {
			return false, err
		}
		value = "active"
		if used {
			value = "done"
		}
		if err := db.SetSetting(s.poisqDB, setupSettingKey, value); err != nil {
			return false, err
		}
	}
	return value == "active", nil
}

// catalogAvailable проверяет, что базу Navidrome можно прочитать.
func (s *AdminServer) catalogAvailable(ctx context.Context) bool {
	if s.openNavDB == nil {
		return false
	}
	database, err := s.openNavDB()
	if err != nil || database == nil {
		return false
	}
	defer database.Close()
	ctx, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	var one int
	return database.QueryRowContext(ctx, "SELECT 1 FROM sqlite_master WHERE name = 'media_file'").Scan(&one) == nil
}

// rememberFullAudit запоминает, что медиатеку уже проверяли целиком.
func (s *AdminServer) rememberFullAudit() {
	if s.poisqDB == nil {
		return
	}
	if err := db.SetSetting(s.poisqDB, lastAuditSettingKey, time.Now().UTC().Format(time.RFC3339)); err != nil {
		logger.Warn("[AUDIT] Не удалось запомнить проверку: %v", err)
	}
}

// setQueuePaused приостанавливает очередь и запоминает это: перезапуск не должен сам продолжить то, что остановил человек.
func (s *AdminServer) setQueuePaused(paused bool) error {
	if s.poisqDB != nil {
		value := ""
		if paused {
			value = "1"
		}
		if err := db.SetSetting(s.poisqDB, queuePauseSettingKey, value); err != nil {
			return err
		}
	}
	s.worker.SetPaused(paused)
	return nil
}

// RestoreQueuePause возвращает паузу очереди после перезапуска. Вызывать до старта обработчика.
func (s *AdminServer) RestoreQueuePause() {
	if s.poisqDB == nil || s.worker == nil {
		return
	}
	value, err := db.GetSetting(s.poisqDB, queuePauseSettingKey)
	if err != nil {
		logger.Warn("[WORKER] Не удалось прочитать паузу очереди: %v", err)
		return
	}
	if strings.TrimSpace(value) == "1" {
		s.worker.SetPaused(true)
		logger.Info("[WORKER] Очередь остаётся на паузе, поставленной до перезапуска")
	}
}
