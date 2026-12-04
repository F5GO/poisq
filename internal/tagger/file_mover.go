package tagger

// Данный файл file_mover.go переносит файлы медиатеки по подтверждённому предложению file_move.
// Перенос идёт копированием, исходники удаляются последними:
//  1. сняв с каждого исходника размер и SHA-256, копируем его во временный файл рядом с целью, fsync;
//  2. перечитываем копию с диска и сверяем SHA-256 с исходником; только совпавшая копия получает имя
//     (жёсткой ссылкой, которая не перезаписывает существующий файл);
//  3. одной транзакцией записываем в базу новые пути треков и статус исправления;
//  4. удаляем исходники и опустевшие папки.
// Журнал file_moves позволяет после сбоя откатить копирование или довести удаление; отмена — тот же перенос назад.

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
	"github.com/F5GO/poisq/internal/metadata"
	"github.com/F5GO/poisq/internal/security"
)

// freeSpaceReserve — запас места сверх размера копий.
const freeSpaceReserve = 64 << 20

var (
	ErrMoveConflict = errors.New("в папке назначения уже есть файл с таким именем")
	ErrMoveChanged  = errors.New("файлы изменились после проверки медиатеки: проверьте её заново")
)

// FileMover выполняет переносы по одному за раз.
type FileMover struct {
	guard   *security.PathGuard
	staging *db.StagingRepository
	tracks  *db.TrackRepository
	moves   *db.FileMoveRepository
	mu      sync.Mutex
	// freeSpace можно подменить в тестах.
	freeSpace func(dir string) (uint64, error)
}

func NewFileMover(guard *security.PathGuard, staging *db.StagingRepository, tracks *db.TrackRepository) *FileMover {
	return &FileMover{guard: guard, staging: staging, tracks: tracks, moves: staging.FileMoveRepository(), freeSpace: availableBytes}
}

// Apply выполняет ожидающее предложение file_move.
func (m *FileMover) Apply(ctx context.Context, rec *db.StagingChangeRecord) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	var proposal metadata.LayoutProposal
	if err := json.Unmarshal([]byte(rec.ProposedJSON), &proposal); err != nil || len(proposal.Moves) == 0 || len(proposal.Moves) > db.MaxFileMoveItems {
		return fmt.Errorf("некорректное предложение переноса")
	}
	stopDir, err := m.guard.ValidateTarget(proposal.StopDir, false)
	if err != nil {
		return err
	}
	pairs := make([]db.FileMoveItem, 0, len(proposal.Moves))
	for _, move := range proposal.Moves {
		if move.TrackID != "" {
			// Трек должен лежать там же, где его видела проверка: иначе план устарел.
			track, err := m.tracks.GetByID(move.TrackID)
			if err != nil {
				return m.obsolete(rec, ErrMoveChanged)
			}
			if current, err := m.guard.ValidateTarget(track.FilePath, false); err != nil || current != filepath.Clean(move.From) {
				return m.obsolete(rec, ErrMoveChanged)
			}
		}
		pairs = append(pairs, db.FileMoveItem{From: filepath.Clean(move.From), To: filepath.Clean(move.To), TrackID: move.TrackID})
	}
	plan, err := m.prepare(pairs, stopDir)
	if err != nil {
		if errors.Is(err, ErrMoveChanged) {
			return m.obsolete(rec, err)
		}
		return err
	}
	plan.CleanupDirs = cleanupCandidates(plan.Files, stopDir)
	if err := m.moves.Start(ctx, rec.ID, db.FileMoveForward, plan); err != nil {
		return err
	}
	return m.run(ctx, rec.ID, db.FileMoveForward, plan)
}

// Undo возвращает файлы на прежние места тем же способом: копия, сверка, удаление.
func (m *FileMover) Undo(ctx context.Context, rec *db.StagingChangeRecord) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	move, err := m.moves.Get(ctx, rec.ID)
	if err != nil {
		return fmt.Errorf("журнал переноса не найден: %w", err)
	}
	if move.Direction != db.FileMoveForward || move.Phase != "done" {
		return fmt.Errorf("перенос ещё не завершён (%s)", move.Phase)
	}
	pairs := make([]db.FileMoveItem, 0, len(move.Plan.Files))
	for _, item := range move.Plan.Files {
		pairs = append(pairs, db.FileMoveItem{From: item.To, To: item.From, TrackID: item.TrackID})
	}
	// После переноса в файлы могли записать теги: размер и SHA-256 снимаются заново.
	plan, err := m.prepare(pairs, move.Plan.StopDir)
	if err != nil {
		return err
	}
	cleanup := append([]string(nil), move.Plan.CreatedDirs...)
	sort.Sort(sort.Reverse(sort.StringSlice(cleanup)))
	plan.CleanupDirs = cleanup
	if err := m.moves.Start(ctx, rec.ID, db.FileMoveBackward, plan); err != nil {
		return err
	}
	return m.run(ctx, rec.ID, db.FileMoveBackward, plan)
}

// Recover доводит или откатывает переносы, прерванные сбоем.
func (m *FileMover) Recover(ctx context.Context) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	unfinished, err := m.moves.ListUnfinished(ctx)
	if err != nil {
		return err
	}
	for _, move := range unfinished {
		plan := move.Plan
		if move.Phase == "copying" {
			removeStrayTemps(plan)
			rollbackErr := m.rollbackCopies(&plan)
			if err := m.moves.SetPhase(ctx, move.ProposalID, "rolled_back", plan, fmt.Errorf("перенос прерван перезапуском")); err != nil {
				return err
			}
			if rollbackErr != nil {
				logger.Warn("[LAYOUT] Перенос #%d откатан не полностью: %v", move.ProposalID, rollbackErr)
			}
			continue
		}
		// deleting: копии проверены и записаны в базу — удаляем исходники.
		m.finishDeleting(ctx, move.ProposalID, &plan)
	}
	return nil
}

func (m *FileMover) obsolete(rec *db.StagingChangeRecord, cause error) error {
	_ = m.staging.MarkStatus(rec.ID, "obsolete")
	return cause
}

// prepare проверяет пути и снимает с исходников размер, SHA-256, права и время изменения.
func (m *FileMover) prepare(pairs []db.FileMoveItem, stopDir string) (db.FileMovePlan, error) {
	plan := db.FileMovePlan{StopDir: stopDir}
	targets := map[string]bool{}
	var total uint64
	for _, pair := range pairs {
		from, err := m.guard.ValidateTarget(pair.From, false)
		if err != nil {
			return plan, err
		}
		to, err := m.guard.ValidateTarget(pair.To, false)
		if err != nil {
			return plan, err
		}
		if from != pair.From || to != pair.To || !within(stopDir, from) || !within(stopDir, to) || from == to {
			return plan, fmt.Errorf("путь переноса вне медиатеки")
		}
		if err := noSymlinkedParents(stopDir, filepath.Dir(from)); err != nil {
			return plan, err
		}
		if err := noSymlinkedParents(stopDir, nearestExisting(filepath.Dir(to))); err != nil {
			return plan, err
		}
		key := strings.ToLower(to)
		if targets[key] {
			return plan, ErrMoveConflict
		}
		targets[key] = true
		info, err := os.Lstat(from)
		if err != nil || !info.Mode().IsRegular() {
			return plan, ErrMoveChanged
		}
		if _, err := os.Lstat(to); err == nil {
			return plan, fmt.Errorf("%w: %s", ErrMoveConflict, filepath.Base(to))
		}
		sum, size, err := hashFile(from)
		if err != nil {
			return plan, err
		}
		plan.Files = append(plan.Files, db.FileMoveItem{
			From: from, To: to, TrackID: pair.TrackID, Size: size, SHA256: sum,
			Mode: uint32(info.Mode().Perm()), ModTimeNS: info.ModTime().UnixNano(),
		})
		total += uint64(size)
	}
	if m.freeSpace != nil && len(plan.Files) > 0 {
		dir := nearestExisting(filepath.Dir(plan.Files[0].To))
		if free, err := m.freeSpace(dir); err == nil && free < total+freeSpaceReserve {
			return plan, fmt.Errorf("на диске не хватает места для копий: нужно %d МБ", (total+freeSpaceReserve)>>20)
		}
	}
	return plan, nil
}

// run выполняет перенос по плану, уже записанному в журнал с фазой copying.
func (m *FileMover) run(ctx context.Context, proposalID int64, direction string, plan db.FileMovePlan) error {
	fail := func(cause error) error {
		rollbackErr := m.rollbackCopies(&plan)
		_ = m.moves.SetPhase(context.Background(), proposalID, "rolled_back", plan, cause)
		if rollbackErr != nil {
			return fmt.Errorf("%v; откат копий не завершён: %w", cause, rollbackErr)
		}
		return cause
	}
	for i := range plan.Files {
		if err := ctx.Err(); err != nil {
			return fail(err)
		}
		item := &plan.Files[i]
		created, err := makeDirs(filepath.Dir(item.To), plan.StopDir)
		plan.CreatedDirs = append(plan.CreatedDirs, created...)
		if len(created) > 0 {
			// Созданные папки попадают в журнал до копирования: откат после сбоя их уберёт.
			if err := m.moves.SavePlan(ctx, proposalID, plan); err != nil {
				return fail(err)
			}
		}
		if err != nil {
			return fail(err)
		}
		if err := copyVerified(*item); err != nil {
			return fail(fmt.Errorf("%s: %w", filepath.Base(item.From), err))
		}
		item.Copied = true
		if err := m.moves.SavePlan(ctx, proposalID, plan); err != nil {
			return fail(err)
		}
	}
	changes := make([]db.TrackPathChange, 0, len(plan.Files))
	for _, item := range plan.Files {
		if item.TrackID != "" {
			changes = append(changes, db.TrackPathChange{TrackID: item.TrackID, Path: item.To})
		}
	}
	if err := m.moves.CommitCopied(ctx, proposalID, direction, plan, changes); err != nil {
		return fail(err)
	}
	if err := m.finishDeleting(context.Background(), proposalID, &plan); err != nil {
		// Новое расположение уже записано; исходники удалятся при следующем запуске.
		logger.Warn("[LAYOUT] Перенос #%d: исходники удалены не все: %v", proposalID, err)
	}
	return nil
}

// finishDeleting удаляет исходники, у которых проверенная копия на месте, и опустевшие папки.
func (m *FileMover) finishDeleting(ctx context.Context, proposalID int64, plan *db.FileMovePlan) error {
	var firstErr error
	for i := range plan.Files {
		item := &plan.Files[i]
		if item.Removed {
			continue
		}
		if err := removeSource(*item); err != nil {
			if firstErr == nil {
				firstErr = fmt.Errorf("%s: %w", filepath.Base(item.From), err)
			}
			continue
		}
		item.Removed = true
	}
	if firstErr != nil {
		_ = m.moves.SetPhase(ctx, proposalID, "deleting", *plan, firstErr)
		return firstErr
	}
	for _, dir := range plan.CleanupDirs {
		if removeIfEmpty(dir, plan.StopDir) {
			plan.RemovedDirs = append(plan.RemovedDirs, dir)
		}
	}
	return m.moves.SetPhase(ctx, proposalID, "done", *plan, nil)
}

// rollbackCopies удаляет сделанные копии (только совпадающие с исходником, пока исходник цел) и созданные папки.
func (m *FileMover) rollbackCopies(plan *db.FileMovePlan) error {
	var firstErr error
	for i := range plan.Files {
		item := &plan.Files[i]
		target, err := os.Lstat(item.To)
		if err != nil || !target.Mode().IsRegular() || target.Size() != item.Size {
			item.Copied = false
			continue
		}
		source, err := os.Lstat(item.From)
		if err != nil || source.Size() != item.Size || os.SameFile(source, target) {
			continue // без целого исходника копию не трогаем
		}
		if sum, _, err := hashFile(item.To); err != nil || sum != item.SHA256 {
			continue
		}
		if err := os.Remove(item.To); err != nil && firstErr == nil {
			firstErr = err
		}
		item.Copied = false
	}
	for i := len(plan.CreatedDirs) - 1; i >= 0; i-- {
		removeIfEmpty(plan.CreatedDirs[i], plan.StopDir)
	}
	plan.CreatedDirs = nil
	return firstErr
}

// copyVerified копирует файл во временный рядом с целью, сверяет записанное с исходником и даёт ему имя без перезаписи.
func copyVerified(item db.FileMoveItem) error {
	src, err := os.Open(item.From)
	if err != nil {
		return err
	}
	defer src.Close()
	opened, err := src.Stat()
	if err != nil {
		return err
	}
	linkInfo, err := os.Lstat(item.From)
	if err != nil || !os.SameFile(opened, linkInfo) || !opened.Mode().IsRegular() {
		return ErrMoveChanged
	}
	tmp, err := tempPath(filepath.Dir(item.To))
	if err != nil {
		return err
	}
	dst, err := os.OpenFile(tmp, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0o666) // до umask: наследование ACL папки
	if err != nil {
		return err
	}
	committed := false
	defer func() {
		if !committed {
			_ = os.Remove(tmp)
		}
	}()
	hash := sha256.New()
	written, err := io.Copy(dst, io.TeeReader(src, hash))
	if err == nil {
		err = dst.Sync()
	}
	if closeErr := dst.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	if written != item.Size || hex.EncodeToString(hash.Sum(nil)) != item.SHA256 {
		return ErrMoveChanged // исходник поменялся во время копирования
	}
	// Сверяем то, что действительно легло на диск.
	sum, size, err := hashFile(tmp)
	if err != nil {
		return err
	}
	if size != item.Size || sum != item.SHA256 {
		return fmt.Errorf("копия не совпала с исходником")
	}
	if err := security.KeepMode(tmp, fs.FileMode(item.Mode)); err != nil {
		return err
	}
	security.AdoptOwner(tmp, item.From) // копия остаётся за владельцем исходника, а не за root
	if item.ModTimeNS > 0 {
		mtime := time.Unix(0, item.ModTimeNS)
		_ = os.Chtimes(tmp, mtime, mtime)
	}
	if err := linkNoReplace(tmp, item.To); err != nil {
		return err
	}
	committed = true
	_ = os.Remove(tmp)
	return syncDir(filepath.Dir(item.To))
}

// linkNoReplace даёт копии имя, не затирая файл, появившийся по этому пути.
func linkNoReplace(tmp, target string) error {
	err := os.Link(tmp, target)
	if err == nil {
		return nil
	}
	if errors.Is(err, fs.ErrExist) {
		return ErrMoveConflict
	}
	// Файловая система без жёстких ссылок: переименование после проверки, что имя свободно.
	if _, statErr := os.Lstat(target); statErr == nil {
		return ErrMoveConflict
	}
	return os.Rename(tmp, target)
}

// removeSource удаляет исходник, если копия на месте и исходник не менялся после копирования.
func removeSource(item db.FileMoveItem) error {
	source, err := os.Lstat(item.From)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	target, err := os.Lstat(item.To)
	if err != nil || !target.Mode().IsRegular() || target.Size() != item.Size {
		return fmt.Errorf("копия не найдена, исходник оставлен")
	}
	if os.SameFile(source, target) {
		return nil
	}
	if !source.Mode().IsRegular() || source.Size() != item.Size || source.ModTime().UnixNano() != item.ModTimeNS {
		return fmt.Errorf("исходник изменился после копирования, оставлен")
	}
	if err := os.Remove(item.From); err != nil {
		return err
	}
	return syncDir(filepath.Dir(item.From))
}

// cleanupCandidates — исходные папки и их родители до корня библиотеки, сначала самые глубокие.
func cleanupCandidates(files []db.FileMoveItem, stopDir string) []string {
	seen := map[string]bool{}
	for _, item := range files {
		for dir := filepath.Dir(item.From); dir != stopDir && within(stopDir, dir); dir = filepath.Dir(dir) {
			if within(dir, item.To) {
				break // папка, в которую файл переезжает, не удаляется
			}
			seen[dir] = true
		}
	}
	out := make([]string, 0, len(seen))
	for dir := range seen {
		out = append(out, dir)
	}
	sort.Slice(out, func(i, j int) bool {
		if di, dj := strings.Count(out[i], string(filepath.Separator)), strings.Count(out[j], string(filepath.Separator)); di != dj {
			return di > dj
		}
		return out[i] < out[j]
	})
	return out
}

// removeIfEmpty удаляет папку, в которой не осталось ничего, кроме служебного мусора ОС.
func removeIfEmpty(dir, stopDir string) bool {
	if dir == stopDir || !within(stopDir, dir) {
		return false
	}
	info, err := os.Lstat(dir)
	if err != nil || !info.IsDir() {
		return false
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return false
	}
	for _, entry := range entries {
		if entry.IsDir() || !metadata.IsSystemLeftover(entry.Name()) {
			return false
		}
	}
	for _, entry := range entries {
		_ = os.Remove(filepath.Join(dir, entry.Name()))
	}
	return os.Remove(dir) == nil
}

// makeDirs создаёт недостающие папки (не выше stopDir) и возвращает созданные сверху вниз.
func makeDirs(dir, stopDir string) ([]string, error) {
	if !within(stopDir, dir) {
		return nil, fmt.Errorf("папка вне медиатеки")
	}
	var missing []string
	for current := dir; current != stopDir; current = filepath.Dir(current) {
		info, err := os.Lstat(current)
		if err == nil {
			if !info.IsDir() {
				return nil, fmt.Errorf("на месте папки %q лежит файл или ссылка", filepath.Base(current))
			}
			break
		}
		if !errors.Is(err, fs.ErrNotExist) {
			return nil, err
		}
		missing = append(missing, current)
	}
	var created []string
	for i := len(missing) - 1; i >= 0; i-- {
		if err := os.Mkdir(missing[i], 0o777); err != nil && !errors.Is(err, fs.ErrExist) {
			return created, err
		}
		security.AdoptDir(missing[i]) // права и владелец как у родительской папки
		created = append(created, missing[i])
	}
	return created, nil
}

// noSymlinkedParents запрещает переносить через ссылки на папки: путь мог бы увести за пределы медиатеки.
func noSymlinkedParents(stopDir, dir string) error {
	for current := dir; within(stopDir, current); current = filepath.Dir(current) {
		info, err := os.Lstat(current)
		if err != nil {
			return err
		}
		if info.Mode()&os.ModeSymlink != 0 {
			return fmt.Errorf("в пути есть ссылка на папку: перенос остановлен")
		}
		if current == stopDir {
			break
		}
	}
	return nil
}

func nearestExisting(dir string) string {
	for {
		if _, err := os.Lstat(dir); err == nil {
			return dir
		}
		parent := filepath.Dir(dir)
		if parent == dir {
			return dir
		}
		dir = parent
	}
}

// removeStrayTemps убирает временные копии, оставшиеся от прерванного переноса.
func removeStrayTemps(plan db.FileMovePlan) {
	seen := map[string]bool{}
	for _, item := range plan.Files {
		dir := filepath.Dir(item.To)
		if seen[dir] {
			continue
		}
		seen[dir] = true
		matches, _ := filepath.Glob(filepath.Join(dir, ".poisq_move_*"))
		for _, path := range matches {
			_ = os.Remove(path)
		}
	}
}

func tempPath(dir string) (string, error) {
	var b [8]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	return filepath.Join(dir, ".poisq_move_"+hex.EncodeToString(b[:])), nil
}

func syncDir(dir string) error {
	f, err := os.Open(dir)
	if err != nil {
		return err
	}
	defer f.Close()
	_ = f.Sync() // не все файловые системы умеют fsync папки; данные самих файлов уже на диске
	return nil
}

func within(parent, path string) bool {
	return path == parent || strings.HasPrefix(path, parent+string(filepath.Separator))
}

// MoveStatus — состояние переноса для Studio.
func (m *FileMover) MoveStatus(ctx context.Context, proposalID int64) (db.FileMove, error) {
	move, err := m.moves.Get(ctx, proposalID)
	if errors.Is(err, sql.ErrNoRows) {
		return move, nil
	}
	return move, err
}

const ownershipRepairSettingKey = "file_moves_ownership_repaired"

// RepairOwnership один раз отдаёт папкам и файлам прошлых переносов владельца и права соседних папок:
// до этого исправления сервис, работающий от root, создавал их от root, и пользователь не мог их менять.
func (m *FileMover) RepairOwnership(ctx context.Context) error {
	database := m.staging.Database()
	if done, _ := db.GetSetting(database, ownershipRepairSettingKey); done != "" {
		return nil
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	moves, err := m.moves.ListDoneForward(ctx)
	if err != nil {
		return err
	}
	repaired := 0
	for _, move := range moves {
		for _, dir := range move.Plan.CreatedDirs { // от верхней папки к вложенным
			if safe, err := m.guard.ValidateTarget(dir, false); err == nil {
				if info, err := os.Lstat(safe); err == nil && info.IsDir() {
					security.AdoptDir(safe)
					repaired++
				}
			}
		}
		for _, item := range move.Plan.Files {
			if safe, err := m.guard.ValidateTarget(item.To, false); err == nil {
				if info, err := os.Lstat(safe); err == nil && info.Mode().IsRegular() {
					security.AdoptOwner(safe, filepath.Dir(safe))
					repaired++
				}
			}
		}
	}
	if repaired > 0 {
		logger.Info("[LAYOUT] Владелец и права восстановлены у папок и файлов прошлых переносов: %d", repaired)
	}
	return db.SetSetting(database, ownershipRepairSettingKey, "1")
}
