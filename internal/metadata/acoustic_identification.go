package metadata

// Данный файл acoustic_identification.go распознаёт треки без тегов по звуку: снимает отпечаток fpcalc,
// ищет запись в AcoustID и предлагает теги MusicBrainz через Staging. Файлы без подтверждения
// пользователя не меняются; надёжное совпадение — от 90%, сомнительные варианты видны в карточке трека.

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"os"
	"regexp"
	"sort"
	"strings"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/musicmeta"
	"github.com/F5GO/poisq/internal/security"
)

const (
	// acousticLookupVersion меняется вместе с правилами выбора записи и релиза: смена заново ставит
	// в очередь все треки, кроме тех, по которым пользователь уже принял решение.
	acousticLookupVersion = 1

	AcousticChangeType            = "acoustid_match"
	UnidentifiedChangeType        = db.UnidentifiedChangeType
	AcousticEnabledSettingKey     = "acoustic_identification_enabled"
	acousticProposeScore          = 0.90
	acousticCandidateScore        = 0.50
	acousticDurationToleranceSecs = 7
	acousticMaxCandidates         = 10
	acousticErrorRetry            = 6 * time.Hour
	acousticTrackTimeout          = 2 * time.Minute
)

// acousticRetrySchedule — когда перепроверять «не найдено»: база AcoustID пополняется пользователями.
var acousticRetrySchedule = []time.Duration{7 * 24 * time.Hour, 30 * 24 * time.Hour, 90 * 24 * time.Hour, 180 * 24 * time.Hour}

var ErrAcousticDisabled = errors.New("распознавание по звуку выключено в настройках")

// Navidrome подставляет такие значения вместо пустых тегов; [unknown] — служебный артист MusicBrainz.
var unknownArtistNames = map[string]bool{
	"[unknown artist]": true, "unknown artist": true, "unknown": true, "[unknown]": true, "неизвестный исполнитель": true, "<unknown>": true,
}

var unknownAlbumNames = map[string]bool{
	"[unknown album]": true, "unknown album": true, "[unknown]": true, "неизвестный альбом": true, "<unknown>": true,
}

// IsPlaceholderArtist — исполнителя нет: пусто или заглушка Navidrome.
func IsPlaceholderArtist(value string) bool {
	value = strings.ToLower(strings.TrimSpace(value))
	return value == "" || unknownArtistNames[value]
}

// IsPlaceholderAlbum — альбома нет: пусто или заглушка Navidrome.
func IsPlaceholderAlbum(value string) bool {
	value = strings.ToLower(strings.TrimSpace(value))
	return value == "" || unknownAlbumNames[value]
}

// TrackLooksUnidentified — по тегам трек не узнать: нет исполнителя или названия.
func TrackLooksUnidentified(track db.TrackRecord) bool {
	title := strings.TrimSpace(track.Title)
	return IsPlaceholderArtist(track.Artist) || title == "" || genericTrackTitle.MatchString(title)
}

var genericTrackTitle = regexp.MustCompile(`(?i)^(track|audio ?track|дорожка|трек)[\s_.-]*\d{0,3}$`)

type acoustIDLookuper interface {
	Lookup(ctx context.Context, fp AcousticFingerprint) ([]AcoustIDResult, error)
}

type acousticKeyChecker interface {
	HasKeys(provider string) bool
}

// AcousticCandidate — вариант записи, который видит пользователь в карточке трека.
type AcousticCandidate struct {
	Score         float64 `json:"score"`
	RecordingMBID string  `json:"recordingMbid"`
	Title         string  `json:"title"`
	Artist        string  `json:"artist"`
	Album         string  `json:"album,omitempty"`
	Year          int     `json:"year,omitempty"`
}

// AcousticOutcome — итог распознавания одного трека.
type AcousticOutcome struct {
	Status     string              `json:"status"` // skipped, matched, low_score, not_found
	Score      float64             `json:"score"`
	ProposalID int64               `json:"proposalId,omitempty"`
	Candidates []AcousticCandidate `json:"candidates,omitempty"`
}

// AcousticStatus — состояние функции для Studio.
type AcousticStatus struct {
	Available          bool           `json:"available"`
	Reason             string         `json:"reason,omitempty"`
	ChromaprintVersion string         `json:"chromaprintVersion,omitempty"`
	Enabled            bool           `json:"enabled"`
	HasAppKey          bool           `json:"hasAppKey"`
	HasUserKey         bool           `json:"hasUserKey"`
	Counts             map[string]int `json:"counts"`
}

type AcousticIdentificationService struct {
	guard         *security.PathGuard
	tracks        *db.TrackRepository
	metadata      *db.MetadataRepository
	repo          *db.AcousticRepository
	staging       *db.StagingRepository
	settings      *sql.DB
	fingerprinter AcousticFingerprinter
	unavailable   error
	lookup        acoustIDLookuper
	keys          acousticKeyChecker
	now           func() time.Time
}

// NewAcousticIdentificationService собирает сервис. fingerprinter может быть nil (нет fpcalc): тогда
// unavailable объясняет причину, а остальное работает как прежде.
func NewAcousticIdentificationService(
	guard *security.PathGuard, tracks *db.TrackRepository, metadataRepo *db.MetadataRepository,
	repo *db.AcousticRepository, staging *db.StagingRepository, settings *sql.DB,
	fingerprinter AcousticFingerprinter, unavailable error, lookup acoustIDLookuper, keys acousticKeyChecker,
) *AcousticIdentificationService {
	if fingerprinter == nil && unavailable == nil {
		unavailable = ErrFingerprinterUnavailable
	}
	return &AcousticIdentificationService{
		guard: guard, tracks: tracks, metadata: metadataRepo, repo: repo, staging: staging, settings: settings,
		fingerprinter: fingerprinter, unavailable: unavailable, lookup: lookup, keys: keys, now: time.Now,
	}
}

// Enabled — разрешил ли пользователь отправлять отпечатки в AcoustID (по умолчанию нет).
func (s *AcousticIdentificationService) Enabled() bool {
	if s == nil || s.settings == nil {
		return false
	}
	value, err := db.GetSetting(s.settings, AcousticEnabledSettingKey)
	return err == nil && value == "1"
}

// SetEnabled включает или выключает отправку отпечатков.
func (s *AcousticIdentificationService) SetEnabled(enabled bool) error {
	value := "0"
	if enabled {
		value = "1"
	}
	return db.SetSetting(s.settings, AcousticEnabledSettingKey, value)
}

func (s *AcousticIdentificationService) Status(ctx context.Context) AcousticStatus {
	status := AcousticStatus{Available: s.fingerprinter != nil, Enabled: s.Enabled(), Counts: map[string]int{}}
	if s.fingerprinter != nil {
		status.ChromaprintVersion = s.fingerprinter.Version()
	} else if s.unavailable != nil {
		status.Reason = "В образе нет fpcalc (chromaprint). Обновите образ poisq."
	}
	if s.keys != nil {
		status.HasAppKey = s.keys.HasKeys(AcoustIDAppKeyProvider)
		status.HasUserKey = s.keys.HasKeys(AcoustIDUserKeyProvider)
	}
	if counts, err := s.repo.Counts(ctx); err == nil {
		status.Counts = counts
	}
	return status
}

// NeedsIdentification — у трека нет исполнителя или названия, и он ещё не привязан к записи MusicBrainz.
func NeedsIdentification(track db.TrackRecord, doc musicmeta.Document) bool {
	if findExternalID(doc.ExternalIDs, musicmeta.IDMusicBrainzRecording) != "" {
		return false
	}
	return TrackLooksUnidentified(track)
}

// IdentifyTrack распознаёт один трек. force — запрос пользователя: проверяет даже трек с тегами
// и даже недавно не найденный, а прежний отказ от предложения его не скрывает.
func (s *AcousticIdentificationService) IdentifyTrack(ctx context.Context, track db.TrackRecord, force bool) (AcousticOutcome, error) {
	if s.fingerprinter == nil {
		return AcousticOutcome{}, s.unavailable
	}
	if !s.Enabled() {
		return AcousticOutcome{}, ErrAcousticDisabled
	}
	ctx, cancel := context.WithTimeout(ctx, acousticTrackTimeout)
	defer cancel()
	doc, docErr := s.metadata.GetTrackDocument(ctx, track.ID)
	if !force && (docErr != nil || !NeedsIdentification(track, doc)) {
		return AcousticOutcome{Status: "skipped"}, nil
	}
	path, err := s.guard.ValidateTarget(track.FilePath, false)
	if err != nil {
		return AcousticOutcome{}, fmt.Errorf("файл вне папки медиатеки")
	}
	if !security.IsAudioFile(path) {
		return AcousticOutcome{}, fmt.Errorf("формат файла не поддерживается")
	}
	stat, err := os.Stat(path)
	if err != nil || !stat.Mode().IsRegular() {
		return AcousticOutcome{}, fmt.Errorf("аудиофайл не найден")
	}
	file := db.FileFingerprint{Size: stat.Size(), MTimeNS: stat.ModTime().UnixNano()}

	rec, err := s.repo.Get(ctx, track.ID)
	if err != nil && !errors.Is(err, sql.ErrNoRows) {
		return AcousticOutcome{}, err
	}
	fresh := errors.Is(err, sql.ErrNoRows) || rec.File != file || rec.FingerprinterVersion != fingerprinterVersion
	if fresh {
		fp, err := s.fingerprinter.Fingerprint(ctx, path)
		if err != nil {
			return AcousticOutcome{}, err
		}
		rec = db.AcousticRecord{
			TrackID: track.ID, File: file, FingerprinterVersion: fingerprinterVersion, ChromaprintVersion: s.fingerprinter.Version(),
			DurationMillis: int64(math.Round(fp.Duration * 1000)), Fingerprint: fp.Fingerprint, LookupStatus: "pending",
		}
		if err := s.repo.PutFingerprint(ctx, rec); err != nil {
			return AcousticOutcome{}, err
		}
	} else if !force && !lookupDue(rec, s.now()) {
		return AcousticOutcome{Status: "skipped"}, nil
	}

	results, err := s.lookup.Lookup(ctx, AcousticFingerprint{Fingerprint: rec.Fingerprint, Duration: float64(rec.DurationMillis) / 1000})
	if err != nil {
		if isAcousticServiceError(err) || ctx.Err() != nil {
			return AcousticOutcome{}, err // ключ, лимит или сеть: трек не виноват, отметка не ставится
		}
		_ = s.repo.PutLookup(ctx, track.ID, db.AcousticLookup{
			Status: "error", LookupVersion: acousticLookupVersion, Attempts: rec.Attempts + 1,
			NextLookupAt: s.now().Add(acousticErrorRetry), LastError: err.Error(),
		})
		return AcousticOutcome{}, err
	}
	return s.applyResults(ctx, track, rec, results, force)
}

func (s *AcousticIdentificationService) applyResults(ctx context.Context, track db.TrackRecord, rec db.AcousticRecord, results []AcoustIDResult, force bool) (AcousticOutcome, error) {
	durationSecs := int(math.Round(float64(rec.DurationMillis) / 1000))
	candidates := acousticCandidates(results, durationSecs)
	candidatesJSON, _ := json.Marshal(candidates)
	best, recording, ok := bestAcousticRecording(results, durationSecs)
	attempts := rec.Attempts + 1
	outcome := AcousticOutcome{Candidates: candidates}
	lookup := db.AcousticLookup{LookupVersion: acousticLookupVersion, Attempts: attempts, CandidatesJSON: string(candidatesJSON)}
	switch {
	case !ok || best < acousticCandidateScore:
		outcome.Status, lookup.Status = "not_found", "not_found"
		lookup.NextLookupAt = s.now().Add(acousticRetryDelay(attempts))
		if ok {
			lookup.BestScore = best
		}
	case best < acousticProposeScore:
		outcome.Status, lookup.Status = "low_score", "low_score"
		lookup.BestScore, lookup.RecordingMBID = best, recording.MBID
		lookup.NextLookupAt = s.now().Add(acousticRetryDelay(attempts))
	default:
		outcome.Status, lookup.Status = "matched", "matched"
		lookup.BestScore, lookup.RecordingMBID = best, recording.MBID
		id, err := s.propose(ctx, track, recording, best, force)
		if err != nil && !errors.Is(err, db.ErrProposalDeclined) {
			return AcousticOutcome{}, err
		}
		outcome.ProposalID = id
		// Трек распознан: отметка «Трек не распознан» больше не нужна, её место заняло предложение тегов.
		if mark, err := s.staging.PendingByTarget(track.ID, UnidentifiedChangeType); err == nil && mark != nil {
			_ = s.staging.MarkStatus(mark.ID, "obsolete")
		}
	}
	outcome.Score = lookup.BestScore
	if err := s.repo.PutLookup(ctx, track.ID, lookup); err != nil {
		return AcousticOutcome{}, err
	}
	return outcome, nil
}

func (s *AcousticIdentificationService) propose(ctx context.Context, track db.TrackRecord, recording AcoustIDRecording, score float64, explicit bool) (int64, error) {
	var folderAlbums []string
	if folderTracks, err := s.tracks.ListByFolder(track.FolderPath); err == nil {
		for _, other := range folderTracks {
			if other.ID != track.ID {
				folderAlbums = append(folderAlbums, other.Album)
			}
		}
	}
	proposed := acousticProposal(recording, chooseAcousticRelease(recording, folderAlbums))
	proposed["reason"] = fmt.Sprintf("Распознано по звуку (AcoustID), совпадение %d%%", int(math.Round(score*100)))
	currentJSON, _ := json.Marshal(map[string]any{
		"artist": track.Artist, "album": track.Album, "albumArtist": track.AlbumArtist, "title": track.Title, "year": track.Year,
	})
	proposedJSON, _ := json.Marshal(proposed)
	return s.staging.CreateProposal(db.StagingChangeRecord{
		Explicit: explicit, Scope: "track", TargetID: track.ID, FolderPath: track.FolderPath, ChangeType: AcousticChangeType,
		Confidence: int(math.Round(score * 100)), CurrentJSON: string(currentJSON), ProposedJSON: string(proposedJSON),
	})
}

func lookupDue(rec db.AcousticRecord, now time.Time) bool {
	switch {
	case rec.LookupStatus == "pending":
		return true
	case rec.LookupVersion < acousticLookupVersion:
		return true // правила выбора изменились; принятые и отклонённые решения защищены в Staging
	case rec.LookupStatus == "matched":
		return false
	default: // not_found, low_score, error
		return !now.Before(rec.NextLookupAt)
	}
}

func acousticRetryDelay(attempts int) time.Duration {
	index := attempts - 1
	if index < 0 {
		index = 0
	}
	if index >= len(acousticRetrySchedule) {
		index = len(acousticRetrySchedule) - 1
	}
	return acousticRetrySchedule[index]
}

func isAcousticServiceError(err error) bool {
	for _, target := range []error{ErrAcoustIDNoKey, ErrAcoustIDKeyRejected, ErrAcoustIDUserKeyRejected, ErrAcoustIDUserKeyRequired, ErrAcoustIDRateLimited, ErrAcoustIDUnavailable, ErrAcousticDisabled, ErrFingerprinterUnavailable} {
		if errors.Is(err, target) {
			return true
		}
	}
	return false
}

// bestAcousticRecording берёт лучший результат и в нём запись, чья длительность ближе всего к файлу.
func bestAcousticRecording(results []AcoustIDResult, durationSecs int) (float64, AcoustIDRecording, bool) {
	for _, result := range results { // AcoustID сортирует по убыванию уверенности
		if len(result.Recordings) == 0 {
			continue
		}
		bestIndex, bestDiff := -1, math.MaxInt
		for index, recording := range result.Recordings {
			if recording.Title == "" || len(recording.Artists) == 0 {
				continue
			}
			diff := acousticDurationDiff(recording.Duration, durationSecs)
			if diff < bestDiff {
				bestIndex, bestDiff = index, diff
			}
		}
		if bestIndex < 0 {
			continue
		}
		recording := result.Recordings[bestIndex]
		if recording.Duration > 0 && bestDiff > acousticDurationToleranceSecs {
			// Отпечаток совпал, а длительность нет: вероятно, другая версия (радио-эдит, live).
			return result.Score * 0.8, recording, true
		}
		return result.Score, recording, true
	}
	return 0, AcoustIDRecording{}, false
}

func acousticDurationDiff(recordingSecs, fileSecs int) int {
	if recordingSecs <= 0 || fileSecs <= 0 {
		return acousticDurationToleranceSecs // неизвестно: не лучше и не хуже допустимого
	}
	return absInt(recordingSecs - fileSecs)
}

func acousticCandidates(results []AcoustIDResult, durationSecs int) []AcousticCandidate {
	seen := map[string]bool{}
	var out []AcousticCandidate
	for _, result := range results {
		for _, recording := range result.Recordings {
			if len(out) == acousticMaxCandidates {
				return out
			}
			if seen[recording.MBID] || recording.Title == "" {
				continue
			}
			seen[recording.MBID] = true
			candidate := AcousticCandidate{Score: result.Score, RecordingMBID: recording.MBID, Title: recording.Title, Artist: AcoustIDArtistCredit(recording.Artists)}
			if choice := chooseAcousticRelease(recording, nil); choice != nil {
				candidate.Album, candidate.Year = choice.release.Title, choice.release.Year
			}
			out = append(out, candidate)
		}
	}
	return out
}

type acousticReleaseChoice struct {
	group   AcoustIDReleaseGroup
	release AcoustIDRelease
}

// chooseAcousticRelease выбирает релиз как Picard по умолчанию: альбом соседних треков папки,
// затем студийный альбом, затем самый ранний выпуск. Сборники и концертные записи — в последнюю очередь.
func chooseAcousticRelease(recording AcoustIDRecording, folderAlbums []string) *acousticReleaseChoice {
	folder := map[string]bool{}
	for _, album := range folderAlbums {
		if key := comparableMusicTitle(album); key != "" && !IsPlaceholderAlbum(album) {
			folder[key] = true
		}
	}
	type scored struct {
		choice acousticReleaseChoice
		score  int
		date   int
	}
	var all []scored
	for _, group := range recording.ReleaseGroups {
		for _, release := range group.Releases {
			score := 0
			if folder[comparableMusicTitle(release.Title)] || folder[comparableMusicTitle(group.Title)] {
				score += 100
			}
			switch strings.ToLower(group.Type) {
			case "album":
				score += 30
			case "ep":
				score += 15
			case "single":
				score += 10
			}
			for _, secondary := range group.SecondaryTypes {
				switch strings.ToLower(secondary) {
				case "compilation", "live", "dj-mix", "mixtape/street", "remix":
					score -= 25
				}
			}
			if release.Track != nil {
				score += 10
			}
			date := release.Year*10000 + release.Month*100 + release.Day
			if release.Year == 0 {
				date = math.MaxInt32
			}
			all = append(all, scored{choice: acousticReleaseChoice{group: group, release: release}, score: score, date: date})
		}
	}
	if len(all) == 0 {
		return nil
	}
	sort.SliceStable(all, func(i, j int) bool {
		if all[i].score != all[j].score {
			return all[i].score > all[j].score
		}
		if all[i].date != all[j].date {
			return all[i].date < all[j].date
		}
		return all[i].choice.release.MBID < all[j].choice.release.MBID
	})
	return &all[0].choice
}

// acousticProposal строит предложение тегов в формате Staging (Picard-совместимые MBID).
func acousticProposal(recording AcoustIDRecording, choice *acousticReleaseChoice) map[string]any {
	artist := AcoustIDArtistCredit(recording.Artists)
	proposed := map[string]any{"artist": artist, "title": recording.Title, "recordingMbid": recording.MBID}
	if len(recording.Artists) > 0 && recording.Artists[0].MBID != "" {
		proposed["artistMbid"] = recording.Artists[0].MBID
	}
	if choice == nil {
		return proposed
	}
	release := choice.release
	album := release.Title
	if album == "" {
		album = choice.group.Title
	}
	albumArtist := AcoustIDArtistCredit(choice.group.Artists)
	if albumArtist == "" {
		albumArtist = artist
	}
	proposed["album"] = album
	proposed["albumArtist"] = albumArtist
	proposed["releaseMbid"] = release.MBID
	if choice.group.MBID != "" {
		proposed["releaseGroupMbid"] = choice.group.MBID
	}
	if release.Year > 0 {
		proposed["year"] = release.Year
		proposed["releaseDate"] = formatPartialDate(release.Year, release.Month, release.Day)
	}
	if track := release.Track; track != nil {
		proposed["trackNumber"] = track.Position
		proposed["discNumber"] = track.MediumPosition
		proposed["releaseTrackMbid"] = track.MBID
		if track.MediumTrackCount >= track.Position {
			proposed["trackTotal"] = track.MediumTrackCount
		}
		if release.MediumCount >= track.MediumPosition {
			proposed["discTotal"] = release.MediumCount
		}
	}
	return proposed
}

func formatPartialDate(year, month, day int) string {
	switch {
	case month == 0:
		return fmt.Sprintf("%04d", year)
	case day == 0:
		return fmt.Sprintf("%04d-%02d", year, month)
	}
	if _, err := time.Parse("2006-01-02", fmt.Sprintf("%04d-%02d-%02d", year, month, day)); err != nil {
		return fmt.Sprintf("%04d-%02d", year, month)
	}
	return fmt.Sprintf("%04d-%02d-%02d", year, month, day)
}

// ProposeCandidate создаёт предложение по варианту, который пользователь выбрал сам среди сомнительных.
// Отпечаток берётся сохранённый, AcoustID спрашивается заново: вариант должен быть в свежем ответе.
func (s *AcousticIdentificationService) ProposeCandidate(ctx context.Context, track db.TrackRecord, recordingMBID string) (int64, error) {
	if !s.Enabled() {
		return 0, ErrAcousticDisabled
	}
	recordingMBID = strings.ToLower(strings.TrimSpace(recordingMBID))
	if !validMusicBrainzID(recordingMBID) {
		return 0, fmt.Errorf("invalid recording id")
	}
	ctx, cancel := context.WithTimeout(ctx, acousticTrackTimeout)
	defer cancel()
	rec, err := s.repo.Get(ctx, track.ID)
	if err != nil {
		return 0, fmt.Errorf("track has no acoustic fingerprint yet")
	}
	results, err := s.lookup.Lookup(ctx, AcousticFingerprint{Fingerprint: rec.Fingerprint, Duration: float64(rec.DurationMillis) / 1000})
	if err != nil {
		return 0, err
	}
	for _, result := range results {
		for _, recording := range result.Recordings {
			if recording.MBID == recordingMBID && recording.Title != "" {
				return s.propose(ctx, track, recording, result.Score, true)
			}
		}
	}
	return 0, fmt.Errorf("variant is no longer offered by AcoustID")
}

// TrackState — сохранённый итог распознавания трека для карточки в Studio.
func (s *AcousticIdentificationService) TrackState(ctx context.Context, trackID string) (*db.AcousticRecord, []AcousticCandidate, error) {
	rec, err := s.repo.Get(ctx, trackID)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, nil, nil
	}
	if err != nil {
		return nil, nil, err
	}
	var candidates []AcousticCandidate
	_ = json.Unmarshal([]byte(rec.CandidatesJSON), &candidates)
	return &rec, candidates, nil
}
