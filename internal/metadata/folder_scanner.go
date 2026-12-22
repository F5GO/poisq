// Package metadata отвечает за аудит медиатеки, исправление битой кодировки (CP1251 -> UTF-8 NFC),
// обогащение через MusicBrainz API и поиск обложек.
//
// Данный файл folder_scanner.go реализует сканер медиатеки в Staging-режиме (без слепой перезаписи файлов)
// и обеспечивает выполнение правила безопасности «Folder-as-Album Lock», запрещающего дробить
// номерные альбомы внутри одной папки на случайные сборники.
package metadata

import (
	"context"
	"database/sql"
	"encoding/json"
	"fmt"
	"path/filepath"
	"sort"
	"strconv"
	"strings"
	"sync/atomic"

	"github.com/F5GO/poisq/internal/ai"
	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/keypool"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/lyrics"
	"github.com/F5GO/poisq/internal/security"
)

// FolderLockConsensus содержит вычисленный эталон альбома для папки по правилу «Folder-as-Album Lock».
type FolderLockConsensus struct {
	FolderPath      string `json:"folderPath"`
	DominantArtist  string `json:"dominantArtist"`
	DominantAlbum   string `json:"dominantAlbum"`
	DominantYear    int    `json:"dominantYear"`
	IsNumberedAlbum bool   `json:"isNumberedAlbum"`
	TrackCount      int    `json:"trackCount"`
}

// ComputeFolderAlbumLock анализирует все треки внутри одной физической папки и вычисляет
// единый альбомный консенсус (Folder-as-Album Lock), чтобы не допустить распада номерного альбома.
func ComputeFolderAlbumLock(tracks []db.TrackRecord) FolderLockConsensus {
	if len(tracks) == 0 {
		return FolderLockConsensus{}
	}

	albumCounts := make(map[string]int)
	artistCounts := make(map[string]int)
	yearCounts := make(map[int]int)
	numberedTracks := 0

	for _, t := range tracks {
		// Заглушки Navidrome («[Unknown Album]», «[Unknown Artist]») — не теги: по ним нечего искать в MusicBrainz.
		alb := strings.TrimSpace(t.Album)
		if !IsPlaceholderAlbum(alb) {
			albumCounts[alb]++
		}
		art := strings.TrimSpace(t.AlbumArtist)
		if IsPlaceholderArtist(art) {
			art = strings.TrimSpace(t.Artist)
		}
		if !IsPlaceholderArtist(art) {
			artistCounts[art]++
		}
		if t.Year > 1900 {
			yearCounts[t.Year]++
		}
		if t.TrackNumber > 0 {
			numberedTracks++
		}
	}

	domAlbum := maxKeyString(albumCounts)
	domArtist := maxKeyString(artistCounts)
	domYear := maxKeyInt(yearCounts)

	// Если в папке >= 2 треков и большинство имеют номера дорожек или единый альбом — блокируем как номерной альбом
	isNumbered := len(tracks) >= 2 && (numberedTracks >= len(tracks)/2 || albumCounts[domAlbum] >= len(tracks)/2)

	return FolderLockConsensus{
		FolderPath:      tracks[0].FolderPath,
		DominantArtist:  domArtist,
		DominantAlbum:   domAlbum,
		DominantYear:    domYear,
		IsNumberedAlbum: isNumbered,
		TrackCount:      len(tracks),
	}
}

// LibraryScanner координирует безопасное сканирование медиатеки и формирование Staging-предложений.
type LibraryScanner struct {
	duplicates  atomic.Int64
	musicRoot   string
	tracksRepo  *db.TrackRepository
	stagingRepo *db.StagingRepository
	mbClient    *MusicBrainzClient
	coverFetch  *CoverFetcher
	arbiter     *ai.MetadataArbiter
	localImport *LocalImporter
}

func (s *LibraryScanner) SetLocalImporter(importer *LocalImporter) {
	s.localImport = importer
}

// NewLibraryScanner создает новый экземпляр сканера медиатеки.
func NewLibraryScanner(
	musicRoot string,
	tracksRepo *db.TrackRepository,
	stagingRepo *db.StagingRepository,
	mbClient *MusicBrainzClient,
	coverFetch *CoverFetcher,
) *LibraryScanner {
	return &LibraryScanner{
		musicRoot:   musicRoot,
		tracksRepo:  tracksRepo,
		stagingRepo: stagingRepo,
		mbClient:    mbClient,
		coverFetch:  coverFetch,
	}
}

// Duplicates — сколько повторов пропустила последняя синхронизация.
func (s *LibraryScanner) Duplicates() int64 { return s.duplicates.Load() }

// SyncFromNavidromeDB синхронизирует каталог треков из таблицы media_file базы Navidrome в poisq.db,
// проверяет наличие .lrc файлов, размеры обложек и детектирует битую кодировку CP1251 (Mojibake).
func (s *LibraryScanner) SyncFromNavidromeDB(navDB *sql.DB) (int, error) {
	if navDB == nil {
		return 0, nil
	}

	// Корни библиотек из таблицы library: у Navidrome 0.55+ их может быть несколько, путь трека — относительно своей.
	libRoot := s.musicRoot
	libraryRoots := s.readLibraryRoots(navDB)
	if len(libraryRoots.order) > 0 {
		libRoot = libraryRoots.paths[libraryRoots.order[0]]
	}

	rows, err := navDB.Query(`SELECT * FROM media_file`)
	if err != nil {
		return 0, err
	}
	defer rows.Close()

	cols, err := rows.Columns()
	if err != nil {
		return 0, err
	}

	folderCoverCache := make(map[string]struct {
		has bool
		w   int
		h   int
	})

	type rawNavTrack struct {
		id           string
		relOrAbsPath string
		title        string
		artist       string
		album        string
		albumArtist  string
		trackNum     int
		year         int
		durationSec  int
		navHasCover  bool
		isCopy       bool
		libRoot      string
	}

	var primaryList []rawNavTrack
	var copiesList []rawNavTrack

	for rows.Next() {
		rawVals := make([]sql.NullString, len(cols))
		scanPtrs := make([]any, len(cols))
		for i := range rawVals {
			scanPtrs[i] = &rawVals[i]
		}
		if err := rows.Scan(scanPtrs...); err != nil {
			continue
		}

		rowMap := make(map[string]string, len(cols))
		for i, c := range cols {
			if rawVals[i].Valid {
				rowMap[strings.ToLower(c)] = rawVals[i].String
			}
		}

		id := rowMap["id"]
		relOrAbsPath := rowMap["path"]
		title := rowMap["title"]
		artist := rowMap["artist"]
		album := rowMap["album"]
		albumArtist := rowMap["album_artist"]
		trackNum := parseIntDefault(rowMap["track_number"], 0)
		year := parseIntDefault(rowMap["year"], 0)
		durationSec := parseFloatIntDefault(rowMap["duration"], 0)
		navHasCover := rowMap["has_cover_art"] == "1" || strings.EqualFold(rowMap["has_cover_art"], "true") || strings.TrimSpace(rowMap["embed_art_path"]) != ""

		t := rawNavTrack{
			id:           id,
			relOrAbsPath: relOrAbsPath,
			title:        title,
			artist:       artist,
			album:        album,
			albumArtist:  albumArtist,
			trackNum:     trackNum,
			year:         year,
			durationSec:  durationSec,
			navHasCover:  navHasCover,
			isCopy:       IsCopyPath(relOrAbsPath),
			libRoot:      libraryRoots.paths[rowMap["library_id"]],
		}

		if t.isCopy {
			copiesList = append(copiesList, t)
		} else {
			primaryList = append(primaryList, t)
		}
	}

	// Дедупликация: индексируем треки основного каталога
	seenTracks := make(map[string]bool, len(primaryList)+len(copiesList))
	finalList := make([]rawNavTrack, 0, len(primaryList)+len(copiesList))
	dedupCount := 0

	for _, pt := range primaryList {
		key := TrackDedupKey(pt.artist, pt.album, pt.title, pt.durationSec)
		if seenTracks[key] {
			dedupCount++
			logger.Debug("[SCANNER] Отсеян повторный трек в основном каталоге: %q (%s — %s)", pt.relOrAbsPath, pt.artist, pt.title)
			continue
		}
		seenTracks[key] = true
		finalList = append(finalList, pt)
	}

	// Проверяем треки из каталогов-копий: если такой трек уже есть в основном каталоге — отсеиваем!
	// Если трек уникален (есть только в копии) — сохраняем его в библиотеку.
	for _, ct := range copiesList {
		key := TrackDedupKey(ct.artist, ct.album, ct.title, ct.durationSec)
		if seenTracks[key] {
			dedupCount++
			logger.Debug("[SCANNER] Отсеян дубликат трека из каталога-копии: %q (%s — %s)", ct.relOrAbsPath, ct.artist, ct.title)
			continue
		}
		seenTracks[key] = true
		finalList = append(finalList, ct)
	}

	s.duplicates.Store(int64(dedupCount))
	if dedupCount > 0 {
		logger.Info("[SCANNER] Дедупликация каталогов: отсеяно дубликатов треков: %d", dedupCount)
	}

	batch := make([]db.TrackRecord, 0, 500)
	importTracks := make([]db.TrackRecord, 0, len(finalList))
	count := 0

	for _, item := range finalList {
		id := item.id
		relOrAbsPath := item.relOrAbsPath
		title := item.title
		artist := item.artist
		album := item.album
		albumArtist := item.albumArtist
		trackNum := item.trackNum
		year := item.year
		durationSec := item.durationSec
		navHasCover := item.navHasCover

		trackRoot := libRoot
		if item.libRoot != "" {
			trackRoot = item.libRoot
		}
		fullPath := s.resolveMusicPathWithRoot(trackRoot, relOrAbsPath)
		folderPath := filepath.Dir(fullPath)

		cov, ok := folderCoverCache[folderPath]
		if !ok {
			var has bool
			var w, h int
			if s.coverFetch != nil {
				has, w, h, _ = s.coverFetch.InspectFolderCover(folderPath)
			}
			if !has && navHasCover {
				has = true
				w = 600
				h = 600
			}
			cov = struct {
				has bool
				w   int
				h   int
			}{has: has, w: w, h: h}
			folderCoverCache[folderPath] = cov
		} else if !cov.has && navHasCover {
			cov.has = true
			cov.w = 600
			cov.h = 600
			folderCoverCache[folderPath] = cov
		}

		fixedArtist, mojArtist := DetectAndFixMojibake(artist)
		fixedTitle, mojTitle := DetectAndFixMojibake(title)
		fixedAlbum, mojAlbum := DetectAndFixMojibake(album)
		isMojibake := mojArtist || mojTitle || mojAlbum

		// Проверяем, лежит ли уже рядом готовый .lrc файл
		ext := filepath.Ext(fullPath)
		lrcPath := strings.TrimSuffix(fullPath, ext) + ".lrc"
		lyrStatus := "none"
		lyrSource := ""
		lyrContent := ""
		lrcSynced := false

		if lrcBytes, err := security.ReadSidecar(lrcPath, 1<<20); err == nil && len(lrcBytes) > 0 {
			raw := string(lrcBytes)
			lyrContent = lyrics.StripStudioMarker(raw)
			if len(lyrics.ParseLRC(lyrContent)) > 0 {
				lyrStatus = "synced"
				lrcSynced = true
			} else if lyrContent != "" {
				lyrStatus = "plain"
			}
			lyrSource = "local_lrc"
			// Файл с пометкой записала Studio (например, до «Удалить данные Studio»): он её, а не пользователя.
			if lyrics.HasStudioMarker(raw) && lyrContent != "" {
				lyrSource, lrcSynced = "studio_lrc", true
			}
		}

		rec := db.TrackRecord{
			ID:            id,
			FilePath:      fullPath,
			FolderPath:    folderPath,
			Artist:        NormalizeNFC(artist),
			Album:         NormalizeNFC(album),
			AlbumArtist:   NormalizeNFC(albumArtist),
			Title:         NormalizeNFC(title),
			TrackNumber:   trackNum,
			Year:          year,
			Duration:      durationSec,
			HasCover:      cov.has,
			CoverWidth:    cov.w,
			CoverHeight:   cov.h,
			IsMojibake:    isMojibake,
			LyricsStatus:  lyrStatus,
			ActiveSource:  lyrSource,
			ActiveLyrics:  lyrContent,
			LrcFileSynced: lrcSynced,
		}

		batch = append(batch, rec)
		importTracks = append(importTracks, rec)
		count++

		if len(batch) >= 500 {
			_ = s.tracksRepo.UpsertTracksBatch(batch)
			batch = batch[:0]
		}

		// Если обнаружена битая кодировка CP1251 — сразу формируем предложение в Staging!
		if isMojibake {
			curBytes, _ := json.Marshal(map[string]any{
				"artist": artist,
				"album":  album,
				"title":  title,
				"year":   year,
			})
			propBytes, _ := json.Marshal(map[string]any{
				"artist":      fixedArtist,
				"album":       fixedAlbum,
				"albumArtist": fixedArtist,
				"title":       fixedTitle,
				"year":        year,
				"reason":      "Исправление битой кириллицы (CP1251 -> UTF-8 NFC)",
			})
			_, _ = s.stagingRepo.CreateProposal(db.StagingChangeRecord{
				Scope:        "track",
				TargetID:     id,
				FolderPath:   folderPath,
				ChangeType:   "mojibake",
				Confidence:   98,
				CurrentJSON:  string(curBytes),
				ProposedJSON: string(propBytes),
			})
		}
	}

	if len(batch) > 0 {
		_ = s.tracksRepo.UpsertTracksBatch(batch)
	}

	// Финальная интеллектуальная дедупликация базы данных tracks
	if s.tracksRepo != nil {
		_, _ = s.tracksRepo.DeduplicateTracks()
	}
	if s.localImport != nil {
		stats := s.localImport.ImportTracks(context.Background(), importTracks)
		logger.Info("[SCANNER] Локальные теги: импортировано %d, без изменений %d, ошибок %d", stats.Imported, stats.Skipped, stats.Failed)
	}

	return count, rows.Err()
}

// RunDeepAudit запускает глубокую проверку папок (limitFolders <= 0 — всей медиатеки) через MusicBrainz и iTunes/CoverArt,
// складывая все найденные улучшения тегов и обложек в таблицу staging_changes (Staging-режим).
// Папки, для обложки которых не хватило лимита ИИ, передаются в deferred и не задерживают остальные.
func (s *LibraryScanner) RunDeepAudit(ctx context.Context, limitFolders int, progress func(done, total, created int), deferred func(folder string)) (int, error) {
	var tracks []db.TrackRecord
	afterID := ""
	for {
		page, err := s.tracksRepo.ListTracksAfterID(afterID, 500)
		if err != nil {
			return 0, err
		}
		tracks = append(tracks, page...)
		if len(page) < 500 {
			break
		}
		afterID = page[len(page)-1].ID
	}

	byFolder := make(map[string][]db.TrackRecord)
	for _, t := range tracks {
		if t.FolderPath != "" {
			byFolder[t.FolderPath] = append(byFolder[t.FolderPath], t)
		}
	}

	folders := make([]string, 0, len(byFolder))
	for folder := range byFolder {
		folders = append(folders, folder)
	}
	return s.auditFolders(ctx, folders, limitFolders, func(folder string) ([]db.TrackRecord, error) { return byFolder[folder], nil }, progress, deferred)
}

// RunFoldersAudit проверяет только перечисленные папки.
func (s *LibraryScanner) RunFoldersAudit(ctx context.Context, folders []string, progress func(done, total, created int), deferred func(folder string)) (int, error) {
	return s.auditFolders(ctx, folders, 0, s.tracksRepo.ListByFolder, progress, deferred)
}

func (s *LibraryScanner) auditFolders(ctx context.Context, requested []string, limitFolders int, load func(string) ([]db.TrackRecord, error), progress func(done, total, created int), deferred func(folder string)) (int, error) {
	// Порядок постоянный, чтобы проверка с ограничением не зависела от случая. Каталоги-дубликаты не проверяются.
	folders := make([]string, 0, len(requested))
	for _, folder := range requested {
		if IsCopyPath(folder) {
			logger.Debug("[AUDIT] Пропуск папки-дубликата: %s", folder)
			continue
		}
		folders = append(folders, folder)
	}
	sort.Strings(folders)
	if limitFolders > 0 && len(folders) > limitFolders {
		folders = folders[:limitFolders]
	}

	created := 0
	for i, folder := range folders {
		if progress != nil {
			progress(i, len(folders), created)
		}
		if err := ctx.Err(); err != nil {
			return created, err
		}
		tracks, err := load(folder)
		if err != nil {
			return created, err
		}
		n, lim := s.auditFolder(ctx, folder, tracks, "")
		created += n
		if lim != nil && deferred != nil {
			deferred(folder)
		}
	}
	// Отмена на последней папке тоже остановка: её проверка могла оборваться на середине.
	if err := ctx.Err(); err != nil {
		return created, err
	}
	if progress != nil {
		progress(len(folders), len(folders), created)
	}

	logger.Info("[SCANNER] Глубокий аудит завершен: проверено папок %d, создано предложений в Staging: %d", len(folders), created)
	return created, nil
}

// RunFolderAudit повторяет проверку отложенной папки (trackID ограничивает правки тегов одним треком).
// *keypool.LimitError означает, что лимит ИИ снова исчерпан.
func (s *LibraryScanner) RunFolderAudit(ctx context.Context, folder, trackID string) (int, error) {
	tracks, err := s.tracksRepo.ListByFolder(folder)
	if err != nil {
		return 0, err
	}
	n, lim := s.auditFolder(ctx, folder, tracks, trackID)
	if lim != nil {
		return n, lim
	}
	return n, ctx.Err()
}

// RunTrackAudit проверяет один трек: теги MusicBrainz только для него, обложку — для его папки.
// Консенсус альбома считается по всей папке, чтобы не сломать Folder-as-Album Lock.
func (s *LibraryScanner) RunTrackAudit(ctx context.Context, trackID string) (int, error) {
	track, err := s.tracksRepo.GetByID(trackID)
	if err != nil {
		return 0, err
	}
	if track.FolderPath == "" {
		return 0, fmt.Errorf("у трека %s не указана папка", trackID)
	}
	folderTracks, err := s.tracksRepo.ListByFolder(track.FolderPath)
	if err != nil {
		return 0, err
	}
	n, lim := s.auditFolder(ctx, track.FolderPath, folderTracks, trackID)
	if lim != nil {
		return n, lim
	}
	return n, nil
}

// respellArtist меняет написание только тех участников тега, которые совпадают с исполнителем папки
// без учёта регистра. Гости, ремиксеры и другие исполнители сборника остаются как были.
func respellArtist(value, local, canonical string) string {
	local, canonical = NormalizeNFC(strings.TrimSpace(local)), NormalizeNFC(strings.TrimSpace(canonical))
	parts := splitUnambiguous(value)
	if local == "" || canonical == "" || len(parts) == 0 {
		return value
	}
	changed := false
	for i, part := range parts {
		if part != canonical && strings.EqualFold(NormalizeNFC(part), local) {
			parts[i], changed = canonical, true
		}
	}
	if !changed {
		return value
	}
	return strings.Join(parts, "; ")
}

// respellAlbumArtist работает как respellArtist, но пустой исполнитель альбома заполняет каноничным именем.
func respellAlbumArtist(value, local, canonical string) string {
	if strings.TrimSpace(value) == "" {
		return NormalizeNFC(strings.TrimSpace(canonical))
	}
	return respellArtist(value, local, canonical)
}

// markUnidentified ставит трекам без тегов отметку «Трек не распознан»: в «Исправлениях» у неё вместо
// «Применить» кнопка распознавания по звуку. Трек с готовым предложением AcoustID отметку не получает.
func (s *LibraryScanner) markUnidentified(folderPath string, tracks []db.TrackRecord, onlyTrackID string) int {
	created := 0
	for _, tr := range tracks {
		if (onlyTrackID != "" && tr.ID != onlyTrackID) || !TrackLooksUnidentified(tr) {
			continue
		}
		if pending, err := s.stagingRepo.PendingByTarget(tr.ID, AcousticChangeType); err == nil && pending != nil {
			continue
		}
		current, _ := json.Marshal(map[string]any{"artist": tr.Artist, "album": tr.Album, "albumArtist": tr.AlbumArtist, "title": tr.Title, "year": tr.Year})
		proposed, _ := json.Marshal(map[string]any{"reason": "Нет тегов: исполнитель или название неизвестны"})
		if _, err := s.stagingRepo.CreateProposal(db.StagingChangeRecord{
			Explicit: onlyTrackID != "", Scope: "track", TargetID: tr.ID, FolderPath: folderPath, ChangeType: UnidentifiedChangeType,
			Confidence: 100, CurrentJSON: string(current), ProposedJSON: string(proposed),
		}); err == nil {
			created++
		}
	}
	return created
}

// auditFolder создаёт предложения Staging для одной папки; onlyTrackID ограничивает правки тегов одним треком.
func (s *LibraryScanner) auditFolder(ctx context.Context, folderPath string, folderTracks []db.TrackRecord, onlyTrackID string) (int, *keypool.LimitError) {
	// Треки без тегов не сверяются с MusicBrainz по имени: искать нечего, а «[Unknown Artist]» находит
	// служебного артиста «[unknown]». Вместо правки тегов им предлагается распознавание по звуку.
	proposalsCreated := s.markUnidentified(folderPath, folderTracks, onlyTrackID)
	known := make([]db.TrackRecord, 0, len(folderTracks))
	for _, tr := range folderTracks {
		if !TrackLooksUnidentified(tr) {
			known = append(known, tr)
		}
	}

	consensus := ComputeFolderAlbumLock(known)
	if consensus.DominantArtist == "" {
		return proposalsCreated, nil
	}

	// 1. Проверка каноничного имени артиста и релиза в MusicBrainz (с защитой Folder-as-Album Lock)
	var releaseMBID string
	if s.mbClient != nil {
		if relInfo, err := s.mbClient.LookupRelease(ctx, consensus.DominantArtist, consensus.DominantAlbum); err == nil && relInfo != nil {
			releaseMBID = relInfo.ReleaseMBID
			var releaseDetails *MBReleaseDetails
			if details, detailErr := s.mbClient.LookupReleaseDetails(ctx, relInfo.ReleaseMBID); detailErr == nil {
				releaseDetails = details
				if relInfo.ReleaseGroupMBID == "" {
					relInfo.ReleaseGroupMBID = details.ReleaseGroupMBID
				}
			}
			for _, tr := range known {
				if onlyTrackID != "" && tr.ID != onlyTrackID {
					continue
				}
				targetAlbum := tr.Album
				if consensus.IsNumberedAlbum && relInfo.AlbumTitle != "" {
					targetAlbum = relInfo.AlbumTitle
				}
				// Дата релиза дописывается только в пустое поле: у трека с датой она уже своя и может быть точнее.
				targetYear, targetDate := tr.Year, ""
				if targetYear == 0 && relInfo.Year > 0 {
					targetYear, targetDate = relInfo.Year, relInfo.ReleaseDate
				}
				confidence := relInfo.Score
				recordingMBID := ""
				releaseTrackMBID := ""
				if match, ok := MatchMusicBrainzTrack(tr.Title, tr.TrackNumber, 0, tr.Duration, releaseDetails); ok {
					recordingMBID = match.Track.RecordingMBID
					releaseTrackMBID = match.Track.ReleaseTrackMBID
					if match.Score < confidence {
						confidence = match.Score
					}
				}
				curJSON, _ := json.Marshal(map[string]any{
					"artist": tr.Artist, "album": tr.Album, "albumArtist": tr.AlbumArtist,
					"title": tr.Title, "year": tr.Year,
				})
				propJSON, _ := json.Marshal(map[string]any{
					"artist":      respellArtist(tr.Artist, consensus.DominantArtist, relInfo.CanonicalArtist),
					"albumArtist": respellAlbumArtist(tr.AlbumArtist, consensus.DominantArtist, relInfo.CanonicalArtist),
					"album":       targetAlbum, "title": tr.Title, "year": targetYear, "releaseDate": targetDate, "releaseMbid": relInfo.ReleaseMBID,
					"releaseGroupMbid": relInfo.ReleaseGroupMBID, "artistMbid": relInfo.ArtistMBID,
					"recordingMbid": recordingMBID, "releaseTrackMbid": releaseTrackMBID,
					"reason": "MusicBrainz identity + Folder-as-Album Lock",
				})
				if _, err := s.stagingRepo.CreateProposal(db.StagingChangeRecord{
					Explicit: onlyTrackID != "", Scope: "track", TargetID: tr.ID, FolderPath: folderPath, ChangeType: "musicbrainz",
					Confidence: confidence, CurrentJSON: string(curJSON), ProposedJSON: string(propJSON),
				}); err == nil {
					proposalsCreated++
				}
			}
		} else if artInfo, err := s.mbClient.LookupArtist(ctx, consensus.DominantArtist); err == nil && artInfo != nil {
			if artInfo.CanonicalName != "" && artInfo.CanonicalName != consensus.DominantArtist {
				for _, tr := range known {
					if onlyTrackID != "" && tr.ID != onlyTrackID {
						continue
					}
					curJSON, _ := json.Marshal(map[string]any{
						"artist": tr.Artist,
						"album":  tr.Album,
						"title":  tr.Title,
						"year":   tr.Year,
					})
					propJSON, _ := json.Marshal(map[string]any{
						"artist":      respellArtist(tr.Artist, consensus.DominantArtist, artInfo.CanonicalName),
						"album":       consensus.DominantAlbum,
						"albumArtist": respellAlbumArtist(tr.AlbumArtist, consensus.DominantArtist, artInfo.CanonicalName),
						"title":       tr.Title,
						"year":        tr.Year,
						"artistMbid":  artInfo.ArtistMBID,
						"aliases":     artInfo.Aliases,
						"reason":      "Каноничное имя артиста MusicBrainz (" + consensus.DominantArtist + " -> " + artInfo.CanonicalName + ")",
					})
					if _, err := s.stagingRepo.CreateProposal(db.StagingChangeRecord{
						Explicit:     onlyTrackID != "",
						Scope:        "track",
						TargetID:     tr.ID,
						FolderPath:   folderPath,
						ChangeType:   "artist_canonical",
						Confidence:   artInfo.Score,
						CurrentJSON:  string(curJSON),
						ProposedJSON: string(propJSON),
					}); err == nil {
						proposalsCreated++
					}
				}
			}
		}
	}

	n, lim := s.proposeFolderCover(ctx, folderPath, folderTracks, consensus, releaseMBID, onlyTrackID != "")
	return proposalsCreated + n, lim
}

// ProposeFolderCover ищет обложку для папки трека, например сразу после распознавания по звуку.
func (s *LibraryScanner) ProposeFolderCover(ctx context.Context, trackID string) (int, error) {
	track, err := s.tracksRepo.GetByID(trackID)
	if err != nil {
		return 0, err
	}
	if track.FolderPath == "" || IsCopyPath(track.FolderPath) {
		return 0, nil
	}
	folderTracks, err := s.tracksRepo.ListByFolder(track.FolderPath)
	if err != nil {
		return 0, err
	}
	known := make([]db.TrackRecord, 0, len(folderTracks))
	for _, tr := range folderTracks {
		if !TrackLooksUnidentified(tr) {
			known = append(known, tr)
		}
	}
	consensus := ComputeFolderAlbumLock(known)
	if consensus.DominantArtist == "" {
		return 0, nil
	}
	n, lim := s.proposeFolderCover(ctx, track.FolderPath, folderTracks, consensus, "", true)
	if lim != nil {
		return n, lim
	}
	return n, nil
}

// proposeFolderCover предлагает обложку, если в папке нет качественной cover.jpg >= 1200x1200:
// Cover Art Archive по MBID, iTunes 3000x3000, для спорных папок — ИИ-арбитраж.
func (s *LibraryScanner) proposeFolderCover(ctx context.Context, folderPath string, folderTracks []db.TrackRecord, consensus FolderLockConsensus, releaseMBID string, explicit bool) (int, *keypool.LimitError) {
	proposalsCreated := 0
	hasCov, w, h, existingFile := s.coverFetch.InspectFolderCover(folderPath)
	if !hasCov || w < 1200 || h < 1200 {
		// Релиз, подтверждённый распознаванием по звуку или исправлением MusicBrainz, точнее поиска по названию.
		storedRelease, releaseGroupMBID, err := s.tracksRepo.FolderReleaseIDs(ctx, folderPath)
		if err != nil {
			logger.Warn("[AUDIT] Не удалось прочитать MBID релиза папки %s: %v", folderPath, err)
		}
		if storedRelease != "" {
			releaseMBID = storedRelease
		}
		var cand *CoverCandidate
		var aiExplanation, canonicalAlbum, releaseType string

		isDisputed := IsSuspectedSingleOrDisputed(folderPath, folderTracks)
		if isDisputed && s.arbiter != nil {
			// Если это сингл или имя папки содержит дефис/тире — сразу привлекаем контекстный AI-арбитраж
			aiCand, decision, err := s.ResolveFolderCoverWithAI(ctx, folderPath, folderTracks, releaseMBID)
			if lim := keypool.AsLimit(err); lim != nil {
				return proposalsCreated, lim // без ИИ для спорной папки нашлась бы чужая обложка
			}
			if err == nil && aiCand != nil {
				cand = aiCand
				if decision != nil {
					aiExplanation = decision.Explanation
					canonicalAlbum = decision.CanonicalAlbum
					releaseType = decision.ReleaseType
				}
			}
		}

		// Если AI не привлекался или не нашел кандидата — стандартный поиск
		if cand == nil {
			cand, _ = s.coverFetch.FindHighResCover(ctx, releaseMBID, releaseGroupMBID, consensus.DominantArtist, consensus.DominantAlbum)
		}

		// Если стандартный поиск не дал результатов, пробуем AI как фоллбэк
		if cand == nil && !isDisputed && s.arbiter != nil {
			aiCand, decision, err := s.ResolveFolderCoverWithAI(ctx, folderPath, folderTracks, releaseMBID)
			if lim := keypool.AsLimit(err); lim != nil {
				return proposalsCreated, lim
			}
			if err == nil && aiCand != nil {
				cand = aiCand
				if decision != nil {
					aiExplanation = decision.Explanation
					canonicalAlbum = decision.CanonicalAlbum
					releaseType = decision.ReleaseType
				}
			}
		}

		if cand == nil {
			logger.Info("[COVER] Обложка для «%s — %s» не найдена (MBID релиза: %q)", consensus.DominantArtist, consensus.DominantAlbum, releaseMBID)
		}
		if cand != nil {
			// Защита: если существующая обложка уже больше или равна по разрешению, не меняем на худшую
			if hasCov && cand.Width <= w && cand.Height <= h {
				return proposalsCreated, nil
			}
			curCovJSON, _ := json.Marshal(map[string]any{
				"hasCover":     hasCov,
				"width":        w,
				"height":       h,
				"existingFile": existingFile,
				"artist":       consensus.DominantArtist,
				"album":        consensus.DominantAlbum,
			})

			reason := "Обложка высокого разрешения (" + cand.Source + ")"
			if aiExplanation != "" {
				reason = "Подобрано через AI: " + canonicalAlbum + " (" + aiExplanation + ")"
			}

			propCovJSON, _ := json.Marshal(map[string]any{
				"coverUrl":       cand.URL,
				"source":         cand.Source,
				"width":          cand.Width,
				"height":         cand.Height,
				"artist":         consensus.DominantArtist,
				"album":          consensus.DominantAlbum,
				"canonicalAlbum": canonicalAlbum,
				"releaseType":    releaseType,
				"aiExplanation":  aiExplanation,
				"reason":         reason,
				"alternatives":   cand.Alternatives,
			})
			conf := cand.Score
			if conf <= 0 {
				conf = 95
			}
			if _, err := s.stagingRepo.CreateProposal(db.StagingChangeRecord{
				Explicit:     explicit,
				Scope:        "folder",
				TargetID:     folderPath,
				FolderPath:   folderPath,
				ChangeType:   "cover",
				Confidence:   conf,
				CurrentJSON:  string(curCovJSON),
				ProposedJSON: string(propCovJSON),
			}); err == nil {
				proposalsCreated++
			}
		}
	}
	return proposalsCreated, nil
}

func (s *LibraryScanner) resolveMusicPath(p string) string {
	return s.resolveMusicPathWithRoot(s.musicRoot, p)
}

type navLibraryRoots struct {
	paths map[string]string // id → путь
	order []string
}

// readLibraryRoots читает библиотеки Navidrome и запоминает их корни для раскладки медиатеки.
func (s *LibraryScanner) readLibraryRoots(navDB *sql.DB) navLibraryRoots {
	roots := navLibraryRoots{paths: map[string]string{}}
	rows, err := navDB.Query(`SELECT id, path FROM library ORDER BY id`)
	if err != nil {
		// Старые версии Navidrome: таблица без id.
		var path sql.NullString
		if navDB.QueryRow(`SELECT path FROM library LIMIT 1`).Scan(&path) == nil && strings.TrimSpace(path.String) != "" {
			roots.paths["1"] = strings.TrimSpace(path.String)
			roots.order = []string{"1"}
		}
	} else {
		defer rows.Close()
		for rows.Next() {
			var id, path sql.NullString
			if rows.Scan(&id, &path) != nil || strings.TrimSpace(path.String) == "" || len(roots.order) >= 64 {
				continue
			}
			roots.paths[id.String] = strings.TrimSpace(path.String)
			roots.order = append(roots.order, id.String)
		}
	}
	if s.stagingRepo != nil && len(roots.order) > 0 {
		list := make([]string, 0, len(roots.order))
		for _, id := range roots.order {
			list = append(list, roots.paths[id])
		}
		if raw, err := json.Marshal(list); err == nil {
			_ = db.SetSetting(s.stagingRepo.Database(), LibraryRootsSettingKey, string(raw))
		}
	}
	return roots
}

func (s *LibraryScanner) resolveMusicPathWithRoot(root, p string) string {
	clean := filepath.Clean(p)
	if filepath.IsAbs(clean) {
		return clean
	}
	if root == "" {
		root = s.musicRoot
	}
	return filepath.Join(root, clean)
}

func parseIntDefault(s string, def int) int {
	if v, err := strconv.Atoi(strings.TrimSpace(s)); err == nil {
		return v
	}
	return def
}

func parseFloatIntDefault(s string, def int) int {
	if v, err := strconv.ParseFloat(strings.TrimSpace(s), 64); err == nil {
		return int(v)
	}
	return def
}

func maxKeyString(m map[string]int) string {
	bestK := ""
	bestV := 0
	for k, v := range m {
		if v > bestV {
			bestV = v
			bestK = k
		}
	}
	return bestK
}

func maxKeyInt(m map[int]int) int {
	bestK := 0
	bestV := 0
	for k, v := range m {
		if v > bestV {
			bestV = v
			bestK = k
		}
	}
	return bestK
}
