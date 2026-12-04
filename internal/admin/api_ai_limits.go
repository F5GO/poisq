// Package admin реализует внутренний HTTP-сервер панели управления (:4535).
//
// Данный файл api_ai_limits.go сообщает Studio об исчерпанных лимитах ИИ и хранит отложенные из-за них
// папки проверки: список лежит в настройках, переживает перезапуск и дообрабатывается после восстановления.
package admin

import (
	"context"
	"encoding/json"
	"net/http"
	"slices"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/keypool"
	"github.com/F5GO/poisq/internal/logger"
)

const (
	deferredAuditKey  = "audit_deferred"
	maxDeferredAudits = 20000
	deferredAuditPoll = 30 * time.Second
	maxOverloadTries  = 20
)

type deferredAudit struct {
	Folder  string `json:"folder"`
	TrackID string `json:"trackId,omitempty"`
	Tries   int    `json:"tries,omitempty"` // сколько раз сервис был перегружен
}

// handleAILimits отдаёт действующие лимиты; перегрузка сервиса лимитом не считается и пользователя не касается.
func (s *AdminServer) handleAILimits(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodGet {
		writeJSONError(w, http.StatusMethodNotAllowed, "method not allowed")
		return
	}
	resp := map[string]any{"serverTime": time.Now().Unix()}
	if s.keyPool != nil {
		for name, lim := range map[string]*keypool.LimitError{"textUntil": s.keyPool.TextLimit(), "audioUntil": s.keyPool.AudioLimit()} {
			if lim != nil && !lim.Overloaded {
				resp[name] = lim.RetryAt.Unix()
			}
		}
	}
	if s.jobRepo != nil {
		if n, err := s.jobRepo.CountWaiting(); err == nil {
			resp["waitingJobs"] = n
		}
	}
	s.auditMu.RLock()
	resp["deferredFolders"] = len(s.auditDeferred)
	s.auditMu.RUnlock()
	writeJSON(w, http.StatusOK, resp)
}

// saveDeferred вызывается под auditMu.
func (s *AdminServer) saveDeferred() {
	if s.poisqDB == nil {
		return
	}
	data, _ := json.Marshal(s.auditDeferred)
	if err := db.SetSetting(s.poisqDB, deferredAuditKey, string(data)); err != nil {
		logger.Warn("[AUDIT] Не удалось сохранить отложенные папки: %v", err)
	}
}

func (s *AdminServer) deferAudit(item deferredAudit) {
	s.auditMu.Lock()
	defer s.auditMu.Unlock()
	if item.Folder == "" || len(s.auditDeferred) >= maxDeferredAudits || slices.ContainsFunc(s.auditDeferred, func(d deferredAudit) bool { return d.Folder == item.Folder && d.TrackID == item.TrackID }) {
		return
	}
	s.auditDeferred = append(s.auditDeferred, item)
	s.saveDeferred()
}

func (s *AdminServer) clearDeferredAudits() {
	s.auditMu.Lock()
	defer s.auditMu.Unlock()
	if len(s.auditDeferred) > 0 {
		s.auditDeferred = nil
		s.saveDeferred()
	}
}

// StartDeferredAudits восстанавливает список отложенных папок и дообрабатывает его, когда лимит ИИ возвращается.
func (s *AdminServer) StartDeferredAudits(ctx context.Context) {
	s.loadDeferredAudits()
	go func() {
		ticker := time.NewTicker(deferredAuditPoll)
		defer ticker.Stop()
		for {
			select {
			case <-ctx.Done():
				return
			case <-ticker.C:
				s.resumeDeferredAudits(ctx)
			}
		}
	}()
}

func (s *AdminServer) loadDeferredAudits() {
	if s.poisqDB == nil {
		return
	}
	raw, err := db.GetSetting(s.poisqDB, deferredAuditKey)
	if err != nil || raw == "" {
		return
	}
	var items []deferredAudit
	if json.Unmarshal([]byte(raw), &items) != nil || len(items) > maxDeferredAudits {
		return
	}
	s.auditMu.Lock()
	s.auditDeferred = items
	s.auditMu.Unlock()
}

// resumeDeferredAudits проверяет отложенные папки по одной. Папка уходит из списка только после проверки.
func (s *AdminServer) resumeDeferredAudits(ctx context.Context) {
	for {
		if s.keyPool != nil && s.keyPool.TextLimit() != nil {
			return
		}
		s.auditMu.Lock()
		if s.scanner == nil || s.auditStatus.Running || len(s.auditDeferred) == 0 {
			s.auditMu.Unlock()
			return
		}
		item := s.auditDeferred[0]
		runCtx, cancel := context.WithTimeout(ctx, 10*time.Minute)
		s.auditStatus = metadataAuditStatus{Running: true, Resumed: true, TrackID: item.TrackID, StartedAt: time.Now().Unix(), Created: s.resumedCreated()}
		s.auditCancel = cancel
		s.auditMu.Unlock()

		created, err := s.scanner.RunFolderAudit(runCtx, item.Folder, item.TrackID)
		stopped := runCtx.Err() == context.Canceled
		cancel()

		s.auditMu.Lock()
		s.auditStatus.Running = false
		s.auditStatus.Stopped = stopped
		s.auditStatus.Created += created
		s.auditStatus.FinishedAt = time.Now().Unix()
		s.auditCancel = nil
		lim := keypool.AsLimit(err)
		limited := lim != nil
		if ctx.Err() == nil {
			if i := slices.Index(s.auditDeferred, item); i >= 0 {
				s.auditDeferred = slices.Delete(s.auditDeferred, i, i+1)
				if limited {
					if lim.Overloaded {
						item.Tries++
					}
					if item.Tries < maxOverloadTries { // в конец: одна проблемная папка не задерживает остальные
						s.auditDeferred = append(s.auditDeferred, item)
					}
				}
				s.saveDeferred()
			}
		}
		s.auditMu.Unlock()
		if err != nil && !limited {
			logger.Warn("[AUDIT] Отложенная папка не проверена: %v", err)
		}
		if limited || stopped || ctx.Err() != nil {
			return
		}
	}
}

// resumedCreated продолжает счётчик найденного между отложенными папками. Вызывается под auditMu.
func (s *AdminServer) resumedCreated() int {
	if s.auditStatus.Resumed && !s.auditStatus.Stopped {
		return s.auditStatus.Created
	}
	return 0
}
