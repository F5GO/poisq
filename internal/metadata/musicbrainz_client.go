// Package metadata отвечает за аудит медиатеки, исправление битой кодировки (CP1251 -> UTF-8 NFC),
// обогащение через MusicBrainz API и поиск обложек.
//
// Данный файл musicbrainz_client.go реализует клиент к официальному API MusicBrainz (ws/2)
// со строгим соблюдением лимита 1 запрос в секунду для получения каноничных имен артистов
// (например, «Максим -> МакSим»), международных псевдонимов (Aliases), года выпуска и MBID релиза.
package metadata

import (
	"context"
	"encoding/json"
	"fmt"
	"net/http"
	"net/url"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode"

	"github.com/F5GO/poisq/internal/config"
	"github.com/F5GO/poisq/internal/httpclient"
	"github.com/F5GO/poisq/internal/musicmeta"
)

const (
	musicBrainzBaseURL   = "https://musicbrainz.org/ws/2"
	musicBrainzUserAgent = "poisq/" + config.Version + " ( https://github.com/F5GO/poisq )"
)

// MBArtistInfo содержит каноничное имя артиста, MBID и список международных алиасов.
type MBArtistInfo struct {
	ArtistMBID    string   `json:"artistMbid"`
	CanonicalName string   `json:"canonicalName"`
	SortName      string   `json:"sortName"`
	Country       string   `json:"country"`
	Aliases       []string `json:"aliases"`
	Score         int      `json:"score"`
}

// MBReleaseInfo содержит данные официального альбома/релиза из MusicBrainz.
type MBReleaseInfo struct {
	ReleaseMBID      string `json:"releaseMbid"`
	ReleaseGroupMBID string `json:"releaseGroupMbid"`
	ArtistMBID       string `json:"artistMbid"`
	CanonicalArtist  string `json:"canonicalArtist"`
	AlbumTitle       string `json:"albumTitle"`
	Year             int    `json:"year"`
	ReleaseDate      string `json:"releaseDate,omitempty"` // ГГГГ, ГГГГ-ММ или ГГГГ-ММ-ДД, как в MusicBrainz
	TrackCount       int    `json:"trackCount"`
	Score            int    `json:"score"`
}

type MBReleaseTrack struct {
	ReleaseTrackMBID string `json:"releaseTrackMbid"`
	RecordingMBID    string `json:"recordingMbid"`
	Title            string `json:"title"`
	DiscNumber       int    `json:"discNumber"`
	TrackNumber      int    `json:"trackNumber"`
	DurationMillis   int    `json:"durationMillis"`
}

type MBReleaseDetails struct {
	ReleaseMBID      string           `json:"releaseMbid"`
	ReleaseGroupMBID string           `json:"releaseGroupMbid"`
	Tracks           []MBReleaseTrack `json:"tracks"`
}

type MBTrackMatch struct {
	Track MBReleaseTrack `json:"track"`
	Score int            `json:"score"`
}

// MBReleaseGroupInfo is a canonical release-group entry belonging to one
// MusicBrainz artist. Release groups avoid counting regional editions of the
// same album as separate identity evidence.
type MBReleaseGroupInfo struct {
	ReleaseGroupMBID string `json:"releaseGroupMbid"`
	Title            string `json:"title"`
	Year             int    `json:"year"`
}

// MBRecordingInfo is a canonical recording credited to one MusicBrainz artist.
type MBRecordingInfo struct {
	RecordingMBID string `json:"recordingMbid"`
	Title         string `json:"title"`
}

type MBArtistLinks struct {
	ArtistMBID   string `json:"artistMbid"`
	WikidataID   string `json:"wikidataId"`
	WikipediaURL string `json:"wikipediaUrl"`
	// Exact catalog artist IDs from MusicBrainz URL relations. They let
	// biography sources fetch the linked artist without a name search.
	DeezerID      string `json:"deezerId,omitempty"`
	AppleMusicID  string `json:"appleMusicId,omitempty"`
	DiscogsID     string `json:"discogsId,omitempty"`
	YandexMusicID string `json:"yandexMusicId,omitempty"`
}

type mbArtistSearchResp struct {
	Artists []struct {
		ID       string `json:"id"`
		Name     string `json:"name"`
		SortName string `json:"sort-name"`
		Country  string `json:"country"`
		Score    int    `json:"score"`
		Aliases  []struct {
			Name string `json:"name"`
		} `json:"aliases"`
	} `json:"artists"`
}

type mbReleaseSearchResp struct {
	Releases []struct {
		ID           string `json:"id"`
		Title        string `json:"title"`
		Score        int    `json:"score"`
		Date         string `json:"date"`
		TrackCount   int    `json:"track-count"`
		ReleaseGroup struct {
			ID string `json:"id"`
		} `json:"release-group"`
		ArtistCredit []mbArtistCredit `json:"artist-credit"`
	} `json:"releases"`
}

type mbArtistCredit struct {
	Name       string `json:"name"`
	JoinPhrase string `json:"joinphrase"`
	Artist     struct {
		ID   string `json:"id"`
		Name string `json:"name"`
	} `json:"artist"`
}

// maxArtistCredits ограничивает число участников, которых склеивает joinArtistCredit.
const maxArtistCredits = 32

// joinArtistCredit собирает полное имя исполнителя релиза («A & B»), как его пишет MusicBrainz.
func joinArtistCredit(credits []mbArtistCredit) string {
	if len(credits) > maxArtistCredits {
		credits = credits[:maxArtistCredits]
	}
	var b strings.Builder
	for i, credit := range credits {
		name := strings.TrimSpace(credit.Artist.Name)
		if len(credits) > 1 || name == "" {
			// В составном кредите MusicBrainz name — это имя, как оно напечатано на релизе.
			if credited := strings.TrimSpace(credit.Name); credited != "" {
				name = credited
			}
		}
		if name == "" {
			continue
		}
		b.WriteString(name)
		if i < len(credits)-1 {
			b.WriteString(credit.JoinPhrase)
		}
	}
	return strings.TrimSpace(b.String())
}

type mbReleaseDetailsResp struct {
	ID           string `json:"id"`
	ReleaseGroup struct {
		ID string `json:"id"`
	} `json:"release-group"`
	Media []struct {
		Position int `json:"position"`
		Tracks   []struct {
			ID        string `json:"id"`
			Position  int    `json:"position"`
			Number    string `json:"number"`
			Title     string `json:"title"`
			Length    int    `json:"length"`
			Recording struct {
				ID    string `json:"id"`
				Title string `json:"title"`
			} `json:"recording"`
		} `json:"tracks"`
	} `json:"media"`
}

type mbReleaseGroupBrowseResp struct {
	ReleaseGroups []struct {
		ID               string `json:"id"`
		Title            string `json:"title"`
		FirstReleaseDate string `json:"first-release-date"`
	} `json:"release-groups"`
}

type mbRecordingBrowseResp struct {
	Recordings []struct {
		ID    string `json:"id"`
		Title string `json:"title"`
	} `json:"recordings"`
}

type mbArtistLinksResp struct {
	ID        string `json:"id"`
	Relations []struct {
		Type string `json:"type"`
		URL  struct {
			Resource string `json:"resource"`
		} `json:"url"`
	} `json:"relations"`
}

// MusicBrainzClient управляет запросами к MusicBrainz API с защитой от бана по IP (1 req/sec).
type MusicBrainzClient struct {
	rc      *httpclient.ResilientClient
	baseURL string

	namesMu    sync.Mutex
	namesCache map[string]mbNamesEntry
}

type mbNamesEntry struct {
	names []string
	err   error
	at    time.Time
}

// NewMusicBrainzClient создает новый экземпляр клиента MusicBrainz.
func NewMusicBrainzClient() *MusicBrainzClient {
	return &MusicBrainzClient{
		// Строго 1 параллельный запрос с интервалом 1.1 секунды согласно правилам MusicBrainz
		rc:      httpclient.NewResilientClient(12*time.Second, 1, 1100*time.Millisecond, 3),
		baseURL: musicBrainzBaseURL,
	}
}

// SearchArtists возвращает до восьми реальных кандидатов MusicBrainz для дальнейшей проверки контекстом медиатеки.
func (mb *MusicBrainzClient) SearchArtists(ctx context.Context, artistName string, limit int) ([]MBArtistInfo, error) {
	q := strings.TrimSpace(artistName)
	if q == "" {
		return nil, fmt.Errorf("пустое имя артиста")
	}
	if len(q) > 2<<10 {
		return nil, fmt.Errorf("имя артиста превышает допустимый размер")
	}
	if limit < 1 {
		limit = 3
	}
	if limit > 8 {
		limit = 8
	}

	escapedQ := escapeLuceneQuery(q)
	endpoint := fmt.Sprintf("%s/artist?query=%s&fmt=json&limit=%d",
		mb.baseURL, url.QueryEscape(fmt.Sprintf(`artist:"%s" OR alias:"%s"`, escapedQ, escapedQ)), limit)

	body, status, _, err := mb.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Accept", "application/json")
		return req, nil
	})
	if err != nil {
		if ctx.Err() != nil {
			return nil, fmt.Errorf("MusicBrainz artist search: %w", ctx.Err())
		}
		return nil, fmt.Errorf("MusicBrainz artist search failed")
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("MusicBrainz Artist HTTP %d", status)
	}

	var parsed mbArtistSearchResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("invalid MusicBrainz artist response: %w", err)
	}
	if len(parsed.Artists) > limit {
		parsed.Artists = parsed.Artists[:limit]
	}
	result := make([]MBArtistInfo, 0, len(parsed.Artists))
	for _, artist := range parsed.Artists {
		aliases := make([]string, 0, len(artist.Aliases))
		seen := map[string]bool{strings.ToLower(NormalizeNFC(artist.Name)): true}
		for _, alias := range artist.Aliases {
			cleanAlias := NormalizeNFC(strings.TrimSpace(alias.Name))
			key := strings.ToLower(cleanAlias)
			if cleanAlias != "" && !seen[key] {
				seen[key] = true
				aliases = append(aliases, cleanAlias)
			}
		}
		result = append(result, MBArtistInfo{
			ArtistMBID: artist.ID, CanonicalName: NormalizeNFC(artist.Name),
			SortName: NormalizeNFC(artist.SortName), Country: artist.Country,
			Aliases: aliases, Score: artist.Score,
		})
	}
	return result, nil
}

// BrowseArtistReleaseGroups returns canonical releases attached to an exact
// artist MBID. This is more reliable identity evidence than searching by two
// free-form strings and is bounded to keep provider latency and payloads small.
func (mb *MusicBrainzClient) BrowseArtistReleaseGroups(ctx context.Context, artistMBID string, limit int) ([]MBReleaseGroupInfo, error) {
	artistMBID = strings.TrimSpace(artistMBID)
	if !validMusicBrainzID(artistMBID) {
		return nil, fmt.Errorf("invalid MusicBrainz artist id")
	}
	if limit < 1 {
		limit = 25
	}
	if limit > 100 {
		limit = 100
	}
	endpoint := fmt.Sprintf("%s/release-group?artist=%s&release-group-status=website-default&fmt=json&limit=%d",
		mb.baseURL, url.QueryEscape(artistMBID), limit)
	body, status, _, err := mb.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Accept", "application/json")
		return req, nil
	})
	if err != nil {
		if ctx.Err() != nil {
			return nil, fmt.Errorf("MusicBrainz release-group browse: %w", ctx.Err())
		}
		return nil, fmt.Errorf("MusicBrainz release-group browse failed")
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("MusicBrainz release-group HTTP %d", status)
	}
	var parsed mbReleaseGroupBrowseResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("invalid MusicBrainz release-group response: %w", err)
	}
	if len(parsed.ReleaseGroups) > limit {
		parsed.ReleaseGroups = parsed.ReleaseGroups[:limit]
	}
	result := make([]MBReleaseGroupInfo, 0, len(parsed.ReleaseGroups))
	for _, release := range parsed.ReleaseGroups {
		title := NormalizeNFC(strings.TrimSpace(release.Title))
		if title == "" || !validMusicBrainzID(release.ID) {
			continue
		}
		year := 0
		if len(release.FirstReleaseDate) >= 4 {
			if value, err := strconv.Atoi(release.FirstReleaseDate[:4]); err == nil && value > 1900 && value < 2100 {
				year = value
			}
		}
		result = append(result, MBReleaseGroupInfo{ReleaseGroupMBID: release.ID, Title: title, Year: year})
	}
	return result, nil
}

// SearchArtistRecordings searches several local titles under one exact artist
// MBID. One bounded query avoids paging through large artist discographies.
func (mb *MusicBrainzClient) SearchArtistRecordings(ctx context.Context, artistMBID string, titles []string, limit int) ([]MBRecordingInfo, error) {
	artistMBID = strings.TrimSpace(artistMBID)
	if !validMusicBrainzID(artistMBID) {
		return nil, fmt.Errorf("invalid MusicBrainz artist id")
	}
	phrases := make([]string, 0, min(len(titles), 8))
	queryBytes := 0
	for _, title := range titles {
		clean := strings.TrimSpace(title)
		if clean == "" {
			continue
		}
		escaped := strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(clean)
		queryBytes += len(escaped)
		if queryBytes > 4<<10 {
			break
		}
		phrases = append(phrases, `recording:"`+escaped+`"`)
		if len(phrases) == 8 {
			break
		}
	}
	if len(phrases) == 0 {
		return nil, fmt.Errorf("empty MusicBrainz recording titles")
	}
	if limit < 1 {
		limit = 25
	}
	if limit > 100 {
		limit = 100
	}
	lucene := "arid:" + artistMBID + " AND (" + strings.Join(phrases, " OR ") + ")"
	endpoint := fmt.Sprintf("%s/recording?query=%s&fmt=json&limit=%d", mb.baseURL, url.QueryEscape(lucene), limit)
	body, status, _, err := mb.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Accept", "application/json")
		return req, nil
	})
	if err != nil {
		if ctx.Err() != nil {
			return nil, fmt.Errorf("MusicBrainz recording search: %w", ctx.Err())
		}
		return nil, fmt.Errorf("MusicBrainz recording search failed")
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("MusicBrainz recording HTTP %d", status)
	}
	var parsed mbRecordingBrowseResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, fmt.Errorf("invalid MusicBrainz recording response: %w", err)
	}
	if len(parsed.Recordings) > limit {
		parsed.Recordings = parsed.Recordings[:limit]
	}
	result := make([]MBRecordingInfo, 0, len(parsed.Recordings))
	for _, recording := range parsed.Recordings {
		title := NormalizeNFC(strings.TrimSpace(recording.Title))
		if title == "" || !validMusicBrainzID(recording.ID) {
			continue
		}
		result = append(result, MBRecordingInfo{RecordingMBID: recording.ID, Title: title})
	}
	return result, nil
}

// LookupArtist ищет каноничное написание имени артиста (например, "Максим" -> "МакSим") и его алиасы.
func (mb *MusicBrainzClient) LookupArtist(ctx context.Context, artistName string) (*MBArtistInfo, error) {
	artists, err := mb.SearchArtists(ctx, artistName, 3)
	if err != nil {
		return nil, err
	}
	if len(artists) == 0 || artists[0].Score < 85 {
		return nil, fmt.Errorf("артист %q не найден с высокой точностью", artistName)
	}
	artist := artists[0]
	return &artist, nil
}

// LookupArtistLinks returns only exact Wikipedia/Wikidata and catalog artist links attached to a MusicBrainz artist ID.
func (mb *MusicBrainzClient) LookupArtistLinks(ctx context.Context, artistMBID string) (*MBArtistLinks, error) {
	artistMBID = strings.TrimSpace(artistMBID)
	if !validMusicBrainzID(artistMBID) {
		return nil, fmt.Errorf("invalid MusicBrainz artist id")
	}
	endpoint := fmt.Sprintf("%s/artist/%s?inc=url-rels&fmt=json", mb.baseURL, url.PathEscape(artistMBID))
	body, status, _, err := mb.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Accept", "application/json")
		return req, nil
	})
	if err != nil {
		if ctx.Err() != nil {
			return nil, ctx.Err()
		}
		return nil, fmt.Errorf("MusicBrainz artist links request failed")
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("MusicBrainz artist links HTTP %d", status)
	}
	var parsed mbArtistLinksResp
	if err := json.Unmarshal(body, &parsed); err != nil || !strings.EqualFold(parsed.ID, artistMBID) {
		return nil, fmt.Errorf("invalid MusicBrainz artist links response")
	}
	result := &MBArtistLinks{ArtistMBID: artistMBID}
	for _, relation := range parsed.Relations {
		linked, err := url.Parse(relation.URL.Resource)
		if err != nil || linked.Scheme != "https" {
			continue
		}
		switch strings.ToLower(relation.Type) {
		case "wikidata":
			if strings.EqualFold(linked.Host, "www.wikidata.org") {
				id := strings.TrimPrefix(linked.Path, "/wiki/")
				if validWikidataID(id) {
					result.WikidataID = id
				}
			}
		case "wikipedia":
			if strings.HasSuffix(strings.ToLower(linked.Host), ".wikipedia.org") && strings.HasPrefix(linked.Path, "/wiki/") {
				result.WikipediaURL = linked.String()
			}
		default:
			assignCatalogArtistLink(result, linked)
		}
	}
	return result, nil
}

// assignCatalogArtistLink extracts a numeric artist ID from an exact catalog
// artist URL. The first link per catalog wins, matching MusicBrainz order.
func assignCatalogArtistLink(result *MBArtistLinks, linked *url.URL) {
	if linked.User != nil || linked.Port() != "" {
		return
	}
	host := strings.ToLower(linked.Hostname())
	segments := strings.Split(strings.Trim(linked.Path, "/"), "/")
	switch {
	case (host == "www.deezer.com" || host == "deezer.com") && result.DeezerID == "":
		result.DeezerID = numericSegmentAfter(segments, "artist", false)
	case (host == "music.apple.com" || host == "itunes.apple.com") && result.AppleMusicID == "":
		// Apple artist URLs end with the ID: /ru/artist/123 or /us/artist/name/123.
		if len(segments) > 0 && slicesContain(segments, "artist") {
			result.AppleMusicID = numericID(strings.TrimPrefix(segments[len(segments)-1], "id"))
		}
	case (host == "www.discogs.com" || host == "discogs.com") && result.DiscogsID == "":
		// Discogs accepts /artist/123 and /artist/123-Name.
		result.DiscogsID = numericSegmentAfter(segments, "artist", true)
	case strings.HasPrefix(host, "music.yandex.") && result.YandexMusicID == "":
		result.YandexMusicID = numericSegmentAfter(segments, "artist", false)
	}
}

func numericSegmentAfter(segments []string, marker string, allowSlugSuffix bool) string {
	for index := 0; index+1 < len(segments); index++ {
		if segments[index] != marker {
			continue
		}
		value := segments[index+1]
		if allowSlugSuffix {
			if dash := strings.IndexByte(value, '-'); dash > 0 {
				value = value[:dash]
			}
		}
		return numericID(value)
	}
	return ""
}

func numericID(value string) string {
	if value == "" || len(value) > 20 {
		return ""
	}
	for _, r := range value {
		if r < '0' || r > '9' {
			return ""
		}
	}
	return value
}

func slicesContain(values []string, target string) bool {
	for _, value := range values {
		if value == target {
			return true
		}
	}
	return false
}

func escapeLuceneQuery(s string) string {
	return strings.NewReplacer(`\`, `\\`, `"`, `\"`).Replace(s)
}

func validMusicBrainzID(value string) bool {
	if len(value) != 36 || value[8] != '-' || value[13] != '-' || value[18] != '-' || value[23] != '-' {
		return false
	}
	for index, r := range value {
		if index == 8 || index == 13 || index == 18 || index == 23 {
			continue
		}
		if (r < '0' || r > '9') && (r < 'a' || r > 'f') && (r < 'A' || r > 'F') {
			return false
		}
	}
	return true
}

func validWikidataID(value string) bool {
	if len(value) < 2 || len(value) > 32 || value[0] != 'Q' {
		return false
	}
	for _, r := range value[1:] {
		if r < '0' || r > '9' {
			return false
		}
	}
	return true
}

// LookupRelease ищет официальный релиз альбома в MusicBrainz для канонизации тегов папки.
func (mb *MusicBrainzClient) LookupRelease(ctx context.Context, artist, album string) (*MBReleaseInfo, error) {
	cleanArtist := strings.TrimSpace(artist)
	cleanAlbum := strings.TrimSpace(album)
	if cleanArtist == "" || cleanAlbum == "" {
		return nil, fmt.Errorf("необходимо указать артиста и альбом")
	}

	lucene := fmt.Sprintf(`artist:"%s" AND release:"%s"`, escapeLuceneQuery(cleanArtist), escapeLuceneQuery(cleanAlbum))
	endpoint := fmt.Sprintf("%s/release?query=%s&fmt=json&limit=5",
		mb.baseURL, url.QueryEscape(lucene))

	body, status, _, err := mb.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Accept", "application/json")
		return req, nil
	})
	if err != nil {
		return nil, err
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("MusicBrainz Release HTTP %d", status)
	}

	var parsed mbReleaseSearchResp
	if err := json.Unmarshal(body, &parsed); err != nil {
		return nil, err
	}
	if len(parsed.Releases) == 0 || parsed.Releases[0].Score < 85 {
		return nil, fmt.Errorf("релиз %q - %q не найден в MusicBrainz", artist, album)
	}

	top := parsed.Releases[0]
	canonicalArtist := cleanArtist
	artistMBID := ""
	if credit := joinArtistCredit(top.ArtistCredit); credit != "" {
		canonicalArtist = credit
		artistMBID = top.ArtistCredit[0].Artist.ID
	}

	year := 0
	releaseDate := ""
	if len(top.Date) >= 4 {
		if y, err := strconv.Atoi(top.Date[:4]); err == nil && y > 1900 && y < 2100 {
			year = y
			if _, err := musicmeta.ParsePartialDate(top.Date); err == nil {
				releaseDate = top.Date
			}
		}
	}

	return &MBReleaseInfo{
		ReleaseMBID:      top.ID,
		ReleaseGroupMBID: top.ReleaseGroup.ID,
		ArtistMBID:       artistMBID,
		CanonicalArtist:  NormalizeNFC(canonicalArtist),
		AlbumTitle:       NormalizeNFC(top.Title),
		Year:             year,
		ReleaseDate:      releaseDate,
		TrackCount:       top.TrackCount,
		Score:            top.Score,
	}, nil
}

func (mb *MusicBrainzClient) LookupReleaseDetails(ctx context.Context, releaseMBID string) (*MBReleaseDetails, error) {
	releaseMBID = strings.TrimSpace(releaseMBID)
	if !validMusicBrainzID(releaseMBID) {
		return nil, fmt.Errorf("invalid MusicBrainz release id")
	}
	endpoint := fmt.Sprintf("%s/release/%s?inc=recordings+release-groups&fmt=json", mb.baseURL, url.PathEscape(releaseMBID))
	body, status, _, err := mb.rc.DoWithRetry(ctx, func() (*http.Request, error) {
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return nil, err
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		req.Header.Set("Accept", "application/json")
		return req, nil
	})
	if err != nil {
		if ctx.Err() != nil {
			return nil, fmt.Errorf("MusicBrainz release details: %w", ctx.Err())
		}
		return nil, fmt.Errorf("MusicBrainz release details failed")
	}
	if status != http.StatusOK {
		return nil, fmt.Errorf("MusicBrainz release details HTTP %d", status)
	}
	var parsed mbReleaseDetailsResp
	if err := json.Unmarshal(body, &parsed); err != nil || !strings.EqualFold(parsed.ID, releaseMBID) {
		return nil, fmt.Errorf("invalid MusicBrainz release details response")
	}
	if len(parsed.Media) > 20 {
		return nil, fmt.Errorf("MusicBrainz release has too many media")
	}
	result := &MBReleaseDetails{ReleaseMBID: releaseMBID}
	if validMusicBrainzID(parsed.ReleaseGroup.ID) {
		result.ReleaseGroupMBID = parsed.ReleaseGroup.ID
	}
	for _, medium := range parsed.Media {
		if len(medium.Tracks) > 500 || len(result.Tracks)+len(medium.Tracks) > 500 {
			return nil, fmt.Errorf("MusicBrainz release has too many tracks")
		}
		for _, track := range medium.Tracks {
			if !validMusicBrainzID(track.ID) || !validMusicBrainzID(track.Recording.ID) {
				continue
			}
			title := NormalizeNFC(strings.TrimSpace(track.Title))
			if title == "" {
				title = NormalizeNFC(strings.TrimSpace(track.Recording.Title))
			}
			position := track.Position
			if position <= 0 {
				position, _ = strconv.Atoi(track.Number)
			}
			if title == "" || position <= 0 || position > 99999 || medium.Position <= 0 || medium.Position > 99999 || track.Length < 0 {
				continue
			}
			result.Tracks = append(result.Tracks, MBReleaseTrack{
				ReleaseTrackMBID: track.ID, RecordingMBID: track.Recording.ID, Title: title,
				DiscNumber: medium.Position, TrackNumber: position, DurationMillis: track.Length,
			})
		}
	}
	return result, nil
}

func MatchMusicBrainzTrack(title string, trackNumber, discNumber, durationSeconds int, details *MBReleaseDetails) (*MBTrackMatch, bool) {
	if details == nil || strings.TrimSpace(title) == "" || len(details.Tracks) == 0 {
		return nil, false
	}
	normalizedTitle := comparableMusicTitle(title)
	bestScore := -1
	bestIndex := -1
	tied := false
	for index, candidate := range details.Tracks {
		positionMatch := trackNumber > 0 && candidate.TrackNumber == trackNumber && (discNumber <= 0 || candidate.DiscNumber == discNumber)
		titleMatch := normalizedTitle != "" && comparableMusicTitle(candidate.Title) == normalizedTitle
		durationMatch := durationSeconds > 0 && candidate.DurationMillis > 0 && absInt(candidate.DurationMillis-durationSeconds*1000) <= 5000
		if !(positionMatch && (titleMatch || durationMatch)) && !(titleMatch && durationMatch) {
			continue
		}
		score := 0
		if positionMatch {
			score += 45
		}
		if discNumber > 0 && candidate.DiscNumber == discNumber {
			score += 10
		}
		if titleMatch {
			score += 30
		}
		if durationMatch {
			score += 15
		}
		if score > bestScore {
			bestScore, bestIndex, tied = score, index, false
		} else if score == bestScore {
			tied = true
		}
	}
	if bestIndex < 0 || tied {
		return nil, false
	}
	return &MBTrackMatch{Track: details.Tracks[bestIndex], Score: bestScore}, true
}

func comparableMusicTitle(value string) string {
	value = strings.ToLower(NormalizeNFC(strings.TrimSpace(value)))
	var builder strings.Builder
	for _, r := range value {
		if unicode.IsLetter(r) || unicode.IsNumber(r) {
			builder.WriteRune(r)
		}
	}
	return builder.String()
}

func absInt(value int) int {
	if value < 0 {
		return -value
	}
	return value
}

// ArtistNames возвращает каноничное имя артиста и его реальные алиасы из MusicBrainz
// (реализует lyrics.ArtistAliasSource). Запросы идут через общий лимитер 1 req/sec.
func (mb *MusicBrainzClient) ArtistNames(ctx context.Context, name string) ([]string, error) {
	key := strings.ToLower(strings.TrimSpace(name))
	mb.namesMu.Lock()
	if e, ok := mb.namesCache[key]; ok && time.Since(e.at) < 24*time.Hour {
		mb.namesMu.Unlock()
		return e.names, e.err
	}
	mb.namesMu.Unlock()

	info, err := mb.LookupArtist(ctx, name)
	var names []string
	if err == nil {
		names = append([]string{info.CanonicalName}, info.Aliases...)
	}
	if ctx.Err() == nil { // не кэшируем отмену по таймауту
		mb.namesMu.Lock()
		if mb.namesCache == nil {
			mb.namesCache = make(map[string]mbNamesEntry)
		}
		mb.namesCache[key] = mbNamesEntry{names: names, err: err, at: time.Now()}
		mb.namesMu.Unlock()
	}
	return names, err
}
