package admin

// Данный файл api_sharing.go — обмен музыкой в Studio: выключатели отправки и приёма, запреты для пользователей, проверка внешнего
// адреса и «Закрыть всё». У панели нет своего входа, поэтому создать раздачу, впустить получателя или принять музыку здесь нельзя.

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"

	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/sharing"
)

type sharingStatus struct {
	Send    bool     `json:"send"`
	Blocked []string `json:"blocked"`
	Open    int      `json:"open"`
	Receive bool     `json:"receive"`
	// ReceiveBlock — почему приём нельзя включить: root, keys, ffprobe или пусто.
	ReceiveBlock string `json:"receiveBlock"`
	Imports      int    `json:"imports"`
}

// SetSharing подключает обмен музыкой.
func (s *AdminServer) SetSharing(svc *sharing.Service) { s.sharing = svc }

func (s *AdminServer) sharingReady(w http.ResponseWriter, r *http.Request, methods ...string) bool {
	if s.sharing == nil {
		writeJSONError(w, http.StatusServiceUnavailable, "обмен музыкой не подключён")
		return false
	}
	for _, m := range methods {
		if r.Method == m {
			return true
		}
	}
	writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
	return false
}

func (s *AdminServer) handleSharing(w http.ResponseWriter, r *http.Request) {
	if !s.sharingReady(w, r, http.MethodGet, http.MethodPost) {
		return
	}
	if r.Method == http.MethodPost {
		s.settingsMu.Lock()
		defer s.settingsMu.Unlock()
		var upd struct {
			Send    *bool     `json:"send"`
			Blocked *[]string `json:"blocked"`
			Receive *bool     `json:"receive"`
		}
		if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 256<<10)).Decode(&upd); err != nil {
			writeJSONError(w, http.StatusBadRequest, "invalid request body")
			return
		}
		st, err := s.sharing.Settings()
		if err != nil && (upd.Send == nil || upd.Blocked == nil) { // повреждённую настройку можно только заменить целиком
			writeJSONError(w, http.StatusInternalServerError, "не удалось прочитать настройку")
			return
		}
		if upd.Send != nil {
			st.Send = *upd.Send
		}
		if upd.Blocked != nil {
			blocked, ok := cleanUsernames(*upd.Blocked)
			if !ok {
				writeJSONError(w, http.StatusBadRequest, "некорректный список аккаунтов")
				return
			}
			st.Blocked = blocked
		}
		if upd.Receive != nil {
			if *upd.Receive && s.sharing.ReceiveBlock() != "" {
				writeJSONError(w, http.StatusBadRequest, "приём нельзя включить: сервер настроен небезопасно")
				return
			}
			st.Receive = *upd.Receive
		}
		if enabled, _, _ := s.secureTransport.State(); (upd.Send != nil && st.Send || upd.Receive != nil && st.Receive) && !enabled {
			writeJSONError(w, http.StatusBadRequest, "сначала включите защищённое подключение")
			return
		}
		if err := s.sharing.SetSettings(st); err != nil {
			writeJSONError(w, http.StatusInternalServerError, "не удалось сохранить настройку")
			return
		}
		logger.Info("[SHARE] Обмен музыкой: отправка %v, запрещена пользователям: %d, приём %v", st.Send, len(st.Blocked), st.Receive)
	}
	s.writeSharing(w, r)
}

func (s *AdminServer) writeSharing(w http.ResponseWriter, r *http.Request) {
	st, err := s.sharing.Settings()
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "не удалось прочитать настройку")
		return
	}
	open, err := s.sharing.OpenCount(r.Context())
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "не удалось прочитать раздачи")
		return
	}
	imports, err := s.sharing.ImportCount(r.Context())
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "не удалось прочитать приёмы")
		return
	}
	if st.Blocked == nil {
		st.Blocked = []string{}
	}
	writeJSON(w, http.StatusOK, sharingStatus{Send: st.Send, Blocked: st.Blocked, Open: open,
		Receive: st.Receive, ReceiveBlock: s.sharing.ReceiveBlock(), Imports: imports})
}

// handleSharingAddress: POST — проверить, что внешний адрес ведёт на этот сервер.
func (s *AdminServer) handleSharingAddress(w http.ResponseWriter, r *http.Request) {
	if !s.sharingReady(w, r, http.MethodPost) {
		return
	}
	state := "ready"
	switch err := s.sharing.Reach(r.Context(), true); {
	case errors.Is(err, sharing.ErrNoAddress):
		state = "none"
	case err != nil:
		logger.Warn("[SHARE] Внешний адрес не подтверждён: %v", err)
		state = "unreachable"
	}
	writeJSON(w, http.StatusOK, map[string]string{"address": state})
}

// handleSharingCloseAll: POST — закрыть все раздачи и остановить приём.
func (s *AdminServer) handleSharingCloseAll(w http.ResponseWriter, r *http.Request) {
	if !s.sharingReady(w, r, http.MethodPost) {
		return
	}
	n, err := s.sharing.CloseAll(context.WithoutCancel(r.Context()))
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "не удалось закрыть раздачи")
		return
	}
	imports, err := s.sharing.CancelImports(context.WithoutCancel(r.Context()))
	if err != nil {
		writeJSONError(w, http.StatusInternalServerError, "раздачи закрыты, но остановить приём не удалось")
		return
	}
	logger.Info("[SHARE] Из Studio закрыто всё: раздач %d, приёмов %d", n, imports)
	s.writeSharing(w, r)
}
