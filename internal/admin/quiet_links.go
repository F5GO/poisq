// Package admin реализует внутренний HTTP-сервер панели управления (:4535).
//
// Данный файл quiet_links.go применяет без карточек исправления, которые лишь дописывают в файл номера
// MusicBrainz. Так делает и MusicBrainz Picard: номера невидимы в плеере, а разбирать их вручную незачем.
package admin

import (
	"context"

	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/musicmeta"
)

// quietLinkConfidence — та же граница, что у «Надёжных» исправлений: ниже неё сопоставление сомнительно,
// и записывать номер чужого альбома молча нельзя.
const quietLinkConfidence = 90

// maxQuietLinkScan ограничивает один проход: остальное подхватит следующая проверка.
const maxQuietLinkScan = 20000

// linkOnly сообщает, что исправление меняет только внешние ID (номера MusicBrainz).
func linkOnly(changes []musicmeta.FieldChange) bool {
	if len(changes) == 0 {
		return false
	}
	for _, c := range changes {
		if c.Field != string(musicmeta.FieldExternalIDs) {
			return false
		}
	}
	return true
}

// applyQuietLinks применяет надёжные исправления «только привязка к MusicBrainz» обычной пачкой
// (с резервной копией и отменой во вкладке «Применённые»), а сомнительные снимает без вопроса.
// Возвращает, сколько исправлений ушло из списка ожидающих.
func (s *AdminServer) applyQuietLinks(ctx context.Context) int {
	if s.stagingSvc == nil {
		return 0
	}
	items, err := s.stagingRepo.List("pending", maxQuietLinkScan)
	if err != nil {
		logger.Warn("[STAGING] Привязка к MusicBrainz: не удалось прочитать исправления: %v", err)
		return 0
	}
	var apply []int64
	dropped := 0
	for _, item := range items {
		if ctx.Err() != nil {
			break
		}
		if item.ChangeType != "musicbrainz" && item.ChangeType != "artist_canonical" {
			continue
		}
		changes, err := s.stagingSvc.ProposalChanges(ctx, item)
		if err != nil || !linkOnly(changes) {
			continue
		}
		if item.Confidence >= quietLinkConfidence {
			apply = append(apply, item.ID)
		} else if s.stagingRepo.MarkStatus(item.ID, "obsolete") == nil {
			dropped++
		}
	}
	if len(apply) == 0 {
		return dropped
	}
	if !s.startStagingBatch("apply", apply, nil) {
		logger.Info("[STAGING] Привязка к MusicBrainz отложена: уже выполняется другая пачка (треков: %d)", len(apply))
		return dropped
	}
	logger.Info("[STAGING] Тихо дописываются номера MusicBrainz, треков: %d, снято сомнительных: %d", len(apply), dropped)
	return dropped + len(apply)
}

// ApplyQuietLinksAsync разбирает накопившиеся исправления «только привязка» при старте сервиса.
func (s *AdminServer) ApplyQuietLinksAsync() {
	go func() {
		defer func() {
			if p := recover(); p != nil {
				logger.Error("[STAGING] Паника при тихой привязке к MusicBrainz: %v", p)
			}
		}()
		s.applyQuietLinks(context.Background())
	}()
}
