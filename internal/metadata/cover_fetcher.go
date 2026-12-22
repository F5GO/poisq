// Package metadata отвечает за аудит медиатеки, исправление битой кодировки (CP1251 -> UTF-8 NFC),
// обогащение через MusicBrainz API и поиск обложек.
//
// Данный файл cover_fetcher.go проверяет качество локальных обложек в папках альбомов (от 500x500 px),
// запрашивает обложки высокого разрешения из Cover Art Archive с фоллбэком на iTunes Search API
// (чистые 3000x3000 jpg без авторизации) и выполняет атомарное сохранение cover.jpg.
package metadata

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"image"
	_ "image/jpeg"
	_ "image/png"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strings"
	"syscall"
	"time"

	"github.com/F5GO/poisq/internal/security"
)

const maxCoverDownloadBytes = 15 * 1024 * 1024 // 15 МБ максимум на обложку 3000x3000

var standardCoverFilenames = []string{
	"cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
	"folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
	"front.jpg", "front.png", "front.webp",
}

// CoverCandidate описывает найденную в сети обложку высокого разрешения.
type CoverCandidate struct {
	URL          string            `json:"url"`
	Source       string            `json:"source"` // "coverartarchive" или "itunes"
	Width        int               `json:"width"`
	Height       int               `json:"height"`
	Title        string            `json:"title,omitempty"`
	Artist       string            `json:"artist,omitempty"`
	Score        int               `json:"score,omitempty"`
	Alternatives []*CoverCandidate `json:"alternatives,omitempty"`
}

type itunesSearchResp struct {
	ResultCount int `json:"resultCount"`
	Results     []struct {
		ArtistName     string `json:"artistName"`
		CollectionName string `json:"collectionName"`
		ArtworkURL100  string `json:"artworkUrl100"`
	} `json:"results"`
}

// CoverFetcher управляет проверкой локальных обложек и поиском качественных обложек в сети.
type CoverFetcher struct {
	guard  *security.PathGuard
	client *http.Client
}

// NewCoverFetcher создает новый экземпляр поисковика и валидатора обложек.
func NewCoverFetcher(guard *security.PathGuard) *CoverFetcher {
	return &CoverFetcher{
		guard: guard,
		client: &http.Client{
			Timeout:   15 * time.Second,
			Transport: publicOnlyTransport(),
			CheckRedirect: func(req *http.Request, via []*http.Request) error {
				if len(via) >= 5 {
					return errors.New("слишком много перенаправлений при скачивании обложки")
				}
				return validatePublicCoverURL(req.URL.String())
			},
		},
	}
}

// InspectFolderCover проверяет наличие в папке качественной обложки.
// Поддерживает регистронезависимый поиск (Cover.JPG, Folder.png, album.jpg и др.).
// Если в папке уже есть обложка размером >= 500x500, сервис ее не трогает.
func (cf *CoverFetcher) InspectFolderCover(folderPath string) (hasCover bool, width int, height int, existingFile string) {
	if cf == nil {
		return false, 0, 0, ""
	}
	root := ""
	if cf.guard != nil {
		root = cf.guard.Root()
	}

	safeFolder := folderPath
	if cf.guard != nil {
		if s, err := cf.guard.ValidateTarget(folderPath, false); err == nil {
			safeFolder = s
		}
	}

	foundPath := FindCoverAnywhere(root, safeFolder)
	if foundPath == "" && safeFolder != folderPath {
		foundPath = FindCoverAnywhere(root, folderPath)
	}
	// Поиск перебирает похожие пути: найденное вне медиатеки не читаем.
	if foundPath != "" && cf.guard != nil {
		if _, err := cf.guard.ValidateTarget(foundPath, false); err != nil {
			foundPath = ""
		}
	}
	if foundPath == "" {
		// Проверяем наличие встроенной обложки внутри аудиофайлов этой папки
		targetDir := ResolveFuzzyDirectory(root, safeFolder)
		if targetDir == "" {
			targetDir = safeFolder
		}
		if cf.guard != nil {
			if _, err := cf.guard.ValidateTarget(targetDir, false); err != nil {
				return false, 0, 0, ""
			}
		}
		if imgBytes, _ := ExtractCoverFromAudioOrDir(targetDir); len(imgBytes) > 0 {
			cfg, _, err := image.DecodeConfig(bytes.NewReader(imgBytes))
			if err == nil && cfg.Width > 0 && cfg.Height > 0 {
				return true, cfg.Width, cfg.Height, targetDir
			}
			return true, 600, 600, targetDir
		}
		return false, 0, 0, ""
	}

	meta := DetectImageDimensions(foundPath)
	if meta.Valid && meta.Width > 0 && meta.Height > 0 {
		return true, meta.Width, meta.Height, foundPath
	}

	// Файл обложки физически существует на диске (например, специфический JPEG или WebP),
	// поэтому сервис фиксирует его наличие, даже если точные размеры не декодированы Go.
	return true, 0, 0, foundPath
}

// FindHighResCover ищет лучшую обложку высокого разрешения и прикрепляет альтернативные варианты.
func (cf *CoverFetcher) FindHighResCover(ctx context.Context, releaseMBID, releaseGroupMBID, artist, album string) (*CoverCandidate, error) {
	candidates := cf.FindCoverCandidates(ctx, releaseMBID, artist, album, 8)
	// У конкретного издания обложки в Cover Art Archive может не быть, а у группы релизов она есть.
	if len(candidates) == 0 || candidates[0].Source != "coverartarchive" {
		if group := cf.caaCandidate(ctx, "release-group", releaseGroupMBID, artist, album); group != nil {
			candidates = append([]*CoverCandidate{group}, candidates...)
		}
	}
	if len(candidates) == 0 {
		return nil, fmt.Errorf("достоверная обложка для %q - %q не найдена", artist, album)
	}

	best := candidates[0]
	if len(candidates) > 1 {
		best.Alternatives = candidates[1:]
	}
	return best, nil
}

var mbidPattern = regexp.MustCompile(`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`)

// caaCandidate проверяет, есть ли в Cover Art Archive обложка релиза или группы релизов.
// ID берётся из тегов файла, поэтому в URL попадает только корректный MBID.
func (cf *CoverFetcher) caaCandidate(ctx context.Context, kind, mbid, artist, album string) *CoverCandidate {
	mbid = strings.TrimSpace(mbid)
	if !mbidPattern.MatchString(mbid) {
		return nil
	}
	caaURL := "https://coverartarchive.org/" + kind + "/" + strings.ToLower(mbid) + "/front-1200"
	req, err := http.NewRequestWithContext(ctx, http.MethodHead, caaURL, nil)
	if err != nil {
		return nil
	}
	req.Header.Set("User-Agent", musicBrainzUserAgent)
	resp, err := cf.client.Do(req)
	if err != nil {
		return nil
	}
	_ = resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil
	}
	return &CoverCandidate{URL: caaURL, Source: "coverartarchive", Width: 1200, Height: 1200, Title: album, Artist: artist, Score: 95}
}

// FindCoverCandidates выполняет поиск всех доступных вариантов обложки из Cover Art Archive и iTunes
// со строгой фильтрацией караоке/трибьютов и ранжированием по релевантности.
func (cf *CoverFetcher) FindCoverCandidates(ctx context.Context, releaseMBID, artist, album string, limit int) []*CoverCandidate {
	if limit <= 0 {
		limit = 8
	}

	var candidates []*CoverCandidate
	seenURLs := make(map[string]bool)

	// 1. Попытка через Cover Art Archive (по Release MBID)
	if cand := cf.caaCandidate(ctx, "release", releaseMBID, artist, album); cand != nil {
		seenURLs[cand.URL] = true
		candidates = append(candidates, cand)
	}

	// 2. Многоуровневый поиск в iTunes Search API (альбомы, треки/синглы и дискография артиста)
	cleanAlbum := CleanTargetAlbum(artist, album)

	type itunesQuery struct {
		term   string
		entity string
	}

	queries := []itunesQuery{}
	if strings.TrimSpace(artist) != "" && strings.TrimSpace(cleanAlbum) != "" {
		queries = append(queries,
			itunesQuery{term: artist + " " + cleanAlbum, entity: "album"},
			itunesQuery{term: artist + " " + cleanAlbum, entity: "song"},
		)
	}
	if strings.TrimSpace(artist) != "" {
		queries = append(queries, itunesQuery{term: artist, entity: "album"})
	}

	for _, q := range queries {
		if len(candidates) >= limit*2 {
			break
		}
		itunesURL := fmt.Sprintf("https://itunes.apple.com/search?term=%s&entity=%s&limit=15", url.QueryEscape(q.term), q.entity)
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, itunesURL, nil)
		if err != nil {
			continue
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)

		resp, err := cf.client.Do(req)
		if err != nil {
			continue
		}

		if resp.StatusCode == http.StatusOK {
			var parsed itunesSearchResp
			if err := json.NewDecoder(io.LimitReader(resp.Body, 2*1024*1024)).Decode(&parsed); err == nil {
				for _, item := range parsed.Results {
					if item.ArtworkURL100 == "" {
						continue
					}
					valid, score := ScoreCoverCandidate(item.ArtistName, item.CollectionName, artist, album)
					if !valid {
						continue
					}

					highResURL := strings.ReplaceAll(item.ArtworkURL100, "100x100bb", "3000x3000bb")
					if seenURLs[highResURL] {
						continue
					}
					seenURLs[highResURL] = true

					candidates = append(candidates, &CoverCandidate{
						URL:    highResURL,
						Source: "itunes",
						Width:  3000,
						Height: 3000,
						Title:  item.CollectionName,
						Artist: item.ArtistName,
						Score:  score,
					})
				}
			}
		}
		_ = resp.Body.Close()
	}

	// 3. Deezer: бесплатный API без ключа, в нём заметно больше русской и независимой музыки, чем в iTunes.
	if len(candidates) < limit*2 {
		candidates = append(candidates, cf.deezerCandidates(ctx, artist, album, seenURLs)...)
	}

	// Сортируем кандидатов по убыванию оценки соответствия
	sort.SliceStable(candidates, func(i, j int) bool {
		return candidates[i].Score > candidates[j].Score
	})

	if len(candidates) > limit {
		candidates = candidates[:limit]
	}

	return candidates
}

// DownloadAndSaveAtomically скачивает обложку по URL, проверяет через image.DecodeConfig или
// DetectImageDimensions, что это реальное изображение, и атомарно записывает cover.jpg в папку альбома.
// Если folderPath расходится с реальной структурой каталогов (например, префикс Music/, суффикс « — копия»),
// путь автоматически резолвится к физическому каталогу на диске через ResolveFuzzyDirectory.
func (cf *CoverFetcher) DownloadAndSaveAtomically(ctx context.Context, folderPath string, imageURL string) (int, int, error) {
	return cf.DownloadAndSaveRoleAtomically(ctx, folderPath, imageURL, "cover.jpg")
}

// ResolveFolder возвращает папку, в которую DownloadAndSaveRoleAtomically запишет файл.
func (cf *CoverFetcher) ResolveFolder(folderPath string) string {
	root := ""
	if cf.guard != nil {
		root = cf.guard.Root()
	}
	if resolved := ResolveFuzzyDirectory(root, folderPath); resolved != "" {
		return resolved
	}
	if root != "" && !filepath.IsAbs(folderPath) {
		return filepath.Join(root, folderPath)
	}
	return folderPath
}

func (cf *CoverFetcher) DownloadAndSaveRoleAtomically(ctx context.Context, folderPath, imageURL, fileName string) (int, int, error) {
	if !allowedArtworkFileName(fileName) {
		return 0, 0, fmt.Errorf("invalid artwork role filename")
	}
	targetCover := filepath.Join(cf.ResolveFolder(folderPath), fileName)
	safeTarget, err := cf.guard.ValidateTarget(targetCover, true)
	if err != nil {
		return 0, 0, err
	}

	dir := filepath.Dir(safeTarget)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return 0, 0, fmt.Errorf("ошибка создания директории альбома: %w", err)
	}

	if err := validatePublicCoverURL(imageURL); err != nil {
		return 0, 0, err
	}

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, imageURL, nil)
	if err != nil {
		return 0, 0, err
	}
	req.Header.Set("User-Agent", musicBrainzUserAgent)

	resp, err := cf.client.Do(req)
	if err != nil {
		return 0, 0, err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return 0, 0, fmt.Errorf("ошибка скачивания обложки: HTTP %d", resp.StatusCode)
	}

	imgBytes, err := io.ReadAll(io.LimitReader(resp.Body, maxCoverDownloadBytes))
	if err != nil {
		return 0, 0, err
	}

	cfg, _, err := image.DecodeConfig(bytes.NewReader(imgBytes))
	w, h := cfg.Width, cfg.Height
	if err != nil || w == 0 || h == 0 {
		meta := DetectImageBytes(imgBytes)
		if !meta.Valid {
			return 0, 0, errors.New("полученный файл не является допустимым изображением (JPEG/PNG/WebP)")
		}
		w, h = meta.Width, meta.Height
	}

	tmpFile, err := security.CreateTemp(dir, ".poisq_tmp_cover_*.jpg")
	if err != nil {
		return 0, 0, fmt.Errorf("ошибка создания временного файла обложки: %w", err)
	}
	tmpPath := tmpFile.Name()
	_, wErr := tmpFile.Write(imgBytes)
	cErr := tmpFile.Close()
	security.AdoptOwnership(tmpPath, safeTarget)
	if wErr != nil || cErr != nil {
		_ = os.Remove(tmpPath)
		if wErr != nil {
			return 0, 0, fmt.Errorf("ошибка записи временного файла обложки: %w", wErr)
		}
		return 0, 0, fmt.Errorf("ошибка закрытия временного файла обложки: %w", cErr)
	}

	if err := os.Rename(tmpPath, safeTarget); err != nil {
		_ = os.Remove(tmpPath)
		return 0, 0, fmt.Errorf("ошибка сохранения файла обложки: %w", err)
	}

	return w, h, nil
}

func allowedArtworkFileName(value string) bool {
	switch value {
	case "cover.jpg", "artist.jpg", "disc.png", "logo.png", "banner.jpg", "fanart.jpg":
		return true
	default:
		return false
	}
}

func validatePublicCoverURL(rawURL string) error {
	parsed, err := url.Parse(strings.TrimSpace(rawURL))
	if err != nil {
		return fmt.Errorf("некорректный URL обложки: %w", err)
	}
	scheme := strings.ToLower(parsed.Scheme)
	if scheme != "http" && scheme != "https" {
		return fmt.Errorf("недопустимая схема URL обложки: %q", parsed.Scheme)
	}
	host := strings.ToLower(strings.TrimSpace(parsed.Hostname()))
	if host == "" || host == "localhost" || strings.HasSuffix(host, ".local") || strings.HasSuffix(host, ".internal") {
		return fmt.Errorf("недопустимый хост URL обложки: %q", host)
	}
	if ip := net.ParseIP(host); ip != nil && isDisallowedCoverIP(ip) {
		return fmt.Errorf("запрещен запрос обложки к локальному или частному IP: %s", host)
	}
	return nil
}

// publicOnlyTransport проверяет адрес в момент соединения: имя, ведущее на внутренний IP, проверка URL не видит.
// При настроенном HTTP-прокси соединяется он сам, и проверять здесь нечего.
func publicOnlyTransport() http.RoundTripper {
	probe := &http.Request{URL: &url.URL{Scheme: "https", Host: "coverartarchive.org"}}
	if proxy, err := http.ProxyFromEnvironment(probe); err != nil || proxy != nil {
		return http.DefaultTransport
	}
	t := http.DefaultTransport.(*http.Transport).Clone()
	t.DialContext = (&net.Dialer{Timeout: 10 * time.Second, KeepAlive: 30 * time.Second,
		Control: func(_, address string, _ syscall.RawConn) error {
			host, _, err := net.SplitHostPort(address)
			if err != nil {
				return err
			}
			if ip := net.ParseIP(host); ip == nil || isDisallowedCoverIP(ip) {
				return fmt.Errorf("запрещен запрос обложки к локальному или частному IP: %s", host)
			}
			return nil
		}}).DialContext
	return t
}

var carrierNAT = net.IPNet{IP: net.IPv4(100, 64, 0, 0).To4(), Mask: net.CIDRMask(10, 32)}

func isDisallowedCoverIP(ip net.IP) bool {
	return carrierNAT.Contains(ip) || ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified()
}

type deezerAlbum struct {
	Title   string `json:"title"`
	CoverXL string `json:"cover_xl"`
	Artist  struct {
		Name string `json:"name"`
	} `json:"artist"`
}

type deezerSearchResp struct {
	Data []struct {
		deezerAlbum
		Album *deezerAlbum `json:"album"` // в поиске треков альбом вложен
	} `json:"data"`
}

// deezerCandidates ищет альбом, а затем трек с тем же названием (так находятся синглы).
func (cf *CoverFetcher) deezerCandidates(ctx context.Context, artist, album string, seen map[string]bool) []*CoverCandidate {
	artist, cleanAlbum := strings.TrimSpace(artist), strings.TrimSpace(CleanTargetAlbum(artist, album))
	if artist == "" || cleanAlbum == "" {
		return nil
	}
	var out []*CoverCandidate
	for _, kind := range []string{"album", "track"} {
		searchURL := "https://api.deezer.com/search/" + kind + "?limit=15&q=" + url.QueryEscape(artist+" "+cleanAlbum)
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, searchURL, nil)
		if err != nil {
			continue
		}
		req.Header.Set("User-Agent", musicBrainzUserAgent)
		resp, err := cf.client.Do(req)
		if err != nil {
			continue
		}
		var parsed deezerSearchResp
		if resp.StatusCode == http.StatusOK {
			_ = json.NewDecoder(io.LimitReader(resp.Body, 2*1024*1024)).Decode(&parsed)
		}
		_ = resp.Body.Close()
		for _, item := range parsed.Data {
			found := item.deezerAlbum
			if item.Album != nil { // трек: обложка и название — у его альбома, исполнитель — у трека
				found.Title, found.CoverXL = item.Album.Title, item.Album.CoverXL
			}
			if !strings.HasPrefix(found.CoverXL, "https://") {
				continue
			}
			valid, score := ScoreCoverCandidate(found.Artist.Name, found.Title, artist, album)
			if !valid {
				continue
			}
			// Deezer отдаёт cover_xl 1000×1000, а тот же адрес умеет и 1200×1200 — размер проверяется при скачивании.
			coverURL, size := found.CoverXL, 1000
			if strings.Contains(coverURL, "/1000x1000-") {
				coverURL, size = strings.Replace(coverURL, "/1000x1000-", "/1200x1200-", 1), 1200
			}
			if seen[coverURL] {
				continue
			}
			seen[coverURL] = true
			out = append(out, &CoverCandidate{URL: coverURL, Source: "deezer", Width: size, Height: size, Title: found.Title, Artist: found.Artist.Name, Score: score})
		}
		if len(out) > 0 {
			break // альбом найден — поиск по трекам не нужен
		}
	}
	return out
}
