// Package db отвечает за безопасное взаимодействие с базами данных SQLite (navidrome.db и poisq.db).
//
// Данный файл poisq_db.go инициализирует собственную базу данных микросервиса (poisq.db)
// в режиме WAL, автоматически создает родительский каталог и выполняет миграции схемы
// для служебных таблиц поиска, текстов, метаданных и биографий исполнителей.
package db

import (
	"context"
	"database/sql"
	"fmt"
	"os"
	"path/filepath"
	"time"
)

// OpenPoisqDatabase открывает или создает файл базы данных poisq.db и применяет миграции схемы.
func OpenPoisqDatabase(dbPath string) (*sql.DB, error) {
	dir := filepath.Dir(dbPath)
	if dir != "" && dir != "." {
		if err := os.MkdirAll(dir, 0755); err != nil {
			return nil, fmt.Errorf("не удалось создать директорию для poisq.db (%s): %w", dir, err)
		}
	}

	// Новая база доступна только владельцу; права существующей не меняем.
	if f, err := os.OpenFile(dbPath, os.O_RDWR|os.O_CREATE|os.O_EXCL, 0o600); err == nil {
		_ = f.Close()
	}

	dsn := fmt.Sprintf("file:%s?_pragma=busy_timeout(5000)&_pragma=journal_mode(WAL)&_pragma=synchronous(NORMAL)&_pragma=foreign_keys(ON)", dbPath)
	sqliteDB, err := sql.Open("sqlite", dsn)
	if err != nil {
		return nil, fmt.Errorf("ошибка открытия poisq.db: %w", err)
	}

	sqliteDB.SetMaxOpenConns(4)
	sqliteDB.SetMaxIdleConns(2)
	sqliteDB.SetConnMaxLifetime(1 * time.Hour)

	if err := sqliteDB.Ping(); err != nil {
		_ = sqliteDB.Close()
		return nil, fmt.Errorf("ошибка ping poisq.db: %w", err)
	}

	if err := initPoisqSchema(sqliteDB); err != nil {
		_ = sqliteDB.Close()
		return nil, fmt.Errorf("ошибка миграции схемы poisq.db: %w", err)
	}
	if err := applyMetadataMigrations(context.Background(), sqliteDB); err != nil {
		_ = sqliteDB.Close()
		return nil, fmt.Errorf("ошибка версионированной миграции poisq.db: %w", err)
	}

	return sqliteDB, nil
}

func initPoisqSchema(sqliteDB *sql.DB) error {
	schema := `
	CREATE TABLE IF NOT EXISTS api_keys (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		provider TEXT NOT NULL,
		label TEXT NOT NULL DEFAULT '',
		key_encrypted TEXT NOT NULL,
		key_mask TEXT NOT NULL,
		status TEXT NOT NULL DEFAULT 'active',
		cooldown_until INTEGER NOT NULL DEFAULT 0,
		last_used_at INTEGER NOT NULL DEFAULT 0,
		success_count INTEGER NOT NULL DEFAULT 0,
		error_count INTEGER NOT NULL DEFAULT 0,
		last_error TEXT NOT NULL DEFAULT '',
		created_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_api_keys_provider_status ON api_keys(provider, status, last_used_at);

	CREATE TABLE IF NOT EXISTS settings (
		key TEXT PRIMARY KEY,
		value TEXT NOT NULL
	);

	-- Устройства Secure Transport: хранится только SHA-256 токена; пароль Navidrome зашифрован KeyCipher.
	CREATE TABLE IF NOT EXISTS secure_devices (
		id TEXT PRIMARY KEY,
		username TEXT NOT NULL,
		name TEXT NOT NULL,
		token_hash BLOB NOT NULL UNIQUE,
		previous_token_hash BLOB,
		retired_token_hash BLOB,
		pending_token_enc TEXT NOT NULL DEFAULT '',
		rotated_at INTEGER NOT NULL,
		password_enc TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		last_used_at INTEGER NOT NULL
	);
	CREATE INDEX IF NOT EXISTS idx_secure_devices_previous ON secure_devices(previous_token_hash);
	CREATE INDEX IF NOT EXISTS idx_secure_devices_username ON secure_devices(username);

	-- Обмен музыкой (internal/sharing): раздачи. Секреты приглашений и получателей хранятся только хэшем.
	CREATE TABLE IF NOT EXISTS shares (
		id BLOB PRIMARY KEY,
		owner TEXT NOT NULL,
		owner_nav_id TEXT NOT NULL,
		device_id TEXT NOT NULL,
		kind TEXT NOT NULL,
		title TEXT NOT NULL,
		origin TEXT NOT NULL,
		root_digest BLOB NOT NULL,
		salt BLOB NOT NULL,
		state TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		closed_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_shares_state ON shares(state, created_at);
	CREATE TABLE IF NOT EXISTS share_invites (
		share_id BLOB NOT NULL REFERENCES shares(id) ON DELETE CASCADE,
		kind TEXT NOT NULL,
		secret_hash BLOB NOT NULL,
		expires_at INTEGER NOT NULL,
		PRIMARY KEY (share_id, kind)
	);
	CREATE TABLE IF NOT EXISTS share_items (
		share_id BLOB NOT NULL REFERENCES shares(id) ON DELETE CASCADE,
		position INTEGER NOT NULL,
		song_id TEXT NOT NULL,
		size INTEGER NOT NULL,
		meta TEXT NOT NULL,
		sha256 BLOB,
		sha256_version BLOB,
		PRIMARY KEY (share_id, position)
	);
	CREATE TABLE IF NOT EXISTS share_grants (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		share_id BLOB NOT NULL REFERENCES shares(id) ON DELETE CASCADE,
		key_hash BLOB,
		emoji TEXT NOT NULL,
		peer TEXT NOT NULL,
		state TEXT NOT NULL,
		created_at INTEGER NOT NULL,
		approved_at INTEGER NOT NULL DEFAULT 0,
		last_active_at INTEGER NOT NULL DEFAULT 0,
		sent_bytes INTEGER NOT NULL DEFAULT 0,
		UNIQUE (share_id, emoji)
	);
	-- Один получатель на раздачу: второе подтверждение невозможно даже при ошибке в коде.
	CREATE UNIQUE INDEX IF NOT EXISTS idx_share_grants_single ON share_grants(share_id) WHERE state IN ('approved', 'done');

	-- Приём музыки: чужая раздача, её список и ход загрузки. secret_enc — приглашение и ключ получателя, зашифрованы
	-- KeyCipher и стираются по завершении.
	CREATE TABLE IF NOT EXISTS share_imports (
		id BLOB PRIMARY KEY,
		share_id BLOB NOT NULL,
		installation BLOB NOT NULL,
		root_key BLOB NOT NULL,
		requester TEXT NOT NULL,
		requester_nav_id TEXT NOT NULL,
		requester_device TEXT NOT NULL,
		approver TEXT NOT NULL DEFAULT '',
		approver_nav_id TEXT NOT NULL DEFAULT '',
		approver_device TEXT NOT NULL DEFAULT '',
		peer TEXT NOT NULL,
		host TEXT NOT NULL,
		kind TEXT NOT NULL,
		title TEXT NOT NULL,
		count INTEGER NOT NULL,
		size INTEGER NOT NULL,
		list_digest BLOB NOT NULL,
		emoji TEXT NOT NULL,
		secret_enc TEXT NOT NULL,
		state TEXT NOT NULL,
		claim TEXT NOT NULL DEFAULT '',
		note TEXT NOT NULL DEFAULT '',
		library_id INTEGER NOT NULL DEFAULT 0,
		library_dir TEXT NOT NULL DEFAULT '',
		playlist_id TEXT NOT NULL DEFAULT '',
		playlist_tried INTEGER NOT NULL DEFAULT 0,
		attempts INTEGER NOT NULL DEFAULT 0,
		next_at INTEGER NOT NULL DEFAULT 0,
		scan_at INTEGER NOT NULL DEFAULT 0,
		created_at INTEGER NOT NULL,
		progress_at INTEGER NOT NULL,
		closed_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_share_imports_state ON share_imports(state, next_at);
	CREATE UNIQUE INDEX IF NOT EXISTS idx_share_imports_active ON share_imports(share_id) WHERE state IN ('pending', 'accepted', 'publishing', 'indexing');
	CREATE TABLE IF NOT EXISTS share_import_items (
		import_id BLOB NOT NULL REFERENCES share_imports(id) ON DELETE CASCADE,
		position INTEGER NOT NULL,
		meta TEXT NOT NULL,
		state TEXT NOT NULL DEFAULT 'new',
		version BLOB,
		size INTEGER NOT NULL DEFAULT 0,
		offset INTEGER NOT NULL DEFAULT 0,
		sha256 BLOB,
		failures INTEGER NOT NULL DEFAULT 0,
		target TEXT NOT NULL DEFAULT '',
		song_id TEXT NOT NULL DEFAULT '',
		PRIMARY KEY (import_id, position)
	);
	-- Серверы, от которых уже принимали: сменившийся ключ заметен.
	CREATE TABLE IF NOT EXISTS share_peers (
		installation BLOB PRIMARY KEY,
		root_key BLOB NOT NULL,
		imports INTEGER NOT NULL DEFAULT 0,
		last_at INTEGER NOT NULL
	);

	CREATE TABLE IF NOT EXISTS tracks (
		id TEXT PRIMARY KEY,
		file_path TEXT NOT NULL,
		folder_path TEXT NOT NULL DEFAULT '',
		artist TEXT NOT NULL DEFAULT '',
		album TEXT NOT NULL DEFAULT '',
		album_artist TEXT NOT NULL DEFAULT '',
		title TEXT NOT NULL DEFAULT '',
		track_number INTEGER NOT NULL DEFAULT 0,
		year INTEGER NOT NULL DEFAULT 0,
		duration INTEGER NOT NULL DEFAULT 0,
		lang_code TEXT NOT NULL DEFAULT '',
		has_cover INTEGER NOT NULL DEFAULT 0,
		cover_width INTEGER NOT NULL DEFAULT 0,
		cover_height INTEGER NOT NULL DEFAULT 0,
		is_mojibake INTEGER NOT NULL DEFAULT 0,
		lyrics_status TEXT NOT NULL DEFAULT 'none',
		active_source TEXT NOT NULL DEFAULT '',
		active_lyrics TEXT NOT NULL DEFAULT '',
		lrc_file_synced INTEGER NOT NULL DEFAULT 0,
		updated_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_tracks_folder ON tracks(folder_path);
	CREATE INDEX IF NOT EXISTS idx_tracks_file_path ON tracks(file_path);
	CREATE INDEX IF NOT EXISTS idx_tracks_artist ON tracks(artist);
	CREATE INDEX IF NOT EXISTS idx_tracks_album_artist ON tracks(album_artist);
	CREATE INDEX IF NOT EXISTS idx_tracks_lyrics_status ON tracks(lyrics_status);
	CREATE INDEX IF NOT EXISTS idx_tracks_mojibake ON tracks(is_mojibake);

	CREATE TABLE IF NOT EXISTS staging_changes (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		scope TEXT NOT NULL DEFAULT 'track',
		target_id TEXT NOT NULL,
		folder_path TEXT NOT NULL DEFAULT '',
		change_type TEXT NOT NULL,
		confidence INTEGER NOT NULL DEFAULT 0,
		current_json TEXT NOT NULL DEFAULT '{}',
		proposed_json TEXT NOT NULL DEFAULT '{}',
		original_tags_json TEXT NOT NULL DEFAULT '{}',
		status TEXT NOT NULL DEFAULT 'pending',
		created_at INTEGER NOT NULL DEFAULT 0,
		applied_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_staging_status ON staging_changes(status, change_type);

	CREATE TABLE IF NOT EXISTS lyrics_jobs (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		track_id TEXT NOT NULL UNIQUE,
		job_type TEXT NOT NULL DEFAULT 'full_pipeline',
		priority INTEGER NOT NULL DEFAULT 1,
		status TEXT NOT NULL DEFAULT 'pending',
		attempt_count INTEGER NOT NULL DEFAULT 0,
		next_retry_at INTEGER NOT NULL DEFAULT 0,
		error_log TEXT NOT NULL DEFAULT '',
		updated_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_lyrics_jobs_queue ON lyrics_jobs(status, next_retry_at, priority DESC);

	CREATE TABLE IF NOT EXISTS provider_cache (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		track_id TEXT NOT NULL,
		provider TEXT NOT NULL,
		kind TEXT NOT NULL DEFAULT 'plain',
		score REAL NOT NULL DEFAULT 0,
		raw_lyrics TEXT NOT NULL DEFAULT '',
		metadata_json TEXT NOT NULL DEFAULT '{}',
		fetched_at INTEGER NOT NULL DEFAULT 0,
		UNIQUE(track_id, provider)
	);
	CREATE INDEX IF NOT EXISTS idx_provider_cache_track ON provider_cache(track_id);

	CREATE TABLE IF NOT EXISTS ai_alias_cache (
		cache_key TEXT PRIMARY KEY,
		value_json TEXT NOT NULL DEFAULT '{}',
		created_at INTEGER NOT NULL DEFAULT 0
	);

	CREATE TABLE IF NOT EXISTS artist_bio_identity (
		artist_id TEXT PRIMARY KEY,
		artist_name TEXT NOT NULL DEFAULT '',
		musicbrainz_id TEXT NOT NULL DEFAULT '',
		status TEXT NOT NULL DEFAULT 'pending',
		resolved_source TEXT NOT NULL DEFAULT '',
		resolved_artist_id TEXT NOT NULL DEFAULT '',
		confidence REAL NOT NULL DEFAULT 0 CHECK(confidence >= 0 AND confidence <= 1),
		evidence_json TEXT NOT NULL DEFAULT '{}',
		updated_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_artist_bio_identity_status ON artist_bio_identity(status, updated_at);

	CREATE TABLE IF NOT EXISTS artist_bio_candidates (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		artist_id TEXT NOT NULL REFERENCES artist_bio_identity(artist_id) ON DELETE CASCADE,
		provider TEXT NOT NULL,
		source_artist_id TEXT NOT NULL,
		source_url TEXT NOT NULL DEFAULT '',
		original_text TEXT NOT NULL,
		russian_text TEXT NOT NULL DEFAULT '',
		original_language TEXT NOT NULL DEFAULT '',
		detected_language TEXT NOT NULL DEFAULT '',
		language_confidence REAL NOT NULL DEFAULT 0 CHECK(language_confidence >= 0 AND language_confidence <= 1),
		russian_share REAL NOT NULL DEFAULT 0 CHECK(russian_share >= 0 AND russian_share <= 1),
		match_confidence REAL NOT NULL DEFAULT 0 CHECK(match_confidence >= 0 AND match_confidence <= 1),
		status TEXT NOT NULL DEFAULT 'fetched',
		evidence_json TEXT NOT NULL DEFAULT '{}',
		fetched_at INTEGER NOT NULL DEFAULT 0,
		updated_at INTEGER NOT NULL DEFAULT 0,
		UNIQUE(artist_id, provider, source_artist_id),
		UNIQUE(id, artist_id)
	);
	CREATE INDEX IF NOT EXISTS idx_artist_bio_candidates_artist_status
		ON artist_bio_candidates(artist_id, status, match_confidence DESC);

	CREATE TABLE IF NOT EXISTS artist_biographies (
		artist_id TEXT PRIMARY KEY REFERENCES artist_bio_identity(artist_id) ON DELETE CASCADE,
		automatic_candidate_id INTEGER,
		manual_text TEXT NOT NULL DEFAULT '',
		manual_source_url TEXT NOT NULL DEFAULT '',
		manual_updated_at INTEGER NOT NULL DEFAULT 0,
		updated_at INTEGER NOT NULL DEFAULT 0,
		FOREIGN KEY(automatic_candidate_id, artist_id)
			REFERENCES artist_bio_candidates(id, artist_id) ON DELETE RESTRICT
	);

	CREATE TABLE IF NOT EXISTS artist_bio_jobs (
		artist_id TEXT PRIMARY KEY REFERENCES artist_bio_identity(artist_id) ON DELETE CASCADE,
		status TEXT NOT NULL DEFAULT 'queued',
		input_version TEXT NOT NULL DEFAULT '',
		last_error_code TEXT NOT NULL DEFAULT '',
		next_retry_at INTEGER NOT NULL DEFAULT 0,
		requested_at INTEGER NOT NULL DEFAULT 0,
		started_at INTEGER NOT NULL DEFAULT 0,
		completed_at INTEGER NOT NULL DEFAULT 0,
		updated_at INTEGER NOT NULL DEFAULT 0,
		failures INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_artist_bio_jobs_queue
		ON artist_bio_jobs(status, next_retry_at, requested_at);

	CREATE TABLE IF NOT EXISTS artist_bio_web_cache (
		artist_id TEXT NOT NULL REFERENCES artist_bio_identity(artist_id) ON DELETE CASCADE,
		query_version TEXT NOT NULL,
		results_json TEXT NOT NULL DEFAULT '[]',
		expires_at INTEGER NOT NULL DEFAULT 0,
		updated_at INTEGER NOT NULL DEFAULT 0,
		PRIMARY KEY(artist_id, query_version)
	);
	CREATE INDEX IF NOT EXISTS idx_artist_bio_web_cache_expiry ON artist_bio_web_cache(expires_at);

	-- Уверенность акустического выравнивания по строкам (для подсветки сомнительных строк в редакторе)
	CREATE TABLE IF NOT EXISTS lrc_confidence (
		track_id TEXT PRIMARY KEY,
		lines_json TEXT NOT NULL DEFAULT '[]',
		summary_json TEXT NOT NULL DEFAULT '{}',
		updated_at INTEGER NOT NULL DEFAULT 0
	);

	-- Ручные правки таймингов в редакторе (было -> стало): настоящий эталон для проверки и настройки выравнивания
	CREATE TABLE IF NOT EXISTS lrc_corrections (
		id INTEGER PRIMARY KEY AUTOINCREMENT,
		track_id TEXT NOT NULL,
		line_text TEXT NOT NULL,
		auto_sec REAL NOT NULL,
		corrected_sec REAL NOT NULL,
		confidence TEXT NOT NULL DEFAULT '',
		created_at INTEGER NOT NULL DEFAULT 0
	);
	CREATE INDEX IF NOT EXISTS idx_lrc_corrections_track ON lrc_corrections(track_id);
	`
	if _, err := sqliteDB.Exec(schema); err != nil {
		return err
	}
	if err := migrateSecureDevices(sqliteDB); err != nil {
		return err
	}
	return migrateBioJobFailures(sqliteDB)
}

// migrateBioJobFailures добавляет счётчик неудачных автоматических попыток синтеза биографии.
func migrateBioJobFailures(sqliteDB *sql.DB) error {
	var n int
	if err := sqliteDB.QueryRow("SELECT COUNT(*) FROM pragma_table_info('artist_bio_jobs') WHERE name = 'failures'").Scan(&n); err != nil {
		return err
	}
	if n > 0 {
		return nil
	}
	_, err := sqliteDB.Exec("ALTER TABLE artist_bio_jobs ADD COLUMN failures INTEGER NOT NULL DEFAULT 0")
	return err
}

// migrateSecureDevices добавляет столбцы подтверждения токена в таблицу прежней версии. Прежний предыдущий токен
// становится погашенным: выдать по нему тот же новый токен уже нельзя.
func migrateSecureDevices(sqliteDB *sql.DB) error {
	tx, err := sqliteDB.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()
	var n int
	if err := tx.QueryRow("SELECT COUNT(*) FROM pragma_table_info('secure_devices') WHERE name = 'retired_token_hash'").Scan(&n); err != nil {
		return err
	}
	if n == 0 {
		for _, q := range []string{
			"ALTER TABLE secure_devices ADD COLUMN retired_token_hash BLOB",
			"ALTER TABLE secure_devices ADD COLUMN pending_token_enc TEXT NOT NULL DEFAULT ''",
			"UPDATE secure_devices SET retired_token_hash = previous_token_hash, previous_token_hash = NULL",
		} {
			if _, err := tx.Exec(q); err != nil {
				return err
			}
		}
	}
	if _, err := tx.Exec("CREATE INDEX IF NOT EXISTS idx_secure_devices_retired ON secure_devices(retired_token_hash)"); err != nil {
		return err
	}
	return tx.Commit()
}

// ResetDatabase выполняет полный сброс базы данных poisq.db:
// очищает пользовательские результаты обработки, включая биографии исполнителей.
// Если keepAPIKeys == true, сохраняет настроенные ключи Gemini/Groq.
func ResetDatabase(db *sql.DB, keepAPIKeys bool) error {
	tx, err := db.Begin()
	if err != nil {
		return err
	}
	defer tx.Rollback()

	tables := []string{
		"metadata_history_revert_links", "metadata_field_history",
		"writeback_transactions", "file_moves",
		"similar_artists", "media_artwork",
		"acoustic_fingerprints", "album_audio_analysis", "track_audio_analysis",
		"track_media_info",
		"track_credit_external_ids", "track_credits", "track_genres", "track_custom_tags", "metadata_external_ids", "metadata_field_state", "track_metadata",
		"artist_bio_jobs", "artist_bio_web_cache", "artist_biographies", "artist_bio_candidates", "artist_bio_identity",
		"staging_changes", "tracks", "lyrics_jobs", "provider_cache", "lrc_confidence", "lrc_corrections", "ai_alias_cache",
	}
	if !keepAPIKeys {
		tables = append(tables, "api_keys")
	}

	for _, tbl := range tables {
		if _, err := tx.Exec("DELETE FROM " + tbl); err != nil {
			return fmt.Errorf("ошибка очистки таблицы %s: %w", tbl, err)
		}
	}

	// Сброс автоинкрементов в sqlite_sequence
	for _, tbl := range tables {
		_, _ = tx.Exec("DELETE FROM sqlite_sequence WHERE name = ?", tbl)
	}

	if err := tx.Commit(); err != nil {
		return err
	}

	// Сжимаем страницы SQLite
	_, _ = db.Exec("VACUUM;")
	return nil
}
