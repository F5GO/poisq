// Package db отвечает за безопасное взаимодействие с базами данных SQLite (navidrome.db и poisq.db).
//
// Данный файл repo_jobs.go реализует персистентную очередь задач lyrics_jobs для фонового
// опроса провайдеров, валидации через Gemini и генерации караоке через Groq Whisper
// с поддержкой приоритетов, экспоненциальных повторов и ожидания квот API-ключей.
package db

import (
	"database/sql"
	"errors"
	"strings"
	"time"
)

// ErrNoPendingJobs возвращается, когда в очереди нет готовых к выполнению задач.
var ErrNoPendingJobs = errors.New("в очереди нет готовых к выполнению задач")

// LyricsJobRecord описывает одну фоновую задачу в таблице lyrics_jobs.
type LyricsJobRecord struct {
	ID           int64  `json:"id"`
	TrackID      string `json:"trackId"`
	JobType      string `json:"jobType"`      // "tournament", "ai_consensus", "whisper_karaoke", "full_pipeline"
	Priority     int    `json:"priority"`     // 10 = ручной / приоритетный запуск, 1 = фоновый скан
	Status       string `json:"status"`       // "pending", "running", "waiting_quota", "done", "not_found", "failed"
	AttemptCount int    `json:"attemptCount"` // Число попыток
	NextRetryAt  int64  `json:"nextRetryAt"`  // Unix timestamp следующей попытки
	ErrorLog     string `json:"errorLog"`     // Текст последней ошибки
	UpdatedAt    int64  `json:"updatedAt"`
	CreatedAt    int64  `json:"createdAt"`
	Resumed      bool   `json:"-"` // задача продолжена после ожидания лимита ИИ
}

// JobRepository управляет персистентной очередью задач lyrics_jobs.
type JobRepository struct {
	db *sql.DB
}

// NewJobRepository создает новый экземпляр репозитория очереди задач.
func NewJobRepository(db *sql.DB) *JobRepository {
	return &JobRepository{db: db}
}

// Enqueue ставит трек в очередь (или повышает его приоритет и сбрасывает статус в pending, если он уже есть).
func (r *JobRepository) Enqueue(trackID string, jobType string, priority int) error {
	now := time.Now().Unix()
	if jobType == "" {
		jobType = "full_pipeline"
	}
	_, err := r.db.Exec(`
		INSERT INTO lyrics_jobs (track_id, job_type, priority, status, attempt_count, next_retry_at, error_log, updated_at, created_at)
		VALUES (?, ?, ?, 'pending', 0, 0, '', ?, ?)
		ON CONFLICT(track_id) DO UPDATE SET
			job_type = excluded.job_type,
			priority = MAX(lyrics_jobs.priority, excluded.priority),
			status = 'pending',
			attempt_count = 0,
			next_retry_at = 0,
			error_log = '',
			updated_at = excluded.updated_at,
			created_at = excluded.created_at
	`, trackID, jobType, priority, now, now)
	return err
}

// activeJobStatuses — задача ещё в работе: повторная постановка сбросила бы её ход или снятую пользователем паузу.
const activeJobStatuses = "('pending', 'running', 'waiting_quota', 'paused')"

// EnqueueMany ставит в очередь треки одной транзакцией, не трогая уже идущие задачи. Возвращает число поставленных.
func (r *JobRepository) EnqueueMany(trackIDs []string, jobType string, priority int) (int, error) {
	tx, err := r.db.Begin()
	if err != nil {
		return 0, err
	}
	defer tx.Rollback()
	stmt, err := tx.Prepare(`
		INSERT INTO lyrics_jobs (track_id, job_type, priority, status, attempt_count, next_retry_at, error_log, updated_at, created_at)
		VALUES (?, ?, ?, 'pending', 0, 0, '', ?, ?)
		ON CONFLICT(track_id) DO UPDATE SET
			job_type = excluded.job_type, priority = excluded.priority, status = 'pending',
			attempt_count = 0, next_retry_at = 0, error_log = '', updated_at = excluded.updated_at, created_at = excluded.created_at
		WHERE lyrics_jobs.status NOT IN ` + activeJobStatuses)
	if err != nil {
		return 0, err
	}
	defer stmt.Close()
	now := time.Now().Unix()
	queued := 0
	for _, id := range trackIDs {
		res, err := stmt.Exec(id, jobType, priority, now, now)
		if err != nil {
			return 0, err
		}
		n, err := res.RowsAffected()
		if err != nil {
			return 0, err
		}
		queued += int(n)
	}
	return queued, tx.Commit()
}

// ActiveByTracks возвращает тип незавершённой задачи для каждого из треков.
func (r *JobRepository) ActiveByTracks(trackIDs []string) (map[string]string, error) {
	out := map[string]string{}
	if len(trackIDs) == 0 {
		return out, nil
	}
	args := make([]any, len(trackIDs))
	for i, id := range trackIDs {
		args[i] = id
	}
	rows, err := r.db.Query(`SELECT track_id, job_type FROM lyrics_jobs WHERE status IN `+activeJobStatuses+
		` AND track_id IN (?`+strings.Repeat(",?", len(trackIDs)-1)+`)`, args...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var id, jobType string
		if err := rows.Scan(&id, &jobType); err != nil {
			return nil, err
		}
		out[id] = jobType
	}
	return out, rows.Err()
}

// ClaimNext атомарно выбирает следующую готовую задачу с наивысшим приоритетом и переводит её в running.
func (r *JobRepository) ClaimNext(nowUnix int64) (*LyricsJobRecord, error) {
	var j LyricsJobRecord
	err := r.db.QueryRow(`
		SELECT id, track_id, job_type, priority, status, attempt_count, next_retry_at, error_log, updated_at, created_at
		FROM lyrics_jobs
		WHERE status IN ('pending', 'waiting_quota') AND next_retry_at <= ?
		ORDER BY priority DESC, id ASC
		LIMIT 1
	`, nowUnix).Scan(
		&j.ID, &j.TrackID, &j.JobType, &j.Priority, &j.Status,
		&j.AttemptCount, &j.NextRetryAt, &j.ErrorLog, &j.UpdatedAt, &j.CreatedAt,
	)
	if err != nil {
		if errors.Is(err, sql.ErrNoRows) {
			return nil, ErrNoPendingJobs
		}
		return nil, err
	}

	_, err = r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'running', attempt_count = attempt_count + 1, updated_at = ?
		WHERE id = ?
	`, nowUnix, j.ID)
	if err != nil {
		return nil, err
	}
	j.Resumed = j.Status == "waiting_quota"
	j.Status = "running"
	j.AttemptCount++
	j.UpdatedAt = nowUnix
	return &j, nil
}

// MarkDone помечает задачу успешно выполненной. Если за время работы трек поставили в очередь заново, новая постановка остаётся.
func (r *JobRepository) MarkDone(id int64) error {
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'done', error_log = '', updated_at = ?
		WHERE id = ? AND status = 'running'
	`, time.Now().Unix(), id)
	return err
}

// RequeueOrphaned возвращает в очередь задачи, брошенные остановкой процесса посреди работы. Вызывать до старта обработчика.
// Задача, на которой процесс падал уже maxAttempts раз, становится failed: иначе она роняет сервис при каждом перезапуске.
func (r *JobRepository) RequeueOrphaned(maxAttempts int) (int64, error) {
	res, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = CASE WHEN attempt_count >= ? THEN 'failed' ELSE 'pending' END,
		    error_log = CASE WHEN attempt_count >= ? THEN 'Процесс завершался во время обработки задачи (попыток: ' || attempt_count || ')' ELSE error_log END,
		    updated_at = ?
		WHERE status = 'running'
	`, maxAttempts, maxAttempts, time.Now().Unix())
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// UpdateProgress обновляет описание текущего активного этапа задачи во время выполнения.
func (r *JobRepository) UpdateProgress(id int64, stepMsg string) error {
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET error_log = ?, updated_at = ?
		WHERE id = ? AND status = 'running'
	`, stepMsg, time.Now().Unix(), id)
	return err
}

// MarkWaitingQuota откладывает задачу до восстановления лимита. refund возвращает попытку, потраченную на взятие задачи в работу.
// Если за время работы трек поставили в очередь заново, новая постановка остаётся.
func (r *JobRepository) MarkWaitingQuota(id int64, retryAtUnix int64, reason string, refund bool) error {
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'waiting_quota', next_retry_at = ?, error_log = ?, updated_at = ?,
		    attempt_count = CASE WHEN ? THEN MAX(attempt_count - 1, 0) ELSE attempt_count END
		WHERE id = ? AND status = 'running'
	`, retryAtUnix, reason, time.Now().Unix(), refund, id)
	return err
}

// ReleaseWaiting сразу возвращает в работу задачи, ждущие лимита: например, когда добавили новый ключ.
func (r *JobRepository) ReleaseWaiting() error {
	_, err := r.db.Exec(`UPDATE lyrics_jobs SET next_retry_at = 0 WHERE status = 'waiting_quota'`)
	return err
}

// CountWaiting возвращает число задач, ждущих лимита ИИ.
func (r *JobRepository) CountWaiting() (int, error) {
	var n int
	err := r.db.QueryRow(`SELECT COUNT(*) FROM lyrics_jobs WHERE status = 'waiting_quota'`).Scan(&n)
	return n, err
}

// MarkRetryOrFailed планирует повторную попытку (до maxAttempts) или переводит задачу в failed.
func (r *JobRepository) MarkRetryOrFailed(id int64, attempt int, maxAttempts int, errMsg string) error {
	now := time.Now().Unix()
	if attempt >= maxAttempts {
		_, err := r.db.Exec(`
			UPDATE lyrics_jobs
			SET status = 'failed', error_log = ?, updated_at = ?
			WHERE id = ? AND status = 'running'
		`, errMsg, now, id)
		return err
	}

	backoffSec := int64(15 * attempt * attempt)
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'pending', next_retry_at = ?, error_log = ?, updated_at = ?
		WHERE id = ? AND status = 'running'
	`, now+backoffSec, errMsg, now, id)
	return err
}

// MarkNotFound завершает задачу, для которой текста нет ни в одном источнике: это результат, а не сбой, повторять её незачем.
func (r *JobRepository) MarkNotFound(id int64, message string) error {
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'not_found', error_log = ?, updated_at = ?
		WHERE id = ? AND status = 'running'
	`, message, time.Now().Unix(), id)
	return err
}

// ListRecent возвращает последние задачи очереди для мониторинга в веб-интерфейсе.
func (r *JobRepository) ListRecent(limit int) ([]LyricsJobRecord, error) {
	if limit <= 0 || limit > 200 {
		limit = 50
	}
	rows, err := r.db.Query(`
		SELECT id, track_id, job_type, priority, status, attempt_count, next_retry_at, error_log, updated_at, created_at
		FROM lyrics_jobs
		ORDER BY updated_at DESC, id DESC
		LIMIT ?
	`, limit)
	if err != nil {
		return nil, err
	}
	defer rows.Close()

	var list []LyricsJobRecord
	for rows.Next() {
		var j LyricsJobRecord
		if err := rows.Scan(
			&j.ID, &j.TrackID, &j.JobType, &j.Priority, &j.Status,
			&j.AttemptCount, &j.NextRetryAt, &j.ErrorLog, &j.UpdatedAt, &j.CreatedAt,
		); err != nil {
			return nil, err
		}
		list = append(list, j)
	}
	return list, rows.Err()
}

// GetByTrack возвращает задачу трека (у трека не больше одной задачи); sql.ErrNoRows — задачи нет.
func (r *JobRepository) GetByTrack(trackID string) (*LyricsJobRecord, error) {
	var j LyricsJobRecord
	err := r.db.QueryRow(`
		SELECT id, track_id, job_type, priority, status, attempt_count, next_retry_at, error_log, updated_at, created_at
		FROM lyrics_jobs
		WHERE track_id = ?
	`, trackID).Scan(
		&j.ID, &j.TrackID, &j.JobType, &j.Priority, &j.Status,
		&j.AttemptCount, &j.NextRetryAt, &j.ErrorLog, &j.UpdatedAt, &j.CreatedAt,
	)
	if err != nil {
		return nil, err
	}
	return &j, nil
}

// GetByID возвращает задачу по ее идентификатору ID.
func (r *JobRepository) GetByID(id int64) (*LyricsJobRecord, error) {
	var j LyricsJobRecord
	err := r.db.QueryRow(`
		SELECT id, track_id, job_type, priority, status, attempt_count, next_retry_at, error_log, updated_at, created_at
		FROM lyrics_jobs
		WHERE id = ?
	`, id).Scan(
		&j.ID, &j.TrackID, &j.JobType, &j.Priority, &j.Status,
		&j.AttemptCount, &j.NextRetryAt, &j.ErrorLog, &j.UpdatedAt, &j.CreatedAt,
	)
	if err != nil {
		return nil, err
	}
	return &j, nil
}

// PauseJob ставит конкретную задачу на паузу (переводит статус в paused).
func (r *JobRepository) PauseJob(id int64) error {
	now := time.Now().Unix()
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'paused', updated_at = ?
		WHERE id = ?
	`, now, id)
	return err
}

// ResumeJob возобновляет задачу из паузы (переводит в pending с немедленной готовностью).
func (r *JobRepository) ResumeJob(id int64) error {
	now := time.Now().Unix()
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'pending', next_retry_at = 0, updated_at = ?
		WHERE id = ?
	`, now, id)
	return err
}

// RetryJob сбрасывает счетчики и перезапускает задачу с наивысшим приоритетом.
func (r *JobRepository) RetryJob(id int64) error {
	now := time.Now().Unix()
	_, err := r.db.Exec(`
		UPDATE lyrics_jobs
		SET status = 'pending', attempt_count = 0, next_retry_at = 0, error_log = '', updated_at = ?
		WHERE id = ?
	`, now, id)
	return err
}

// DeleteJob удаляет задачу из персистентной таблицы очереди.
func (r *JobRepository) DeleteJob(id int64) error {
	_, err := r.db.Exec(`DELETE FROM lyrics_jobs WHERE id = ?`, id)
	return err
}

// JobView — раздел страницы «Задачи».
type JobView string

const (
	JobsActive   JobView = "active"   // выполняются, ждут очереди или лимита, на паузе
	JobsProblems JobView = "problems" // не получилось или не нашлось
	JobsDone     JobView = "done"
)

var jobViews = map[JobView]struct{ where, order string }{
	JobsActive: {"j.status IN " + activeJobStatuses,
		"CASE j.status WHEN 'running' THEN 0 WHEN 'pending' THEN 1 WHEN 'waiting_quota' THEN 2 ELSE 3 END, j.priority DESC, j.id"},
	JobsProblems: {"j.status IN ('failed', 'not_found')", "j.updated_at DESC, j.id DESC"},
	JobsDone:     {"j.status = 'done'", "j.updated_at DESC, j.id DESC"},
}

// Valid сообщает, известен ли раздел.
func (v JobView) Valid() bool { _, ok := jobViews[v]; return ok }

// JobListItem — задача вместе с названием трека, чтобы показать её без загрузки медиатеки.
type JobListItem struct {
	LyricsJobRecord
	Title    string `json:"title"`
	Artist   string `json:"artist"`
	FilePath string `json:"filePath"`
}

// ListView возвращает страницу раздела задач.
func (r *JobRepository) ListView(view JobView, limit, offset int) ([]JobListItem, error) {
	v, ok := jobViews[view]
	if !ok {
		return nil, errors.New("неизвестный раздел задач")
	}
	rows, err := r.db.Query(`
		SELECT j.id, j.track_id, j.job_type, j.priority, j.status, j.attempt_count, j.next_retry_at, j.error_log, j.updated_at, j.created_at,
		       COALESCE(t.title, ''), COALESCE(t.artist, ''), COALESCE(t.file_path, '')
		FROM lyrics_jobs j LEFT JOIN tracks t ON t.id = j.track_id
		WHERE `+v.where+` ORDER BY `+v.order+` LIMIT ? OFFSET ?`, min(max(limit, 1), 200), max(offset, 0))
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	list := []JobListItem{}
	for rows.Next() {
		var j JobListItem
		if err := rows.Scan(&j.ID, &j.TrackID, &j.JobType, &j.Priority, &j.Status, &j.AttemptCount, &j.NextRetryAt, &j.ErrorLog,
			&j.UpdatedAt, &j.CreatedAt, &j.Title, &j.Artist, &j.FilePath); err != nil {
			return nil, err
		}
		list = append(list, j)
	}
	return list, rows.Err()
}

// CountViews возвращает число задач в каждом разделе и в каждом статусе.
func (r *JobRepository) CountViews() (views map[JobView]int, statuses map[string]int, err error) {
	rows, err := r.db.Query("SELECT status, COUNT(*) FROM lyrics_jobs GROUP BY status")
	if err != nil {
		return nil, nil, err
	}
	defer rows.Close()
	views, statuses = map[JobView]int{JobsActive: 0, JobsProblems: 0, JobsDone: 0}, map[string]int{}
	for rows.Next() {
		var status string
		var n int
		if err := rows.Scan(&status, &n); err != nil {
			return nil, nil, err
		}
		statuses[status] = n
		switch status {
		case "done":
			views[JobsDone] += n
		case "failed", "not_found":
			views[JobsProblems] += n
		default:
			views[JobsActive] += n
		}
	}
	return views, statuses, rows.Err()
}

// RetryProblems снова ставит в очередь задачи, завершившиеся сбоем. «Не найдено» — результат, его повторяют поштучно.
func (r *JobRepository) RetryProblems() (int64, error) {
	now := time.Now().Unix()
	res, err := r.db.Exec(`UPDATE lyrics_jobs SET status = 'pending', attempt_count = 0, next_retry_at = 0, error_log = '', updated_at = ?, created_at = ?
		WHERE status = 'failed'`, now, now)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// ClearDone убирает из истории завершённые задачи; сами тексты остаются.
func (r *JobRepository) ClearDone() (int64, error) {
	res, err := r.db.Exec(`DELETE FROM lyrics_jobs WHERE status = 'done'`)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}

// CancelPending снимает все задачи, которые ещё не начались, в том числе ждущие лимита и поставленные на паузу.
func (r *JobRepository) CancelPending() (int64, error) {
	res, err := r.db.Exec(`DELETE FROM lyrics_jobs WHERE status IN ('pending', 'waiting_quota', 'paused')`)
	if err != nil {
		return 0, err
	}
	return res.RowsAffected()
}
