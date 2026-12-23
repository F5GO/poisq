# Overview and architecture

`poisq` is a companion service for the **Navidrome** music server. It runs as a single static Go binary (Go 1.26, no CGO, with the web interface embedded via `//go:embed`) and, when needed, connects the Python sidecar `poisq-aligner` for acoustic lyrics alignment.

## Separate boundaries

At startup (`cmd/proxy/main.go`) the service brings up two isolated HTTP servers with different tasks and access models:

| Boundary | Default port | Purpose | Who connects |
|---|---|---|---|
| **Subsonic proxy** | `:4534` | Proxying to Navidrome, smart search, serving Russian biographies in `getArtistInfo2`, announcing the `poisq` OpenSubsonic extension, the `poisqCast*` endpoints. | Music clients (iOS `Poisq`, Arpeggi, Amperfy, Feishin, the Navidrome web UI). |
| **poisq Studio** | `:4535` | Web panel and REST API v1: track catalog, karaoke player, timing editor, the tag and cover edit buffer, biography editor, API key pool, Cast and Navidrome settings. | Only the local network, `localhost`, VPN or explicitly allowed `ADMIN_HOSTS`. |
| **poisq-aligner** *(separate container)* | `:4540` | Acoustic alignment of `.lrc` lines to the vocal track and a per-line confidence score. | The internal HTTP client of the `poisq` background worker. |

Lyrics are served to clients by **Navidrome** itself: `poisq` atomically writes finished `.lrc` files next to the audio files in `/music`, and Navidrome picks them up during its scan.

## Component interaction diagram

```
  Music clients                          Administrator's browser
          │                                       │
          ▼ :4534 (Proxy)                         ▼ :4535 (Studio + REST API v1)
  ┌──────────────────────────────────────────────────────────────────────┐
  │                                poisq                                 │
  │                                                                      │
  │  internal/proxy   ◄──► internal/search (Trie, translit, aliases)     │
  │        │          ◄──► internal/cast   ──► Music Assistant (:8095)   │
  │        │          ◄──► internal/artistbio ──► 7 catalogs + Tavily    │
  │        │                                                             │
  │  internal/worker  ──► internal/lyrics  ──► LRCLIB/Yandex/NetEase/Genius
  │        │          ──► internal/ai      ──► Groq (Whisper/LLM), Gemini│
  │        │          ──► internal/aligner ──► poisq-aligner (:4540)     │
  │        │                                                             │
  │  internal/metadata + internal/tagger (ffmpeg, MusicBrainz, iTunes)   │
  └──────────┬──────────────────────┬───────────────────────┬────────────┘
             │ HTTP                 │ SQLite (WAL)          │ Read / Write
             ▼                      ▼                       ▼
     Navidrome (:4533)     /data/navidrome.db (RO)       /music
                           /config/poisq.db   (RW)    (.lrc, cover.jpg, tags)
```

## How data is handled

- **`/data/navidrome.db`** is read-only: the service reads the dictionary of artists, albums and tracks for fast search (`db.LoadLibraryVocabulary`), syncs the track list (`metadata.LibraryScanner.SyncFromNavidromeDB`), checks that artists exist for biographies and gets file paths for Cast. At startup, `db.RemoveLegacyEnrichment` runs once to remove the obsolete `_poisq_enrichment` table and old `[poisq:`/`[ndss:` insertions, if they're left over from earlier versions.
- **`/config/poisq.db`** is the service's own SQLite database (WAL, `foreign_keys=ON`), which stores the track index, the `lyrics_jobs` queue, the provider cache, Staging proposals, encrypted API keys, alignment confidence, Cast settings and the entire biography subsystem.
- **`/music`** is the shared volume with audio files. Writes (`.lrc`, `cover.jpg`, tag rewrites) always pass through `security.PathGuard` and go through a temporary `.poisq_tmp_*` file with an atomic `os.Rename`.

## Background processes at startup

After both HTTP servers start, `main.go` launches four background loops governed by a shared shutdown context (`SIGINT`/`SIGTERM`, graceful shutdown of up to `10s`):

1. **Lyrics queue worker (`worker.QueueProcessor`)**: every `4s` (or immediately on a `Wake()` signal) it picks up lyrics search and karaoke alignment jobs.
2. **Alias sync (`search.AliasManager`)**: `5s` after startup and then every `24h` it fetches `aliases.json` from `ALIASES_SYNC_URL`.
3. **Biography coordinator (`artistbio.Coordinator`)**: processes the queue of requests to gather and synthesize Russian biographies one at a time.
4. **Navidrome sync (`runBackgroundSync`)**: right after startup and then every `SYNC_INTERVAL` (`2m` by default) it rebuilds the in-memory search dictionary and updates the track catalog in `poisq.db`.

## Repository layout

| Directory | Purpose |
|---|---|
| `cmd/proxy` | Service entry point, dependency wiring and server lifecycle. |
| `internal/proxy`, `internal/search` | Subsonic/Native proxy, the multi-level search engine, fan-out and response merging. |
| `internal/lyrics`, `internal/aligner` | Lyrics providers, the tournament, consensus, the LRC parser, the `poisq-aligner` client. |
| `internal/artistbio` | Artist identification, 7 catalog sources, web search, biography validation and synthesis. |
| `internal/ai`, `internal/keypool` | Groq (Chat/Whisper) and Gemini clients, Needleman–Wunsch alignment, the key pool with LRU and quotas. |
| `internal/metadata`, `internal/tagger` | Folder scanner, MusicBrainz, cover selection and filtering, CP1251 mojibake, the atomic `ffmpeg`-based tagger. |
| `internal/worker`, `internal/db` | Background job queue, telemetry, work with `poisq.db` and `navidrome.db`. |
| `internal/cast` | Music Assistant integration and the `poisqCast*` Subsonic endpoints. |
| `internal/admin` | HTTP server and the embedded SPA interface of **poisq Studio** (`internal/admin/ui`). |
| `internal/security`, `internal/cache`, `internal/httpclient` | AES-256-GCM encryption, `PathGuard`, `AdminGuard`, cache/singleflight, circuit breaker and rate limiter. |
| `aligner/` | The Python service `poisq-aligner` (HTTP API, running `aligneval.py`, confidence scoring). |
| `tools/aligneval/` | The `aligneval.py` alignment pipeline that `poisq-aligner` runs. |
| `app/ios/` | The native iOS client `Poisq` (SwiftUI, `PoisqKit`, widgets, CarPlay, Siri). |
