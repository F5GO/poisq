package metadata

// Данный файл received_layout.go выбирает место для музыки, полученной с другого сервера, по тем же правилам, что и
// раскладка медиатеки: существующая папка исполнителя и альбома, иначе новая «Исполнитель/Альбом (год)».

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"

	"github.com/F5GO/poisq/internal/db"
)

const (
	receivedUnknownArtist = "Unknown Artist"
	receivedUnknownAlbum  = "Unknown Album"
)

// ReceivedPlacer раскладывает файлы одной библиотеки.
type ReceivedPlacer struct {
	planner *layoutPlanner
	root    string
	discs   map[string]bool
}

// PlaceReceived готовит раскладку tracks в библиотеке library (папка в пространстве путей poisq).
func (s *LibraryLayoutService) PlaceReceived(ctx context.Context, library string, tracks []db.LayoutTrack) *ReceivedPlacer {
	p := &ReceivedPlacer{root: library, discs: map[string]bool{}}
	for _, r := range s.Roots(ctx) {
		// Найденный автоматически корень с одной папкой внутри может оказаться просто единственным исполнителем.
		if r.Root != "" && sameFolder(r.Library, library) && (r.Override || subfolderCount(r.Root) > 1) {
			if rel, err := filepath.Rel(r.Library, r.Root); err == nil && filepath.IsLocal(rel) {
				p.root = filepath.Join(library, rel)
			}
		}
	}
	p.planner = newLayoutPlanner([]LayoutRoot{{Library: library, Root: p.root}})
	for _, t := range tracks {
		t = receivedTrack(t)
		p.planner.noteYear(t)
		if t.DiscNumber > 1 {
			p.discs[receivedAlbumKey(t)] = true
		}
	}
	return p
}

func sameFolder(a, b string) bool {
	ai, errA := os.Stat(a)
	bi, errB := os.Stat(b)
	return errA == nil && errB == nil && os.SameFile(ai, bi)
}

func receivedAlbumKey(t db.LayoutTrack) string { return albumYearKey(t.AlbumArtist, t.Album) }

// receivedTrack заполняет пустые и непригодные для имени теги: место нужно каждому файлу.
func receivedTrack(t db.LayoutTrack) db.LayoutTrack {
	usable := func(v string) bool { return SanitizePathComponent(v, 0) != "" }
	if IsPlaceholderArtist(t.AlbumArtist) || !usable(t.AlbumArtist) {
		t.AlbumArtist = t.Artist
	}
	if IsPlaceholderArtist(t.AlbumArtist) || !usable(t.AlbumArtist) {
		t.AlbumArtist = receivedUnknownArtist
	}
	if IsPlaceholderAlbum(t.Album) || !usable(t.Album) {
		t.Album = receivedUnknownAlbum
	}
	if t.Year < 1000 || t.Year > 9999 {
		t.Year = 0
	}
	return t
}

// Dir возвращает папку альбома.
func (p *ReceivedPlacer) Dir(t db.LayoutTrack) string {
	t = receivedTrack(t)
	artist := p.planner.findChild(p.root, func(name string) bool { return artistFolderMatches(name, t.AlbumArtist) })
	if artist == "" {
		artist = filepath.Join(p.root, SanitizePathComponent(t.AlbumArtist, 0))
	}
	album := p.planner.findChild(artist, func(name string) bool { return albumFolderMatches(name, t.Album, t.AlbumArtist, t.Year) })
	if album == "" {
		album = filepath.Join(artist, albumFolderName(t.Album, p.planner.years[receivedAlbumKey(t)]))
	}
	return album
}

// Name возвращает имя файла без расширения; copy > 1 добавляет « (2)» и оставляет место под расширение.
func (p *ReceivedPlacer) Name(t db.LayoutTrack, copy int) string {
	t = receivedTrack(t)
	prefix, suffix := "", ""
	if t.TrackNumber > 0 && t.TrackNumber < 1000 {
		prefix = fmt.Sprintf("%02d - ", t.TrackNumber)
		if p.discs[receivedAlbumKey(t)] && t.DiscNumber > 0 && t.DiscNumber < 100 {
			prefix = fmt.Sprintf("%d-%02d - ", t.DiscNumber, t.TrackNumber)
		}
	}
	if copy > 1 {
		suffix = fmt.Sprintf(" (%d)", copy)
	}
	title := t.Title
	if SanitizePathComponent(title, 0) == "" {
		title = "Unknown Title"
	}
	return strings.TrimSpace(SanitizePathComponent(prefix+title, maxLayoutComponentBytes-len(".flac")-len(suffix))) + suffix
}
