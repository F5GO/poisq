# AI layer and API key pool

All calls to external LLMs, speech recognition and paid/authenticated APIs are centralized in the `internal/ai` and `internal/keypool` packages.

## LLM cascade (`FallbackGenerator`)

In `cmd/proxy/main.go`, text AI tasks are wired through the shared `ai.TextGenerator` interface and the `FallbackGenerator` wrapper:
- By default **Groq Chat** is used first, and if it's unavailable or has no keys, the request goes to **Google Gemini**.
- The `LLM_PRIMARY=gemini` environment variable reverses the order to `Gemini → Groq`.

## Providers and models

### Groq Chat (`internal/ai/groq_chat.go`)
- **Endpoints**: `POST https://api.groq.com/openai/v1/chat/completions` (`temperature: 0`), auto-discovery via `GET /openai/v1/models` (`1h` cache).
- **Model selection** (up to 4 candidates): the pinned `GROQ_LLM_MODEL` → task preferences via `context` (for example, `openai/gpt-oss-120b` for biography synthesis) → a preference allowlist (`gpt-oss-120b`, `qwen3.8-27b`, `qwen3-32b`, `qwen-qwq-32b`, `llama-3.3-70b`, `llama-4-maverick`, `llama-4-scout`, `kimi-k2`), excluding `whisper`, `guard`, `tts`, `embed`, `distil`, `8b`, `gpt-oss-20b` and others.
- **JSON mode**: `qwen` gets `reasoning_format: "parsed"`, `gpt-oss` gets `reasoning_effort: "low"`. On `400 json_validate_failed`, the request is retried in `text/plain` mode with a stronger system instruction.
- **Resilience**: `30s` timeout, up to 4 key switches (`AcquireExcluding`), a per-model in-memory cooldown for the duration Groq returns (`30m` if none is given). A chat limit sets the key aside only for text (`ScopeText`) and doesn't block Whisper (`ScopeAudio`), and vice versa.

### Groq Whisper (`internal/ai/groq_whisper.go`)
- **Endpoint**: `POST https://api.groq.com/openai/v1/audio/transcriptions` (`verbose_json`, word- and segment-level timestamps, `45s` timeout, `8 MiB` response limit).
- **Models**: `whisper-large-v3`, automatically falling back to `whisper-large-v3-turbo` on `404`/`503`/`400`.
- The `prompt` carries only a short `Artist — Title` line (up to 90 runes), without the lyrics, so the model doesn't skip the first verse.

### Google Gemini (`internal/ai/gemini_client.go`)
- **Models**: `gemini-3.8-flash` by default (the deprecated `gemini-2.0-flash` and `gemini-2.5-flash` are forcibly replaced), cascading to `gemini-3.6-flash` as a fallback.
- **Endpoints**: the primary **Interactions API** (`POST /v1beta/interactions`, `store: false`, `Api-Revision: 2026-05-20` header); on `404`/`405`, a fallback to `models/{model}:generateContent` (`temperature: 0.1`).
- **Retries**: `90s` timeout, up to 8 attempts with key switching; on a short `503` cooldown (`≤ 25s`) it waits for the key to free up.

## Where AI is used in the service

| `internal/ai` module | Used in | Task |
|---|---|---|
| `lyrics_cleaner.go` | Lyrics worker | Language detection (`langCode`), removal of embedded translations, romanizations and structural tags, merging the tournament's top 3 candidates. |
| `karaoke_merger.go` + `groq_whisper.go` | Lyrics worker | Cloud karaoke: Opus transcription via Whisper + Needleman–Wunsch alignment (+ an optional LLM pass with `KARAOKE_USE_GEMINI=true`). |
| `query_expander.go` | Lyrics tournament | Generates up to 6 real artist spelling variants (cached in `ai_alias_cache`). |
| `artist_judge.go` | Lyrics tournament and `artistbio` | Checks whether found records belong to the same artist (`SameArtist`) and does strict JSON arbitration of an ambiguous identity (`ArbitrateIdentity`). |
| `metadata_arbiter.go` | Audit and Studio | Determines the canonical artist, album, release type and cover query for ambiguous folders. |
| `biography_translation.go` | Biography validation | Language classification (`ClassifyLanguage`), segmented translation (`Translate`) and accuracy checking (`VerifyGrounding`). |
| `biography_synthesis.go` | Biography synthesis | The 3-step `Collect → Edit → Verify` pipeline with a strict JSON decoder and number/grammar checks. |

## API key pool (`internal/keypool`)

The manager (`internal/keypool/manager.go`) stores keys encrypted (**AES-256-GCM**) in the `api_keys` table of `poisq.db` and supports 12 provider types:
`groq`, `gemini`, `yandex`, `genius`, `tavily`, `music_assistant`, `navidrome`, `acoustid`, `acoustid_user`, `apple_music`, `lastfm`, `discogs`.

*(Studio's «Настройки → Сервисы и ключи» (*Settings → Services and keys*) exposes `groq`, `gemini`, `yandex`, `tavily`, `lastfm`, `discogs`, `acoustid` (the AcoustID application key) and `acoustid_user` (the personal AcoustID key, required from January 1, 2027); the `music_assistant` and `navidrome` tokens are managed in their own sections.)*

### Issuing and rotation algorithm

1. **LRU distribution**: `Acquire` / `AcquireExcluding` first unfreezes keys whose `cooldown_until` has expired, picks the active key with the oldest `last_used_at` (avoiding the last-used key when alternatives exist) and decrypts it on the fly.
2. **Error handling and statuses**:

| Event | Key status | Block duration |
|---|---|---|
| Successful request | `active` | `success_count` is incremented. |
| Gemini HTTP `429` | `cooldown` | The duration from the response (`Retry-After`, `retryDelay`), otherwise **`65s`**. |
| Groq HTTP `429` | status unchanged | The duration from the response, separately for text and audio, in process memory. |
| HTTP `429` from other providers | `cooldown` | **`65s`** (`CooldownRateLimitDuration`). |
| HTTP `503` / `502` / `504` | `cooldown` | **`20s`**. |
| Daily quota exhausted (RPD / `RESOURCE_EXHAUSTED`) | `exhausted_daily` | Until the next midnight in **`America/Los_Angeles` + 5 minutes** (`quota_clock.go`, about 07:05–08:05 UTC; fallback UTC-8). |
| HTTP `401` / `403` / invalid key | `invalid` | Indefinitely (until deleted or replaced). |
| AES-GCM decryption error | `decrypt_error` | Until the process restarts with the correct `POISQ_SECRET_KEY` (reset in `NewManager`). |

## When the AI limit runs out

If keys exist but are all temporarily unavailable, `AcquireScope` and the AI clients return a `keypool.LimitError` with the recovery time. Usage isn't counted in advance.

- **Lyrics queue**: the job gets `waiting_quota` without using up an attempt and resumes by itself; jobs that don't need AI keep going. Adding a key ends the wait immediately.
- **Library check**: folders with an ambiguous cover are deferred into the `audit_deferred` setting (survives a restart); the rest are checked without stopping.
- **Biographies**: the queue waits, and an artist doesn't become `no_data` because of a limit. After a restart, the biography is built on the next request.
- **Studio**: `GET /api/v1/ai-limits` returns `textUntil`, `audioUntil`, `waitingJobs`, `deferredFolders`; a bar under the header appears if the wait is longer than two minutes.
- **Overload (5xx)** doesn't count as a limit: the job waits with an increasing pause, for at most 20 attempts.
