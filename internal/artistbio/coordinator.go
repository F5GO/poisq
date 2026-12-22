package artistbio

import (
	"context"
	"database/sql"
	"fmt"
	"sync"
	"time"

	"github.com/F5GO/poisq/internal/db"
	"github.com/F5GO/poisq/internal/logger"
)

const defaultBiographyQueueSize = 100

type artistPipeline interface {
	Run(ctx context.Context, artist db.LibraryArtist) error
}

type Coordinator struct {
	store         *Store
	openNavDB     func() (*sql.DB, error)
	pipeline      artistPipeline
	queue         chan db.LibraryArtist
	jobTimeout    time.Duration
	startInterval time.Duration
	maxJobRetries int
	retryDelay    time.Duration
	limitPoll     time.Duration
	aiLimit       func() (time.Time, bool)
	dailyLimit    int // сколько биографий в сутки можно заказать без Studio; <0 — без предела

	mu      sync.Mutex
	waiters map[string]chan struct{}
}

func NewCoordinator(store *Store, openNavDB func() (*sql.DB, error), pipeline artistPipeline) (*Coordinator, error) {
	if store == nil || openNavDB == nil || pipeline == nil {
		return nil, fmt.Errorf("biography coordinator requires store, artist inventory, and pipeline")
	}
	coordinator := &Coordinator{
		store: store, openNavDB: openNavDB, pipeline: pipeline,
		queue: make(chan db.LibraryArtist, defaultBiographyQueueSize), jobTimeout: 150 * time.Second, dailyLimit: -1,
		startInterval: 20 * time.Second, maxJobRetries: 2, retryDelay: 15 * time.Second, limitPoll: 15 * time.Second,
		waiters: make(map[string]chan struct{}),
	}
	if _, err := store.RecoverStaleJobs(context.Background(), time.Now(), time.Now()); err != nil {
		return nil, err
	}
	return coordinator, nil
}

func (c *Coordinator) Start(ctx context.Context) {
	go c.run(ctx)
}

// Request validates the artist against Navidrome before quota-consuming work.
// The returned channel closes when the accepted/joined detached job finishes.
func (c *Coordinator) Request(ctx context.Context, artistID string, force bool) (<-chan struct{}, JobState, error) {
	if err := validateRequired("artist id", artistID, MaxProviderIDBytes); err != nil {
		return nil, JobState{}, err
	}
	database, err := c.openNavDB()
	if err != nil || database == nil {
		return nil, JobState{}, fmt.Errorf("artist inventory is unavailable")
	}
	artist, found, findErr := db.FindLibraryArtist(ctx, database, artistID)
	_ = database.Close()
	if findErr != nil || !found {
		return nil, JobState{}, fmt.Errorf("artist is not present in inventory")
	}
	c.mu.Lock()
	if existing := c.waiters[artist.ID]; existing != nil {
		c.mu.Unlock()
		state, _, _ := c.store.JobState(ctx, artist.ID)
		return existing, state, nil
	}
	c.mu.Unlock()
	if !force && c.dailyLimit >= 0 {
		if n, err := c.store.JobsRequestedSince(ctx, time.Now().Add(-24*time.Hour)); err != nil || n >= c.dailyLimit {
			done := make(chan struct{})
			close(done)
			state, _, _ := c.store.JobState(ctx, artist.ID)
			return done, state, err
		}
	}
	state, admitted, err := c.store.QueueJob(ctx, artist.ID, artist.Name, force, time.Now())
	if err != nil {
		return nil, JobState{}, err
	}
	c.mu.Lock()
	if existing := c.waiters[artist.ID]; existing != nil {
		c.mu.Unlock()
		return existing, state, nil
	}
	if !admitted {
		done := make(chan struct{})
		close(done)
		c.mu.Unlock()
		return done, state, nil
	}
	done := make(chan struct{})
	c.waiters[artist.ID] = done
	c.mu.Unlock()
	select {
	case c.queue <- artist:
		return done, state, nil
	default:
		_ = c.store.MarkJobRetryable(context.Background(), artist.ID, "queue_full", time.Now().Add(time.Minute), time.Now())
		c.finish(artist.ID)
		return done, state, fmt.Errorf("biography queue is full")
	}
}

func (c *Coordinator) run(ctx context.Context) {
	var lastStart time.Time
	for {
		select {
		case <-ctx.Done():
			return
		case artist := <-c.queue:
			if delay := c.startInterval - time.Since(lastStart); !lastStart.IsZero() && delay > 0 {
				timer := time.NewTimer(delay)
				select {
				case <-ctx.Done():
					timer.Stop()
					return
				case <-timer.C:
				}
			}
			lastStart = c.process(ctx, artist)
			c.finish(artist.ID)
		}
	}
}

func (c *Coordinator) finish(artistID string) {
	c.mu.Lock()
	if done := c.waiters[artistID]; done != nil {
		delete(c.waiters, artistID)
		close(done)
	}
	c.mu.Unlock()
}

// SetAILimit подключает источник сведений о лимите ИИ: пока он исчерпан, биографии ждут, а не завершаются ошибкой.
func (c *Coordinator) SetAILimit(limit func() (until time.Time, limited bool)) { c.aiLimit = limit }

// SetDailyLimit ограничивает биографии, заказанные просмотром артиста: их видит любой слушатель, а ключи ИИ платные.
// Ноль выключает такой заказ, из Studio биографии создаются без предела.
func (c *Coordinator) SetDailyLimit(n int) { c.dailyLimit = n }

// maxLimitedRuns ограничивает повторы артиста, если лимит исчерпывается на каждом из них.
const maxLimitedRuns = 10

// process строит одну биографию и возвращает время начала последней попытки. Попытки, прерванные лимитом ИИ, не считаются.
func (c *Coordinator) process(ctx context.Context, artist db.LibraryArtist) time.Time {
	var started time.Time
	limitedRuns := 0
	for attempt := 0; ; {
		if !c.awaitAI(ctx, artist) {
			return started
		}
		started = time.Now()
		jobCtx, cancel := context.WithTimeout(ctx, c.jobTimeout)
		err := c.pipeline.Run(jobCtx, artist)
		cancel()
		if ctx.Err() != nil {
			return started
		}
		if limitedRuns < maxLimitedRuns && c.interruptedByLimit(ctx, artist, err) {
			limitedRuns++
			continue
		}
		if err == nil || attempt >= c.maxJobRetries || safePipelineErrorReason(err) == "collector_empty" {
			return started
		}
		attempt++
		logger.Info("[BIO] artist_id=%q artist=%q retry=%d/%d after=%s error=%v", artist.ID, artist.Name, attempt, c.maxJobRetries, c.retryDelay, err)
		if !sleepContext(ctx, c.retryDelay) {
			return started
		}
	}
}

// interruptedByLimit отличает неудачу из-за лимита. «Данных нет» при исчерпанном лимите тоже не итог:
// без ИИ исполнитель мог просто не подтвердиться, поэтому задача возвращается в очередь.
func (c *Coordinator) interruptedByLimit(ctx context.Context, artist db.LibraryArtist, err error) bool {
	if c.aiLimit == nil {
		return false
	}
	if _, limited := c.aiLimit(); !limited {
		return false
	}
	if err != nil {
		return true
	}
	state, found, stateErr := c.store.JobState(ctx, artist.ID)
	if stateErr != nil || !found || state.Status != JobNoData {
		return false
	}
	_, admitted, queueErr := c.store.QueueJob(ctx, artist.ID, artist.Name, true, time.Now())
	return queueErr == nil && admitted
}

// awaitAI ждёт восстановления лимита. Срок перечитывается: новый ключ снимает ожидание раньше.
func (c *Coordinator) awaitAI(ctx context.Context, artist db.LibraryArtist) bool {
	marked := false
	for c.aiLimit != nil {
		until, limited := c.aiLimit()
		if !limited {
			break
		}
		if !marked {
			marked = true
			_ = c.store.MarkJobRetryable(ctx, artist.ID, "ai_limit", until, time.Now())
			logger.Info("[BIO] artist_id=%q artist=%q waiting for AI limit until %s", artist.ID, artist.Name, until.Format(time.RFC3339))
		}
		if !sleepContext(ctx, min(max(time.Until(until), 10*time.Millisecond), c.limitPoll)) {
			return false
		}
	}
	return ctx.Err() == nil
}

func sleepContext(ctx context.Context, d time.Duration) bool {
	timer := time.NewTimer(d)
	defer timer.Stop()
	select {
	case <-ctx.Done():
		return false
	case <-timer.C:
		return true
	}
}
