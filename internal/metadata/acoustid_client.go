package metadata

// Данный файл acoustid_client.go ищет записи MusicBrainz по акустическому отпечатку через AcoustID
// (https://acoustid.org/webservice). Уходят только отпечаток и длительность: ни путей, ни имён файлов,
// ни тегов. Адрес сервиса зашит, ответ ограничен по размеру и числу элементов.

import (
	"bytes"
	"compress/gzip"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net/http"
	"net/url"
	"strings"
	"time"
	"unicode/utf8"

	"github.com/F5GO/poisq/internal/httpclient"
	"github.com/F5GO/poisq/internal/keypool"
)

const (
	acoustIDOrigin      = "https://api.acoustid.org"
	acoustIDLookupPath  = "/v2/lookup"
	acoustIDMeta        = "recordings releasegroups releases tracks compress"
	acoustIDMaxResponse = 4 << 20

	// Провайдеры пула ключей: ключ приложения обязателен, пользовательский AcoustID требует с 2027 года.
	AcoustIDAppKeyProvider  = "acoustid"
	AcoustIDUserKeyProvider = "acoustid_user"

	acoustIDMaxResults       = 10
	acoustIDMaxRecordings    = 20
	acoustIDMaxReleaseGroups = 50
	acoustIDMaxReleases      = 50
	acoustIDMaxArtists       = 10
	acoustIDMaxText          = 1024
)

var (
	ErrAcoustIDNoKey           = errors.New("AcoustID application key is not configured")
	ErrAcoustIDKeyRejected     = errors.New("AcoustID rejected the application key")
	ErrAcoustIDUserKeyRejected = errors.New("AcoustID rejected the user key")
	ErrAcoustIDUserKeyRequired = errors.New("AcoustID requires a user key")
	ErrAcoustIDRateLimited     = errors.New("AcoustID rate limit reached")
	ErrAcoustIDUnavailable     = errors.New("AcoustID is unavailable")
)

// AcoustIDKeySource — часть пула ключей, нужная клиенту (keypool.Manager).
type AcoustIDKeySource interface {
	Acquire(provider string) (*keypool.LeasedKey, error)
	ReportSuccess(keyID int64)
	ReportInvalid(keyID int64, httpCode int, details string)
	ReportRateLimit429(keyID int64, details string)
}

type AcoustIDArtist struct {
	MBID       string `json:"mbid"`
	Name       string `json:"name"`
	JoinPhrase string `json:"joinPhrase,omitempty"`
}

type AcoustIDReleaseTrack struct {
	MBID             string `json:"mbid"`
	Title            string `json:"title,omitempty"`
	Position         int    `json:"position"`
	MediumPosition   int    `json:"mediumPosition"`
	MediumTrackCount int    `json:"mediumTrackCount,omitempty"`
}

type AcoustIDRelease struct {
	MBID        string                `json:"mbid"`
	Title       string                `json:"title"`
	Country     string                `json:"country,omitempty"`
	Year        int                   `json:"year,omitempty"`
	Month       int                   `json:"month,omitempty"`
	Day         int                   `json:"day,omitempty"`
	MediumCount int                   `json:"mediumCount,omitempty"`
	Track       *AcoustIDReleaseTrack `json:"track,omitempty"`
}

type AcoustIDReleaseGroup struct {
	MBID           string            `json:"mbid"`
	Title          string            `json:"title"`
	Type           string            `json:"type,omitempty"`
	SecondaryTypes []string          `json:"secondaryTypes,omitempty"`
	Artists        []AcoustIDArtist  `json:"artists,omitempty"`
	Releases       []AcoustIDRelease `json:"releases,omitempty"`
}

type AcoustIDRecording struct {
	MBID          string                 `json:"mbid"`
	Title         string                 `json:"title"`
	Duration      int                    `json:"duration,omitempty"` // секунды
	Artists       []AcoustIDArtist       `json:"artists,omitempty"`
	ReleaseGroups []AcoustIDReleaseGroup `json:"releaseGroups,omitempty"`
}

type AcoustIDResult struct {
	Score      float64             `json:"score"`
	Recordings []AcoustIDRecording `json:"recordings"`
}

// AcoustIDClient — клиент /v2/lookup.
type AcoustIDClient struct {
	rc       *httpclient.ResilientClient
	keys     AcoustIDKeySource
	endpoint string
}

// NewAcoustIDClient создаёт клиент с лимитом 1 запрос в 400 мс (AcoustID разрешает 3 в секунду).
func NewAcoustIDClient(keys AcoustIDKeySource) (*AcoustIDClient, error) {
	return newAcoustIDClient(keys, acoustIDOrigin)
}

func newAcoustIDClient(keys AcoustIDKeySource, origin string) (*AcoustIDClient, error) {
	rc := httpclient.NewResilientClient(15*time.Second, 1, 400*time.Millisecond, 3)
	if err := rc.RestrictOrigin(origin); err != nil {
		return nil, err
	}
	if err := rc.SetMaxResponseBytes(acoustIDMaxResponse); err != nil {
		return nil, err
	}
	return &AcoustIDClient{rc: rc, keys: keys, endpoint: origin + acoustIDLookupPath}, nil
}

// Lookup возвращает до десяти результатов, отсортированных AcoustID по убыванию уверенности.
func (c *AcoustIDClient) Lookup(ctx context.Context, fp AcousticFingerprint) ([]AcoustIDResult, error) {
	if c == nil || c.keys == nil {
		return nil, ErrAcoustIDNoKey
	}
	if fp.Fingerprint == "" || len(fp.Fingerprint) > fingerprintMaxBytes || !fingerprintPattern.MatchString(fp.Fingerprint) ||
		math.IsNaN(fp.Duration) || fp.Duration < fingerprintMinDuration || fp.Duration > fingerprintMaxDuration {
		return nil, fmt.Errorf("invalid fingerprint")
	}
	appKey, err := c.keys.Acquire(AcoustIDAppKeyProvider)
	if err != nil || appKey == nil {
		return nil, ErrAcoustIDNoKey
	}
	userKey, _ := c.keys.Acquire(AcoustIDUserKeyProvider) // до 2027 года необязателен

	form := url.Values{
		"duration":    {fmt.Sprint(int(math.Round(fp.Duration)))},
		"fingerprint": {fp.Fingerprint},
		"meta":        {acoustIDMeta},
		"format":      {"json"},
	}
	body, err := gzipBytes([]byte(form.Encode()))
	if err != nil {
		return nil, err
	}
	raw, status, _, err := c.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, c.endpoint, bytes.NewReader(body))
		if err != nil {
			return nil, err
		}
		req.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		req.Header.Set("Content-Encoding", "gzip")
		req.Header.Set("Accept", "application/json")
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Acoustid-App-Key", appKey.PlainKey)
		if userKey != nil {
			req.Header.Set("Acoustid-User-Key", userKey.PlainKey)
		}
		return req, nil
	})
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		if status == http.StatusTooManyRequests {
			c.keys.ReportRateLimit429(appKey.ID, "AcoustID")
			return nil, ErrAcoustIDRateLimited
		}
		return nil, ErrAcoustIDUnavailable
	}
	results, apiErr := decodeAcoustIDResponse(raw)
	if apiErr != nil {
		c.reportFailure(apiErr, status, appKey, userKey)
		return nil, apiErr.err
	}
	if status != http.StatusOK {
		return nil, ErrAcoustIDUnavailable
	}
	c.keys.ReportSuccess(appKey.ID)
	if userKey != nil {
		c.keys.ReportSuccess(userKey.ID)
	}
	return results, nil
}

func (c *AcoustIDClient) reportFailure(apiErr *acoustIDAPIError, status int, appKey, userKey *keypool.LeasedKey) {
	switch apiErr.err {
	case ErrAcoustIDKeyRejected:
		c.keys.ReportInvalid(appKey.ID, status, "AcoustID application key rejected")
	case ErrAcoustIDUserKeyRejected:
		if userKey != nil {
			c.keys.ReportInvalid(userKey.ID, status, "AcoustID user key rejected")
		}
	case ErrAcoustIDRateLimited:
		c.keys.ReportRateLimit429(appKey.ID, "AcoustID")
	}
}

type acoustIDAPIError struct {
	code int
	err  error
}

// Коды ошибок AcoustID: 3 — неверный отпечаток, 4 и 17 — неизвестное приложение, 6 — неверный
// пользовательский ключ, 14 — превышен лимит, 21 — нужен пользовательский ключ.
func acoustIDErrorFor(code int) error {
	switch code {
	case 4, 17:
		return ErrAcoustIDKeyRejected
	case 6:
		return ErrAcoustIDUserKeyRejected
	case 14:
		return ErrAcoustIDRateLimited
	case 21:
		return ErrAcoustIDUserKeyRequired
	case 3:
		return fmt.Errorf("AcoustID rejected the fingerprint")
	}
	return ErrAcoustIDUnavailable
}

type acoustIDArtistJSON struct {
	ID         string `json:"id"`
	Name       string `json:"name"`
	JoinPhrase string `json:"joinphrase"`
}

type acoustIDReleaseJSON struct {
	ID          string `json:"id"`
	Title       string `json:"title"`
	Country     string `json:"country"`
	MediumCount int    `json:"medium_count"`
	Date        struct {
		Year  int `json:"year"`
		Month int `json:"month"`
		Day   int `json:"day"`
	} `json:"date"`
	Mediums []struct {
		Position   int `json:"position"`
		TrackCount int `json:"track_count"`
		Tracks     []struct {
			ID       string `json:"id"`
			Title    string `json:"title"`
			Position int    `json:"position"`
		} `json:"tracks"`
	} `json:"mediums"`
}

type acoustIDReleaseGroupJSON struct {
	ID             string                `json:"id"`
	Title          string                `json:"title"`
	Type           string                `json:"type"`
	SecondaryTypes []string              `json:"secondarytypes"`
	Artists        []acoustIDArtistJSON  `json:"artists"`
	Releases       []acoustIDReleaseJSON `json:"releases"`
}

type acoustIDResponseJSON struct {
	Status string `json:"status"`
	Error  *struct {
		Code    int    `json:"code"`
		Message string `json:"message"`
	} `json:"error"`
	Results []struct {
		Score      float64 `json:"score"`
		Recordings []struct {
			ID            string                     `json:"id"`
			Title         string                     `json:"title"`
			Duration      float64                    `json:"duration"`
			Artists       []acoustIDArtistJSON       `json:"artists"`
			ReleaseGroups []acoustIDReleaseGroupJSON `json:"releasegroups"`
			// Без meta=releasegroups релизы приходят прямо в записи.
			Releases []acoustIDReleaseJSON `json:"releases"`
		} `json:"recordings"`
	} `json:"results"`
}

func decodeAcoustIDResponse(raw []byte) ([]AcoustIDResult, *acoustIDAPIError) {
	var parsed acoustIDResponseJSON
	if err := json.Unmarshal(raw, &parsed); err != nil {
		return nil, &acoustIDAPIError{err: ErrAcoustIDUnavailable}
	}
	if parsed.Status != "ok" {
		code := 0
		if parsed.Error != nil {
			code = parsed.Error.Code
		}
		return nil, &acoustIDAPIError{code: code, err: acoustIDErrorFor(code)}
	}
	results := make([]AcoustIDResult, 0, min(len(parsed.Results), acoustIDMaxResults))
	for _, result := range parsed.Results {
		if len(results) == acoustIDMaxResults {
			break
		}
		if math.IsNaN(result.Score) || result.Score < 0 || result.Score > 1 {
			continue
		}
		out := AcoustIDResult{Score: result.Score}
		for _, recording := range result.Recordings {
			if len(out.Recordings) == acoustIDMaxRecordings {
				break
			}
			if !validMusicBrainzID(recording.ID) {
				continue
			}
			rec := AcoustIDRecording{MBID: strings.ToLower(recording.ID), Title: cleanAcoustIDText(recording.Title), Artists: convertAcoustIDArtists(recording.Artists)}
			if recording.Duration > 0 && recording.Duration < fingerprintMaxDuration {
				rec.Duration = int(math.Round(recording.Duration))
			}
			for _, group := range recording.ReleaseGroups {
				if len(rec.ReleaseGroups) == acoustIDMaxReleaseGroups {
					break
				}
				if converted, ok := convertAcoustIDReleaseGroup(group); ok {
					rec.ReleaseGroups = append(rec.ReleaseGroups, converted)
				}
			}
			if len(rec.ReleaseGroups) == 0 && len(recording.Releases) > 0 {
				// Релизы без группы: группа неизвестна, но номер дорожки и альбом всё равно полезны.
				if converted, ok := convertAcoustIDReleaseGroup(acoustIDReleaseGroupJSON{Releases: recording.Releases}); ok && len(converted.Releases) > 0 {
					rec.ReleaseGroups = append(rec.ReleaseGroups, converted)
				}
			}
			out.Recordings = append(out.Recordings, rec)
		}
		results = append(results, out)
	}
	return results, nil
}

func convertAcoustIDReleaseGroup(group acoustIDReleaseGroupJSON) (AcoustIDReleaseGroup, bool) {
	out := AcoustIDReleaseGroup{Title: cleanAcoustIDText(group.Title), Type: cleanAcoustIDText(group.Type), Artists: convertAcoustIDArtists(group.Artists)}
	if group.ID != "" {
		if !validMusicBrainzID(group.ID) {
			return out, false
		}
		out.MBID = strings.ToLower(group.ID)
	}
	for _, kind := range group.SecondaryTypes {
		if len(out.SecondaryTypes) == 8 {
			break
		}
		if clean := cleanAcoustIDText(kind); clean != "" {
			out.SecondaryTypes = append(out.SecondaryTypes, clean)
		}
	}
	for _, release := range group.Releases {
		if len(out.Releases) == acoustIDMaxReleases {
			break
		}
		if !validMusicBrainzID(release.ID) {
			continue
		}
		rel := AcoustIDRelease{
			MBID: strings.ToLower(release.ID), Title: cleanAcoustIDText(release.Title), Country: cleanAcoustIDText(release.Country),
			MediumCount: boundedCount(release.MediumCount, 999),
		}
		if release.Date.Year > 1000 && release.Date.Year < 3000 {
			rel.Year = release.Date.Year
			if release.Date.Month >= 1 && release.Date.Month <= 12 {
				rel.Month = release.Date.Month
				if release.Date.Day >= 1 && release.Date.Day <= 31 {
					rel.Day = release.Date.Day
				}
			}
		}
		rel.Track = findAcoustIDTrack(release)
		out.Releases = append(out.Releases, rel)
	}
	return out, true
}

// findAcoustIDTrack берёт дорожку записи в релизе: AcoustID присылает в носителях только её.
func findAcoustIDTrack(release acoustIDReleaseJSON) *AcoustIDReleaseTrack {
	var found *AcoustIDReleaseTrack
	for _, medium := range release.Mediums {
		for _, track := range medium.Tracks {
			if !validMusicBrainzID(track.ID) || track.Position <= 0 || track.Position > 99999 || medium.Position <= 0 || medium.Position > 999 {
				continue
			}
			if found != nil { // запись дважды в одном релизе: позиция неоднозначна
				return nil
			}
			found = &AcoustIDReleaseTrack{
				MBID: strings.ToLower(track.ID), Title: cleanAcoustIDText(track.Title), Position: track.Position,
				MediumPosition: medium.Position, MediumTrackCount: boundedCount(medium.TrackCount, 99999),
			}
		}
	}
	return found
}

func convertAcoustIDArtists(values []acoustIDArtistJSON) []AcoustIDArtist {
	var out []AcoustIDArtist
	for _, artist := range values {
		if len(out) == acoustIDMaxArtists {
			break
		}
		name := cleanAcoustIDText(artist.Name)
		if name == "" {
			continue
		}
		item := AcoustIDArtist{Name: name, JoinPhrase: boundedText(NormalizeNFC(artist.JoinPhrase), 64)}
		if validMusicBrainzID(artist.ID) {
			item.MBID = strings.ToLower(artist.ID)
		}
		out = append(out, item)
	}
	return out
}

// AcoustIDArtistCredit склеивает участников так, как их пишет MusicBrainz: «A feat. B».
func AcoustIDArtistCredit(artists []AcoustIDArtist) string {
	var builder strings.Builder
	for index, artist := range artists {
		builder.WriteString(artist.Name)
		if index < len(artists)-1 {
			if artist.JoinPhrase != "" {
				builder.WriteString(artist.JoinPhrase)
			} else {
				builder.WriteString("; ")
			}
		}
	}
	return strings.TrimSpace(builder.String())
}

func cleanAcoustIDText(value string) string {
	value = strings.TrimSpace(NormalizeNFC(value))
	value = strings.Map(func(r rune) rune {
		if r < 0x20 || r == 0x7f {
			return -1
		}
		return r
	}, value)
	return boundedText(value, acoustIDMaxText)
}

func boundedText(value string, limit int) string {
	if len(value) <= limit {
		return value
	}
	value = value[:limit]
	for len(value) > 0 && !utf8.ValidString(value) {
		value = value[:len(value)-1]
	}
	return value
}

func boundedCount(value, limit int) int {
	if value < 0 || value > limit {
		return 0
	}
	return value
}

func gzipBytes(raw []byte) ([]byte, error) {
	var buffer bytes.Buffer
	writer := gzip.NewWriter(&buffer)
	if _, err := writer.Write(raw); err != nil {
		return nil, err
	}
	if err := writer.Close(); err != nil {
		return nil, err
	}
	return buffer.Bytes(), nil
}
