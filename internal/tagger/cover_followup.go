package tagger

// Данный файл cover_followup.go ищет обложку там, где трек окажется после распознавания:
// в его папке или, если предложен перенос, в папке альбома после переноса.

import (
	"context"
	"encoding/json"
	"path/filepath"
	"time"

	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/metadata"
)

// CoverProposer предлагает обложку для папки трека.
type CoverProposer interface {
	ProposeFolderCover(ctx context.Context, trackID string) (int, error)
}

const coverFollowupTimeout = 3 * time.Minute

// SetCoverProposer подключает поиск обложки после распознавания и переноса.
func (s *StagingService) SetCoverProposer(covers CoverProposer) {
	s.covers = covers
	s.coverSem = make(chan struct{}, 1)
}

// coverAfterTags ищет обложку после распознавания по звуку, если трек не ждёт переноса в другую папку.
func (s *StagingService) coverAfterTags(ctx context.Context, changeType, trackID string) {
	if s.covers == nil || changeType != metadata.AcousticChangeType {
		return
	}
	if s.layout != nil && s.layout.PendingMoveFor(ctx, trackID) {
		return
	}
	s.findCoverLater([]string{trackID})
}

// coverAfterMove ищет обложку для каждой папки, куда переехали треки.
func (s *StagingService) coverAfterMove(proposedJSON string) {
	if s.covers == nil {
		return
	}
	var proposal metadata.LayoutProposal
	if json.Unmarshal([]byte(proposedJSON), &proposal) != nil {
		return
	}
	seen := map[string]bool{}
	var ids []string
	for _, move := range proposal.Moves {
		dir := filepath.Dir(move.To)
		if move.TrackID != "" && !seen[dir] {
			seen[dir] = true
			ids = append(ids, move.TrackID)
		}
	}
	s.findCoverLater(ids)
}

// findCoverLater не задерживает ответ на «Применить»: поиск идёт в фоне, по одной проверке за раз.
func (s *StagingService) findCoverLater(trackIDs []string) {
	if len(trackIDs) == 0 {
		return
	}
	s.coverWG.Add(1)
	go func() {
		defer s.coverWG.Done()
		s.coverSem <- struct{}{}
		defer func() { <-s.coverSem }()
		ctx, cancel := context.WithTimeout(context.Background(), coverFollowupTimeout)
		defer cancel()
		for _, id := range trackIDs {
			n, err := s.covers.ProposeFolderCover(ctx, id)
			if err != nil {
				logger.Warn("[COVER] Обложка для папки трека %s не проверена: %v", id, err)
				continue
			}
			if n > 0 {
				logger.Info("[COVER] Предложена обложка для папки трека %s", id)
			}
		}
	}()
}

// WaitCoverFollowups дожидается фоновых поисков обложки (для тестов и остановки).
func (s *StagingService) WaitCoverFollowups() { s.coverWG.Wait() }
