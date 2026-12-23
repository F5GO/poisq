# Databases and security

The service works with two SQLite databases through the pure-Go driver `modernc.org/sqlite` (no CGO) and implements layered isolation of the file system, secrets and network requests.

## SQLite databases (`internal/db`)

### `navidrome.db` (read-only)
- Opened with the pragmas `busy_timeout(5000)`, `journal_mode(WAL)`, `synchronous(NORMAL)`, `foreign_keys(OFF)` (pool: `MaxOpenConns=5`).
- Dynamic table and column names are checked against allowlists (`artist`, `album`, `media_file` and `id`, `name`, `title`, `full_text`, `play_count`), and the structure adapts to different Navidrome schema versions via `PRAGMA table_info`.
- Used only to read the search dictionary, sync the track catalog, list artists and get file paths for Cast. The only write is the one-time `RemoveLegacyEnrichment` cleanup of the old `_poisq_enrichment` table, if it exists.

### `poisq.db` (own storage)
- Opened with the pragmas `busy_timeout(5000)`, `journal_mode(WAL)`, `synchronous(NORMAL)`, `foreign_keys(ON)` (pool: `MaxOpenConns=4`). The schema is applied idempotently in `initPoisqSchema` (`CREATE TABLE IF NOT EXISTS`).

| Table | Purpose |
|---|---|
| `tracks` | Library index: paths, metadata, cover resolution, the `is_mojibake` flag, `lyrics_status` (`none`, `plain`, `synced`, `verified`, `instrumental`), active lyrics and the `.lrc` sync flag. |
| `staging_changes` | Queue of fix proposals (`mojibake`, `musicbrainz`, `cover`, `artist_canonical`, `manual`), `current_json`, `proposed_json`, the rollback snapshot `original_tags_json` and the status (`pending`, `applied`, `ignored`, `reverted`). |
| `lyrics_jobs` | Background worker job queue (`track_id` UNIQUE, `job_type`, `priority`, `status`, `attempt_count`, `next_retry_at`, `error_log`). |
| `provider_cache` | Cache of lyrics provider responses and of the `whisper_words_v3` word-level transcription (`UNIQUE(track_id, provider)`). |
| `ai_alias_cache` | Cache of artist name variants from `LLMQueryExpander`. |
| `lrc_confidence` | Per-line confidence map of `poisq-aligner` alignment and the `summary_json` digest per `track_id`. |
| `lrc_corrections` | Log of manual timing edits from the Studio editor (`auto_sec → corrected_sec`). |
| `api_keys` | Encrypted key pool (`provider`, `label`, `key_encrypted`, `key_mask`, `status`, `cooldown_until`, counters). |
| `settings` | Key-value store (the `cast` configuration and internal settings). |
| `artist_bio_identity` | Confirmed artist identity (MBID, source, `confidence`, `evidence_json`, 30-day cache). |
| `artist_bio_candidates` | Raw and translated biography candidates from catalogs and `ai_summary` (`UNIQUE(artist_id, provider, source_artist_id)`). |
| `artist_biographies` | The final binding: a reference to `automatic_candidate_id` (`ON DELETE RESTRICT`) and independent `manual_text` / `manual_source_url` fields. |
| `artist_bio_jobs` | State of background biography jobs (`queued`, `running`, `ready`, `no_data`, `retryable`). |
| `artist_bio_web_cache` | Cache of Tavily Search results by `(artist_id, query_version)` with `expires_at`. |
| `shares`, `share_items` | Music sharing: a share and its fixed list of files. |
| `share_invites`, `share_grants` | Invites and recipients. The invite secret and the recipient key are stored only as SHA-256. |
| `share_imports`, `share_import_items` | Receiving music: progress, approvals, and where each file went. The invite secret is encrypted with the master key and erased when receiving ends. |
| `share_peers` | Servers that music has already been received from, so a changed key is noticed. |

---

## Security boundaries

### Key encryption (`internal/security/crypto.go`)
- All API keys, Music Assistant tokens and the Navidrome service account password are encrypted with **AES-256-GCM** using a random nonce (the key is `SHA-256` of the master secret).
- If `POISQ_SECRET_KEY` isn't set, a `.poisq_master_key` file (32 bytes from `crypto/rand`, mode `0600`, created atomically with `O_EXCL`) is created in the same directory as `poisq.db`.
- The UI and API return keys only in masked form (`MaskKey`: the first 4 and last 4 characters).

### File system protection (`internal/security/path_guard.go`)
- `PathGuard` resolves symlinks of the `MUSIC_PATH` root and checks every target path before reading or writing.
- Blocks path traversal (`..`), dangling symlinks and escaping the root through a symlink (symlink escape).
- Forbids writing to hidden files (starting with `.`), except temporary `.poisq_tmp_*` files.
- Restricts writable extensions to an allowlist: `.flac`, `.mp3`, `.m4a`, `.ogg`, `.opus`, `.lrc`, `.jpg`, `.jpeg`, `.png`.

### poisq Studio protection (`internal/security/admin_guard.go`)
- **DNS rebinding**: `AdminGuardMiddleware` accepts requests only with a `Host` that is a loopback/private/link-local IP, a dotless name, a local zone (`.localhost`, `.local`, `.lan`, `.internal`, `.home.arpa`) or explicitly listed in `ADMIN_HOSTS`. Everything else gets `403`.
- **CSRF**: for `POST`, `PUT`, `DELETE`, `PATCH`, if an `Origin` header is present, its host must match the request's `Host` (otherwise `403`).
- **Response headers**: `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: same-origin`.
- **Input limits**: a `4 MiB` body limit on the Studio server and a strict JSON decoder that rejects unknown and duplicate keys for biographies.

### SSRF protection and HTTP resilience (`internal/httpclient`, `metadata`, `artistbio`)
- **SSRF checks**: when downloading covers (`cover_fetcher.go`) and validating web search links (`web_search.go`), only public HTTP/HTTPS addresses are allowed; `localhost`, `.local`, `.internal`, loopback/private/link-local/multicast IPs are rejected, including on redirects (up to 5 hops). The Genius scraper allows strictly `https://*.genius.com`. `provider_http.go` pins the origin (`RestrictOrigin`) and checks paths.
- **`ResilientClient`** (`internal/httpclient`): combines a semaphore with a minimum interval (`ProviderLimiter`), exponential retry with jitter (`150ms..3s` plus `0..119ms` on network errors, `429` and `5xx`), a hard body read limit (up to `4 MiB`) and a **circuit breaker** (3 consecutive failures open the circuit for `3m`, followed by a half-open probe request).

::: danger Database reset
The `POST /api/v1/db/reset` request (or the «Удалить данные Studio» (*Delete Studio data*) button in «Настройки → Система → Очистка» (*Settings → System → Cleanup*)) clears the working tables of `poisq.db`: the catalog, fixes and undo history, biographies (including manual ones), the job queue, lyrics and timing edits, and then runs `VACUUM`. Settings, devices and, with `keepKeys=true` (the default), `api_keys` remain. This can't be undone.
:::
