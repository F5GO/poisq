package db

// Данный файл acoustic_fingerprints.go хранит акустические отпечатки треков и ответы AcoustID:
// повторный поиск не декодирует файл заново, а «не найдено» перепроверяется по расписанию.

import (
	"context"
	"database/sql"
	"fmt"
	"math"
	"strings"
	"time"
	"unicode/utf8"
)

const (
	MaxAcousticFingerprintBytes = 16 << 10
	MaxAcousticCandidatesBytes  = 64 << 10
	maxAcousticErrorBytes       = 256
)

// AcousticRecord — отпечаток трека и итог последнего поиска в AcoustID.
type AcousticRecord struct {
	TrackID              string          `json:"trackId"`
	File                 FileFingerprint `json:"file"`
	FingerprinterVersion int             `json:"fingerprinterVersion"`
	ChromaprintVersion   string          `json:"chromaprintVersion"`
	DurationMillis       int64           `json:"durationMs"`
	Fingerprint          string          `json:"-"`
	LookupStatus         string          `json:"lookupStatus"`
	LookupVersion        int             `json:"lookupVersion"`
	BestScore            float64         `json:"bestScore"`
	RecordingMBID        string          `json:"recordingMbid,omitempty"`
	CandidatesJSON       string          `json:"-"`
	Attempts             int             `json:"attempts"`
	NextLookupAt         time.Time       `json:"nextLookupAt"`
	LastError            string          `json:"lastError,omitempty"`
	UpdatedAt            time.Time       `json:"updatedAt"`
}

// AcousticLookup — итог одного запроса к AcoustID.
type AcousticLookup struct {
	Status         string
	LookupVersion  int
	BestScore      float64
	RecordingMBID  string
	CandidatesJSON string
	Attempts       int
	NextLookupAt   time.Time
	LastError      string
}

var acousticStatuses = map[string]bool{"pending": true, "matched": true, "low_score": true, "not_found": true, "error": true}

type AcousticRepository struct{ db *sql.DB }

func NewAcousticRepository(database *sql.DB) *AcousticRepository {
	return &AcousticRepository{db: database}
}

// Get возвращает запись трека; sql.ErrNoRows — отпечаток ещё не снимался.
func (r *AcousticRepository) Get(ctx context.Context, trackID string) (AcousticRecord, error) {
	var rec AcousticRecord
	var nextAt, updatedAt int64
	err := r.db.QueryRowContext(ctx, `
		SELECT track_id,file_size,file_mtime_ns,fingerprinter_version,chromaprint_version,duration_ms,fingerprint,
		       lookup_status,lookup_version,best_score,recording_mbid,candidates_json,attempts,next_lookup_at,last_error,updated_at
		FROM acoustic_fingerprints WHERE track_id=?`, trackID).Scan(
		&rec.TrackID, &rec.File.Size, &rec.File.MTimeNS, &rec.FingerprinterVersion, &rec.ChromaprintVersion,
		&rec.DurationMillis, &rec.Fingerprint, &rec.LookupStatus, &rec.LookupVersion, &rec.BestScore,
		&rec.RecordingMBID, &rec.CandidatesJSON, &rec.Attempts, &nextAt, &rec.LastError, &updatedAt)
	if err != nil {
		return AcousticRecord{}, err
	}
	rec.NextLookupAt = time.Unix(nextAt, 0).UTC()
	rec.UpdatedAt = time.Unix(updatedAt, 0).UTC()
	return rec, nil
}

// PutFingerprint сохраняет свежий отпечаток и сбрасывает итог поиска: он относился к прежнему файлу.
func (r *AcousticRepository) PutFingerprint(ctx context.Context, rec AcousticRecord) error {
	if strings.TrimSpace(rec.TrackID) == "" || rec.File.Size < 0 || rec.FingerprinterVersion < 1 || rec.DurationMillis <= 0 ||
		rec.Fingerprint == "" || len(rec.Fingerprint) > MaxAcousticFingerprintBytes || len(rec.ChromaprintVersion) > 64 {
		return fmt.Errorf("invalid acoustic fingerprint record")
	}
	now := time.Now().UTC().Unix()
	_, err := r.db.ExecContext(ctx, `
		INSERT INTO acoustic_fingerprints(
			track_id,file_size,file_mtime_ns,fingerprinter_version,chromaprint_version,duration_ms,fingerprint,
			lookup_status,lookup_version,best_score,recording_mbid,candidates_json,attempts,next_lookup_at,last_error,updated_at
		) VALUES(?,?,?,?,?,?,?,'pending',0,0,'','[]',0,0,'',?)
		ON CONFLICT(track_id) DO UPDATE SET
			file_size=excluded.file_size,file_mtime_ns=excluded.file_mtime_ns,
			fingerprinter_version=excluded.fingerprinter_version,chromaprint_version=excluded.chromaprint_version,
			duration_ms=excluded.duration_ms,fingerprint=excluded.fingerprint,
			lookup_status='pending',lookup_version=0,best_score=0,recording_mbid='',candidates_json='[]',
			attempts=0,next_lookup_at=0,last_error='',updated_at=excluded.updated_at`,
		rec.TrackID, rec.File.Size, rec.File.MTimeNS, rec.FingerprinterVersion, rec.ChromaprintVersion,
		rec.DurationMillis, rec.Fingerprint, now)
	if err != nil {
		return fmt.Errorf("persist acoustic fingerprint: %w", err)
	}
	return nil
}

// PutLookup сохраняет итог поиска для уже снятого отпечатка.
func (r *AcousticRepository) PutLookup(ctx context.Context, trackID string, lookup AcousticLookup) error {
	if !acousticStatuses[lookup.Status] || lookup.LookupVersion < 0 || lookup.Attempts < 0 ||
		math.IsNaN(lookup.BestScore) || lookup.BestScore < 0 || lookup.BestScore > 1 ||
		len(lookup.RecordingMBID) > 64 || len(lookup.CandidatesJSON) > MaxAcousticCandidatesBytes {
		return fmt.Errorf("invalid acoustic lookup")
	}
	candidates := lookup.CandidatesJSON
	if candidates == "" {
		candidates = "[]"
	}
	var nextAt int64
	if !lookup.NextLookupAt.IsZero() {
		nextAt = lookup.NextLookupAt.UTC().Unix()
	}
	res, err := r.db.ExecContext(ctx, `
		UPDATE acoustic_fingerprints SET lookup_status=?,lookup_version=?,best_score=?,recording_mbid=?,candidates_json=?,
			attempts=?,next_lookup_at=?,last_error=?,updated_at=?
		WHERE track_id=?`,
		lookup.Status, lookup.LookupVersion, lookup.BestScore, lookup.RecordingMBID, candidates,
		lookup.Attempts, nextAt, truncateAcousticError(lookup.LastError), time.Now().UTC().Unix(), trackID)
	if err != nil {
		return fmt.Errorf("persist acoustic lookup: %w", err)
	}
	if n, _ := res.RowsAffected(); n != 1 {
		return fmt.Errorf("acoustic fingerprint not found")
	}
	return nil
}

// Counts — сколько треков в каждом состоянии, для Studio.
func (r *AcousticRepository) Counts(ctx context.Context) (map[string]int, error) {
	rows, err := r.db.QueryContext(ctx, `SELECT lookup_status, COUNT(*) FROM acoustic_fingerprints GROUP BY lookup_status`)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	counts := map[string]int{}
	for rows.Next() {
		var status string
		var count int
		if err := rows.Scan(&status, &count); err != nil {
			return nil, err
		}
		counts[status] = count
	}
	return counts, rows.Err()
}

func truncateAcousticError(message string) string {
	message = strings.TrimSpace(message)
	if len(message) <= maxAcousticErrorBytes {
		return message
	}
	message = message[:maxAcousticErrorBytes]
	for len(message) > 0 && !utf8.ValidString(message) {
		message = message[:len(message)-1]
	}
	return message
}
