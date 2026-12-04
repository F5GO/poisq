package metadata

// Данный файл library_layout.go решает, где по тегам должен лежать каждый файл медиатеки:
// <корень>/<Исполнитель>/<Альбом>/<NN - Название>. Если файл лежит не там или его имя ничего не говорит о треке
// («17.mp3»), создаётся предложение file_move. Сам перенос выполняет tagger.FileMover после подтверждения.
//
// Шума быть не должно: место считается по тегам, которые записаны сейчас (не по ожидающим или отклонённым
// исправлениям); треки с нерешёнными исправлениями тегов ждут решения; привычные варианты папок
// («Исполнитель – Альбом», «Год - Альбом», «CD1») считаются правильными; имя с названием трека не трогается.

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"sync"
	"unicode"
	"unicode/utf8"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/security"
)

const (
	FileMoveChangeType = db.FileMoveChangeType

	// LibraryRootsSettingKey — корни библиотек Navidrome (JSON-массив путей), их сохраняет синхронизация.
	LibraryRootsSettingKey = "navidrome_library_roots"
	// LayoutRootOverridesSettingKey — корни раскладки, заданные вручную: JSON {"<корень библиотеки>": "<папка>"}.
	LayoutRootOverridesSettingKey = "library_layout_root_overrides"

	maxLayoutComponentBytes = 255
	maxLayoutRootDepth      = 6
	maxLayoutDirEntries     = 20000
)

// layoutTagChangeTypes — исправления тегов, решение по которым может поменять место трека.
var layoutTagChangeTypes = []string{"musicbrainz", "artist_canonical", "acoustid_match", db.UnidentifiedChangeType, "manual", "mojibake"}

// systemLeftovers — служебные файлы ОС; они не держат папку от удаления и не переносятся.
var systemLeftovers = map[string]bool{".ds_store": true, "thumbs.db": true, "desktop.ini": true, ".directory": true}

var (
	discFolderPattern = regexp.MustCompile(`(?i)^(cd|disc|disk|диск|диск №)\s*\d{1,2}$`)
	windowsReserved   = map[string]bool{"CON": true, "PRN": true, "AUX": true, "NUL": true,
		"COM1": true, "COM2": true, "COM3": true, "COM4": true, "COM5": true, "COM6": true, "COM7": true, "COM8": true, "COM9": true,
		"LPT1": true, "LPT2": true, "LPT3": true, "LPT4": true, "LPT5": true, "LPT6": true, "LPT7": true, "LPT8": true, "LPT9": true}
	// Только явные приглашённые: «&», «и», «/» входят в названия групп («Король и Шут», «AC/DC»).
	featuringPattern = regexp.MustCompile(`(?i)\s+(feat\.?|ft\.?|featuring|при участии|при уч\.)\s+.*$`)
)

// IsSystemLeftover сообщает, что файл — служебный мусор ОС (.DS_Store, Thumbs.db, ._*).
func IsSystemLeftover(name string) bool {
	lower := strings.ToLower(name)
	return systemLeftovers[lower] || strings.HasPrefix(name, "._")
}

// LayoutRoot — корень раскладки одной библиотеки Navidrome.
type LayoutRoot struct {
	Library   string   `json:"library"`
	Root      string   `json:"root"`
	Detected  string   `json:"detected"`
	Override  bool     `json:"override"`
	Tracks    int      `json:"tracks"`
	CopyTrees []string `json:"copyTrees,omitempty"`
	Problem   string   `json:"problem,omitempty"`
}

// LayoutMove — один файл в предложении переноса.
type LayoutMove struct {
	From    string `json:"from"`
	To      string `json:"to"`
	TrackID string `json:"trackId,omitempty"`
}

// LayoutSkip — файл, который не переносится, и почему.
type LayoutSkip struct {
	From   string `json:"from"`
	Reason string `json:"reason"`
}

// LayoutProposal — содержимое предложения file_move.
type LayoutProposal struct {
	Reason  string       `json:"reason"`
	Root    string       `json:"root"`
	StopDir string       `json:"stopDir"`
	From    string       `json:"from"`
	To      string       `json:"to"`
	Artist  string       `json:"artist"`
	Album   string       `json:"album"`
	Whole   bool         `json:"whole"`
	Moves   []LayoutMove `json:"moves"`
	Skipped []LayoutSkip `json:"skipped,omitempty"`
}

// LibraryLayoutService строит предложения переноса.
type LibraryLayoutService struct {
	guard    *security.PathGuard
	tracks   *db.TrackRepository
	staging  *db.StagingRepository
	settings *sql.DB
	mu       sync.Mutex
}

func NewLibraryLayoutService(guard *security.PathGuard, tracks *db.TrackRepository, staging *db.StagingRepository, settings *sql.DB) *LibraryLayoutService {
	return &LibraryLayoutService{guard: guard, tracks: tracks, staging: staging, settings: settings}
}

// ---------- Корень медиатеки ----------

// Roots возвращает корни раскладки всех библиотек.
func (s *LibraryLayoutService) Roots(ctx context.Context) []LayoutRoot {
	overrides := s.overrides()
	var out []LayoutRoot
	for _, library := range s.libraries() {
		root := LayoutRoot{Library: library}
		var count func(string) int
		if s.tracks != nil {
			count = func(dir string) int { n, _ := s.tracks.CountUnderPath(ctx, dir); return n }
		}
		detected, copies, err := DetectLayoutRoot(library, count)
		if err != nil {
			root.Problem = err.Error()
			out = append(out, root)
			continue
		}
		root.Detected, root.Root, root.CopyTrees = detected, detected, copies
		if manual, ok := overrides[library]; ok {
			if valid, err := s.validOverride(library, manual); err == nil {
				root.Root, root.Override = valid, true
			} else {
				root.Problem = "Заданная вручную папка не подходит: " + err.Error()
			}
		}
		if s.tracks != nil {
			root.Tracks, _ = s.tracks.CountUnderPath(ctx, root.Root)
		}
		out = append(out, root)
	}
	return out
}

// libraries — корни библиотек Navidrome в пространстве путей poisq; без сведений — сам MUSIC_PATH.
func (s *LibraryLayoutService) libraries() []string {
	var raw []string
	if s.settings != nil {
		if value, err := db.GetSetting(s.settings, LibraryRootsSettingKey); err == nil && value != "" {
			_ = json.Unmarshal([]byte(value), &raw)
		}
	}
	if len(raw) == 0 {
		raw = []string{s.guard.Root()}
	}
	seen := map[string]bool{}
	var out []string
	for _, path := range raw {
		resolved, err := s.guard.ValidateTarget(path, false)
		if err != nil || seen[resolved] {
			continue
		}
		if info, err := os.Stat(resolved); err != nil || !info.IsDir() {
			continue
		}
		seen[resolved] = true
		out = append(out, resolved)
	}
	sort.Strings(out)
	return out
}

func (s *LibraryLayoutService) overrides() map[string]string {
	out := map[string]string{}
	if s.settings == nil {
		return out
	}
	if value, err := db.GetSetting(s.settings, LayoutRootOverridesSettingKey); err == nil && value != "" {
		_ = json.Unmarshal([]byte(value), &out)
	}
	return out
}

func (s *LibraryLayoutService) validOverride(library, path string) (string, error) {
	resolved, err := s.guard.ValidateTarget(path, false)
	if err != nil {
		return "", fmt.Errorf("папка вне медиатеки")
	}
	if resolved != library && !strings.HasPrefix(resolved, library+string(filepath.Separator)) {
		return "", fmt.Errorf("папка вне этой библиотеки")
	}
	info, err := os.Lstat(resolved)
	if err != nil || !info.IsDir() {
		return "", fmt.Errorf("папка не найдена")
	}
	if IsCopyPath(strings.TrimPrefix(resolved, library)) {
		return "", fmt.Errorf("это папка-копия")
	}
	return resolved, nil
}

// SetRootOverride задаёт корень раскладки вручную; пустой путь возвращает автоматическое определение.
func (s *LibraryLayoutService) SetRootOverride(library, path string) error {
	libraries := s.libraries()
	found := false
	for _, l := range libraries {
		if l == library {
			found = true
		}
	}
	if !found {
		return fmt.Errorf("библиотека не найдена")
	}
	overrides := s.overrides()
	if strings.TrimSpace(path) == "" {
		delete(overrides, library)
	} else {
		valid, err := s.validOverride(library, path)
		if err != nil {
			return err
		}
		overrides[library] = valid
	}
	raw, _ := json.Marshal(overrides)
	return db.SetSetting(s.settings, LayoutRootOverridesSettingKey, string(raw))
}

// DetectLayoutRoot спускается от корня библиотеки, пока в папке нет своих треков и есть ровно одна
// вложенная папка, кроме копий: /music с «Music» и «Music — копия» даёт /music/Music. Если папок несколько,
// но в одной лежат две трети треков (count считает треки медиатеки), корень — она: «inbox» рядом не мешает.
func DetectLayoutRoot(library string, count func(dir string) int) (string, []string, error) {
	current := library
	var copies []string
	for depth := 0; depth < maxLayoutRootDepth; depth++ {
		entries, err := os.ReadDir(current)
		if err != nil {
			return "", nil, fmt.Errorf("папка медиатеки недоступна")
		}
		if len(entries) > maxLayoutDirEntries {
			return current, copies, nil
		}
		var dirs []string
		for _, entry := range entries {
			name := entry.Name()
			if strings.HasPrefix(name, ".") {
				continue
			}
			if entry.Type().IsRegular() && security.IsAudioFile(name) {
				return current, copies, nil
			}
			if !entry.IsDir() {
				continue
			}
			if IsCopyPath(name) {
				copies = append(copies, filepath.Join(current, name))
				continue
			}
			dirs = append(dirs, name)
		}
		next := ""
		if len(dirs) == 1 {
			next = dirs[0]
		} else if count != nil && len(dirs) > 1 {
			next = dominantFolder(current, dirs, copies, count)
		}
		if next == "" {
			return current, copies, nil
		}
		current = filepath.Join(current, next)
	}
	return current, copies, nil
}

// dominantFolder — вложенная папка, где лежат не меньше двух третей треков (без копий) и есть несколько папок исполнителей.
func dominantFolder(current string, dirs, copies []string, count func(string) int) string {
	total := count(current)
	for _, copyDir := range copies {
		if filepath.Dir(copyDir) == current {
			total -= count(copyDir)
		}
	}
	if total <= 0 {
		return ""
	}
	for _, name := range dirs {
		dir := filepath.Join(current, name)
		if n := count(dir); n*3 >= total*2 && subfolderCount(dir) >= 2 {
			return name
		}
	}
	return ""
}

// subfolderCount считает видимые вложенные папки, кроме копий: у корня медиатеки их много (исполнители).
func subfolderCount(dir string) int {
	entries, err := os.ReadDir(dir)
	if err != nil {
		return 0
	}
	n := 0
	for _, entry := range entries {
		if entry.IsDir() && !strings.HasPrefix(entry.Name(), ".") && !IsCopyPath(entry.Name()) {
			n++
		}
	}
	return n
}

// ---------- Имена ----------

// SanitizePathComponent превращает значение тега в безопасное имя папки или файла. Пустой результат — имени нет.
func SanitizePathComponent(value string, maxBytes int) string {
	if maxBytes <= 0 || maxBytes > maxLayoutComponentBytes {
		maxBytes = maxLayoutComponentBytes
	}
	var b strings.Builder
	for _, r := range NormalizeNFC(value) {
		switch {
		case unicode.IsSpace(r):
			b.WriteRune(' ')
		case r == 0 || unicode.IsControl(r) || r == utf8.RuneError:
			continue
		case r == '/' || r == '\\':
			b.WriteRune('-')
		case r == ':':
			b.WriteString(" - ")
		case r == '"':
			b.WriteRune('\'')
		case r == '*' || r == '?' || r == '<' || r == '>' || r == '|':
			continue
		default:
			b.WriteRune(r)
		}
	}
	name := trimComponent(strings.Join(strings.Fields(b.String()), " "))
	for len(name) > maxBytes {
		_, size := utf8.DecodeLastRuneInString(name)
		name = trimComponent(name[:len(name)-size])
	}
	if name == "" || name == "." || name == ".." {
		return ""
	}
	base := strings.ToUpper(strings.SplitN(name, ".", 2)[0])
	if windowsReserved[base] {
		name += "_"
	}
	return name
}

func trimComponent(name string) string {
	return strings.Trim(name, " .")
}

// layoutKey — ключ нестрогого сравнения: только буквы и цифры, без регистра, «ё» как «е».
func layoutKey(value string) string {
	var b strings.Builder
	for _, r := range strings.ToLower(NormalizeNFC(value)) {
		switch {
		case r == 'ё':
			b.WriteRune('е')
		case unicode.IsLetter(r) || unicode.IsDigit(r):
			b.WriteRune(r)
		default:
			b.WriteRune(' ')
		}
	}
	return strings.Join(strings.Fields(b.String()), " ")
}

// artistFolderMatches принимает папку исполнителя альбома, исполнителя трека или основного из них (без «feat.»).
func artistFolderMatches(folder string, names ...string) bool {
	key := layoutKey(folder)
	if key == "" {
		return false
	}
	for _, name := range names {
		if name = strings.TrimSpace(name); name == "" || IsPlaceholderArtist(name) {
			continue
		}
		if key == layoutKey(name) || key == layoutKey(featuringPattern.ReplaceAllString(name, "")) {
			return true
		}
	}
	return false
}

// albumFolderMatches принимает «Альбом» и привычные варианты с исполнителем и годом.
func albumFolderMatches(folder, album, artist string, year int) bool {
	key, albumKey := layoutKey(folder), layoutKey(album)
	if key == "" || albumKey == "" {
		return false
	}
	artistKey := layoutKey(artist)
	variants := []string{albumKey}
	if artistKey != "" {
		variants = append(variants, artistKey+" "+albumKey)
	}
	if year > 0 {
		y := strconv.Itoa(year)
		variants = append(variants, y+" "+albumKey, albumKey+" "+y)
		if artistKey != "" {
			variants = append(variants, artistKey+" "+y+" "+albumKey, artistKey+" "+albumKey+" "+y, y+" "+artistKey+" "+albumKey)
		}
	}
	for _, variant := range variants {
		if key == variant {
			return true
		}
	}
	// «Альбом (1990)» подходит и треку с другим годом (переиздание): папка альбома одна.
	if stripped := layoutYearToken.ReplaceAllString(key, ""); stripped != key {
		return stripped == albumKey || (artistKey != "" && stripped == artistKey+" "+albumKey)
	}
	return false
}

var layoutYearToken = regexp.MustCompile(`^(19|20)\d\d | (19|20)\d\d$`)

// fileNameHasTitle — в имени файла уже есть название трека целыми словами.
func fileNameHasTitle(base, title string) bool {
	titleKey := layoutKey(title)
	return titleKey != "" && strings.Contains(" "+layoutKey(base)+" ", " "+titleKey+" ")
}

// trackFileName строит «NN - Название.ext»; у многодисковых альбомов «D-NN - Название.ext».
func trackFileName(track db.LayoutTrack, multiDisc bool, ext string) string {
	title := strings.TrimSpace(track.Title)
	if title == "" || TrackLooksUnidentified(db.TrackRecord{Artist: track.Artist, Title: track.Title}) {
		return ""
	}
	prefix := ""
	if track.TrackNumber > 0 && track.TrackNumber < 1000 {
		prefix = fmt.Sprintf("%02d - ", track.TrackNumber)
		if multiDisc && track.DiscNumber > 0 && track.DiscNumber < 100 {
			prefix = fmt.Sprintf("%d-%02d - ", track.DiscNumber, track.TrackNumber)
		}
	}
	ext = strings.ToLower(ext)
	name := SanitizePathComponent(prefix+title, maxLayoutComponentBytes-len(ext))
	if name == "" {
		return ""
	}
	return name + ext
}

// ---------- Предложения ----------

// layoutTrack — трек с вычисленным местом.
type layoutTrack struct {
	db.LayoutTrack
	path      string // реальный путь
	library   string
	root      string
	targetDir string
	artist    string
	album     string
	skip      string // причина, по которой трек не переносится
	blocked   bool
}

// ProposeAll проверяет всю медиатеку. Возвращает число новых или обновлённых предложений.
func (s *LibraryLayoutService) ProposeAll(ctx context.Context) (int, error) {
	return s.propose(ctx, nil, nil)
}

// ProposeForTracks проверяет папки указанных треков, например после применения новых тегов.
func (s *LibraryLayoutService) ProposeForTracks(ctx context.Context, trackIDs []string) (int, error) {
	if len(trackIDs) == 0 {
		return 0, nil
	}
	folders := map[string]bool{}
	var dbFolders []string
	for _, id := range trackIDs {
		if track, err := s.tracks.GetByID(id); err == nil {
			if path, err := s.guard.ValidateTarget(track.FilePath, false); err == nil {
				folders[filepath.Dir(path)] = true
				dbFolders = append(dbFolders, track.FolderPath)
			}
		}
	}
	if len(folders) == 0 {
		return 0, nil
	}
	return s.propose(ctx, folders, dbFolders)
}

func (s *LibraryLayoutService) propose(ctx context.Context, onlyFolders map[string]bool, dbFolders []string) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	roots := s.Roots(ctx)
	if len(roots) == 0 {
		return 0, nil
	}
	rows, err := s.tracks.ListLayoutTracks(ctx, dbFolders)
	if err != nil {
		return 0, err
	}
	blocked, err := s.staging.PendingTrackTargets(ctx, layoutTagChangeTypes)
	if err != nil {
		return 0, err
	}
	planner := newLayoutPlanner(roots)
	for _, row := range rows {
		planner.noteYear(row)
	}
	byFolder := map[string][]*layoutTrack{}
	for _, row := range rows {
		if ctx.Err() != nil {
			return 0, ctx.Err()
		}
		path, err := s.guard.ValidateTarget(row.FilePath, false)
		if err != nil {
			continue
		}
		folder := filepath.Dir(path)
		if onlyFolders != nil && !onlyFolders[folder] {
			continue
		}
		track := planner.place(row, path, blocked[row.ID])
		if track == nil {
			continue
		}
		byFolder[folder] = append(byFolder[folder], track)
	}

	pending, err := s.staging.PendingByType(ctx, FileMoveChangeType)
	if err != nil {
		return 0, err
	}
	kept := map[string]bool{}
	created := 0
	folders := make([]string, 0, len(byFolder))
	for folder := range byFolder {
		folders = append(folders, folder)
	}
	sort.Strings(folders)
	for _, folder := range folders {
		if ctx.Err() != nil {
			return created, ctx.Err()
		}
		for _, proposal := range planner.folderProposals(folder, byFolder[folder]) {
			target := proposal.From + " → " + proposal.To
			id, err := s.createProposal(target, proposal)
			if errors.Is(err, db.ErrProposalDeclined) {
				kept[target] = true
				continue
			}
			if err != nil {
				logger.Warn("[LAYOUT] Не удалось сохранить предложение переноса %q: %v", proposal.From, err)
				continue
			}
			kept[target] = true
			if _, existed := pending[target]; !existed && id > 0 {
				created++
			}
		}
	}
	// Предложения, которые больше не нужны (файлы уже на месте, теги изменились), уходят.
	for target, id := range pending {
		from := strings.SplitN(target, " → ", 2)[0]
		if kept[target] || (onlyFolders != nil && !onlyFolders[from]) {
			continue
		}
		_ = s.staging.MarkStatus(id, "obsolete")
	}
	return created, nil
}

func (s *LibraryLayoutService) createProposal(target string, proposal LayoutProposal) (int64, error) {
	proposed, err := json.Marshal(proposal)
	if err != nil {
		return 0, err
	}
	current, _ := json.Marshal(map[string]any{"folder": proposal.From, "files": len(proposal.Moves)})
	return s.staging.CreateProposal(db.StagingChangeRecord{
		Scope: "folder", TargetID: target, FolderPath: proposal.From, ChangeType: FileMoveChangeType,
		Confidence: 100, CurrentJSON: string(current), ProposedJSON: string(proposed),
	})
}

// layoutPlanner вычисляет места и кэширует содержимое папок на время одной проверки.
type layoutPlanner struct {
	roots    []LayoutRoot
	listings map[string][]os.DirEntry
	years    map[string]int // альбом → год для имени новой папки
}

func newLayoutPlanner(roots []LayoutRoot) *layoutPlanner {
	return &layoutPlanner{roots: roots, listings: map[string][]os.DirEntry{}, years: map[string]int{}}
}

// noteYear запоминает самый ранний год альбома: у треков одного альбома год может различаться
// (переиздания), а папка должна быть одна.
func (p *layoutPlanner) noteYear(row db.LayoutTrack) {
	if row.Year < 1000 || row.Year > 9999 {
		return
	}
	artist := strings.TrimSpace(row.AlbumArtist)
	if artist == "" || IsPlaceholderArtist(artist) {
		artist = strings.TrimSpace(row.Artist)
	}
	key := albumYearKey(artist, row.Album)
	if y := p.years[key]; y == 0 || row.Year < y {
		p.years[key] = row.Year
	}
}

func albumYearKey(artist, album string) string { return layoutKey(artist) + "\x00" + layoutKey(album) }

// albumFolderName — имя новой папки альбома: «Альбом (1988)», без года — просто «Альбом».
func albumFolderName(album string, year int) string {
	if year <= 0 {
		return SanitizePathComponent(album, 0)
	}
	suffix := " (" + strconv.Itoa(year) + ")"
	if strings.Contains(album, strings.TrimSpace(suffix)) {
		return SanitizePathComponent(album, 0) // год уже есть в названии альбома
	}
	return SanitizePathComponent(album, maxLayoutComponentBytes-len(suffix)) + suffix
}

func (p *layoutPlanner) list(dir string) []os.DirEntry {
	if entries, ok := p.listings[dir]; ok {
		return entries
	}
	entries, err := os.ReadDir(dir)
	if err != nil || len(entries) > maxLayoutDirEntries {
		entries = nil
	}
	p.listings[dir] = entries
	return entries
}

func within(parent, path string) bool {
	return path == parent || strings.HasPrefix(path, parent+string(filepath.Separator))
}

// place находит место трека. nil — трек вне библиотек или в папке-копии.
func (p *layoutPlanner) place(row db.LayoutTrack, path string, blocked bool) *layoutTrack {
	var root *LayoutRoot
	for i := range p.roots {
		r := &p.roots[i]
		if r.Root != "" && within(r.Library, path) && (root == nil || len(r.Library) > len(root.Library)) {
			root = r
		}
	}
	if root == nil || IsCopyPath(strings.TrimPrefix(path, root.Library)) {
		return nil
	}
	t := &layoutTrack{LayoutTrack: row, path: path, library: root.Library, root: root.Root}
	t.artist = strings.TrimSpace(row.AlbumArtist)
	if t.artist == "" || IsPlaceholderArtist(t.artist) {
		t.artist = strings.TrimSpace(row.Artist)
	}
	t.album = strings.TrimSpace(row.Album)
	t.blocked = blocked
	switch {
	case blocked:
		t.skip = "ждёт решения по тегам"
	case t.artist == "" || IsPlaceholderArtist(t.artist) || t.album == "" || IsPlaceholderAlbum(t.album):
		t.skip = "нет исполнителя или альбома в тегах"
	case SanitizePathComponent(t.artist, 0) == "" || SanitizePathComponent(t.album, 0) == "":
		t.skip = "из тегов не получается имя папки"
	}
	if t.skip != "" {
		return t
	}
	if p.placedCorrectly(t) {
		t.targetDir = filepath.Dir(path)
		return t
	}
	artistDir := p.findChild(t.root, func(name string) bool { return artistFolderMatches(name, row.AlbumArtist, row.Artist) })
	if artistDir == "" {
		artistDir = filepath.Join(t.root, SanitizePathComponent(t.artist, 0))
	}
	albumDir := p.findChild(artistDir, func(name string) bool { return albumFolderMatches(name, t.album, t.artist, row.Year) })
	if albumDir == "" {
		albumDir = filepath.Join(artistDir, albumFolderName(t.album, p.years[albumYearKey(t.artist, t.album)]))
	}
	t.targetDir = albumDir
	return t
}

// placedCorrectly — трек уже в «Исполнитель/Альбом» (или «Исполнитель/Альбом/CD1») под корнем.
func (p *layoutPlanner) placedCorrectly(t *layoutTrack) bool {
	albumDir := filepath.Dir(t.path)
	if discFolderPattern.MatchString(filepath.Base(albumDir)) {
		albumDir = filepath.Dir(albumDir)
	}
	artistDir := filepath.Dir(albumDir)
	return filepath.Dir(artistDir) == t.root &&
		artistFolderMatches(filepath.Base(artistDir), t.AlbumArtist, t.Artist) &&
		albumFolderMatches(filepath.Base(albumDir), t.album, t.artist, t.Year)
}

func (p *layoutPlanner) findChild(dir string, match func(string) bool) string {
	for _, entry := range p.list(dir) {
		if entry.IsDir() && !strings.HasPrefix(entry.Name(), ".") && match(entry.Name()) {
			return filepath.Join(dir, entry.Name())
		}
	}
	return ""
}

// folderProposals собирает предложения для одной исходной папки: одно на каждый целевой альбом.
func (p *layoutPlanner) folderProposals(folder string, tracks []*layoutTrack) []LayoutProposal {
	multiDisc := map[string]bool{}
	for _, t := range tracks {
		if t.skip == "" && (t.DiscNumber > 1 || t.DiscTotal > 1) {
			multiDisc[t.targetDir] = true
		}
	}
	type pending struct {
		track *layoutTrack
		name  string
	}
	var moving []pending
	targets := map[string]bool{}
	anySkipped := false
	for _, t := range tracks {
		if t.blocked {
			return nil // по тегам папки ещё не решено: после решения место может измениться
		}
		if t.skip != "" {
			anySkipped = true
			continue
		}
		base := filepath.Base(t.path)
		name := base
		ext := filepath.Ext(base)
		sameDir := t.targetDir == folder
		if !sameDir || !fileNameHasTitle(strings.TrimSuffix(base, ext), t.Title) {
			if built := trackFileName(t.LayoutTrack, multiDisc[t.targetDir], ext); built != "" {
				name = built
			}
		}
		if sameDir && name == base {
			continue
		}
		targets[t.targetDir] = true
		moving = append(moving, pending{track: t, name: name})
	}
	if len(moving) == 0 {
		return nil
	}
	// Папка переезжает целиком, если все её треки едут в один альбом, а других треков и папок с треками в ней нет.
	whole := !anySkipped && len(targets) == 1 && len(moving) == len(tracks) && moving[0].track.targetDir != folder &&
		p.onlyKnownAudio(folder, len(tracks))

	byTarget := map[string]*LayoutProposal{}
	planned := map[string]bool{}
	sidecarUsed := map[string]bool{}
	add := func(proposal *LayoutProposal, from, to, trackID string) bool {
		key := strings.ToLower(to)
		if planned[key] {
			proposal.Skipped = append(proposal.Skipped, LayoutSkip{From: from, Reason: "другой файл переносится под тем же именем"})
			return false
		}
		if reason := targetConflict(from, to); reason != "" {
			proposal.Skipped = append(proposal.Skipped, LayoutSkip{From: from, Reason: reason})
			return false
		}
		planned[key] = true
		proposal.Moves = append(proposal.Moves, LayoutMove{From: from, To: to, TrackID: trackID})
		return true
	}
	for _, m := range moving {
		t := m.track
		proposal := byTarget[t.targetDir]
		if proposal == nil {
			proposal = &LayoutProposal{Root: t.root, StopDir: t.library, From: folder, To: t.targetDir, Artist: t.artist, Album: t.album, Whole: whole}
			byTarget[t.targetDir] = proposal
		}
		to := filepath.Join(t.targetDir, m.name)
		if !add(proposal, t.path, to, t.ID) {
			continue
		}
		// Файлы с тем же именем (текст .lrc и т. п.) едут вместе с треком и переименовываются так же.
		oldBase := strings.TrimSuffix(filepath.Base(t.path), filepath.Ext(t.path))
		newBase := strings.TrimSuffix(m.name, filepath.Ext(m.name))
		for _, entry := range p.list(folder) {
			name := entry.Name()
			ext := filepath.Ext(name)
			if !entry.Type().IsRegular() || security.IsAudioFile(name) || strings.TrimSuffix(name, ext) != oldBase {
				continue
			}
			from := filepath.Join(folder, name)
			sidecarUsed[from] = true
			add(proposal, from, filepath.Join(t.targetDir, newBase+ext), "")
		}
	}
	if whole {
		proposal := byTarget[moving[0].track.targetDir]
		p.addFolderFiles(proposal, folder, "", sidecarUsed, add)
	}

	out := make([]LayoutProposal, 0, len(byTarget))
	for _, proposal := range byTarget {
		if len(proposal.Moves) == 0 {
			continue
		}
		if len(proposal.Moves) > db.MaxFileMoveItems {
			logger.Warn("[LAYOUT] В папке %q слишком много файлов для одного переноса", folder)
			continue
		}
		proposal.Reason = layoutReason(*proposal)
		out = append(out, *proposal)
	}
	sort.Slice(out, func(i, j int) bool { return out[i].To < out[j].To })
	return out
}

// addFolderFiles добавляет остальные файлы папки (обложки, сканы, буклеты) с теми же относительными путями.
func (p *layoutPlanner) addFolderFiles(proposal *LayoutProposal, folder, rel string, used map[string]bool, add func(*LayoutProposal, string, string, string) bool) {
	dir := filepath.Join(folder, rel)
	for _, entry := range p.list(dir) {
		name := entry.Name()
		from := filepath.Join(dir, name)
		if strings.HasPrefix(name, ".") || used[from] {
			continue
		}
		if entry.IsDir() {
			p.addFolderFiles(proposal, folder, filepath.Join(rel, name), used, add)
			continue
		}
		if !entry.Type().IsRegular() || (rel == "" && security.IsAudioFile(name)) {
			continue
		}
		if len(proposal.Moves) >= db.MaxFileMoveItems {
			return
		}
		to := filepath.Join(proposal.To, rel, name)
		if _, err := os.Lstat(to); err == nil {
			continue // в альбоме уже есть такой файл (например, обложка): оставляем свой
		}
		add(proposal, from, to, "")
	}
}

// onlyKnownAudio — в папке ровно столько треков, сколько знает медиатека, и нет вложенных папок с треками.
func (p *layoutPlanner) onlyKnownAudio(folder string, known int) bool {
	audio := 0
	for _, entry := range p.list(folder) {
		name := entry.Name()
		if strings.HasPrefix(name, ".") {
			continue
		}
		if entry.Type()&os.ModeSymlink != 0 {
			return false
		}
		if entry.IsDir() {
			if p.hasAudio(filepath.Join(folder, name), 0) {
				return false
			}
			continue
		}
		if security.IsAudioFile(name) {
			audio++
		}
	}
	return audio == known
}

func (p *layoutPlanner) hasAudio(dir string, depth int) bool {
	if depth > 3 {
		return true
	}
	for _, entry := range p.list(dir) {
		if entry.IsDir() && p.hasAudio(filepath.Join(dir, entry.Name()), depth+1) {
			return true
		}
		if entry.Type().IsRegular() && security.IsAudioFile(entry.Name()) {
			return true
		}
	}
	return false
}

// targetConflict объясняет, почему файл нельзя положить по целевому пути; пусто — можно.
func targetConflict(from, to string) string {
	info, err := os.Lstat(to)
	if err != nil {
		return ""
	}
	if os.SameFile(statOrNil(from), info) {
		return "" // другое написание того же имени на нечувствительной к регистру системе
	}
	if !info.Mode().IsRegular() {
		return "в папке назначения уже есть папка или ссылка с таким именем"
	}
	if src, err := os.Lstat(from); err == nil && src.Size() == info.Size() && sameContent(from, to) {
		return "в папке назначения уже лежит точно такой же файл"
	}
	return "в папке назначения уже есть другой файл с таким именем"
}

func statOrNil(path string) os.FileInfo {
	info, err := os.Lstat(path)
	if err != nil {
		return nil
	}
	return info
}

func sameContent(a, b string) bool {
	ha, errA := fileSHA256(a)
	hb, errB := fileSHA256(b)
	return errA == nil && errB == nil && ha == hb
}

func fileSHA256(path string) (string, error) {
	f, err := os.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err := io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

func layoutReason(p LayoutProposal) string {
	rel, err := filepath.Rel(p.Root, p.To)
	if err != nil || strings.HasPrefix(rel, "..") {
		rel = p.To
	}
	if p.From == p.To {
		return "Имена файлов не говорят, что это за треки"
	}
	return "Файлы лежат не в папке «Исполнитель/Альбом»: " + rel
}

// PendingMoveFor сообщает, ждёт ли трек переноса: обложку тогда ищут уже для новой папки.
func (s *LibraryLayoutService) PendingMoveFor(ctx context.Context, trackID string) bool {
	track, err := s.tracks.GetByID(trackID)
	if err != nil || track.FolderPath == "" {
		return false
	}
	raws, err := s.staging.PendingProposalsInFolder(ctx, FileMoveChangeType, track.FolderPath)
	if err != nil {
		return false
	}
	for _, raw := range raws {
		var proposal LayoutProposal
		if json.Unmarshal([]byte(raw), &proposal) != nil {
			continue
		}
		for _, move := range proposal.Moves {
			if move.TrackID == trackID {
				return true
			}
		}
	}
	return false
}
