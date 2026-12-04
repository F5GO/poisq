# HTTP API reference

The service exposes three groups of HTTP interfaces on separate ports: the public proxy (`:4534`), the Studio REST API v1 (`:4535`) and the internal HTTP API of the alignment service (`:4540`).

## 1. Public Subsonic proxy (`:4534`)

All standard Navidrome routes are proxied transparently. The intercepted and added routes are listed below (`internal/proxy`, `internal/cast`):

| Method | Path | Description |
|---|---|---|
| `GET`, `POST` | `/rest/search`, `/rest/search2`, `/rest/search3` *(and `.view`)* | Smart search with fan-out (up to 4 requests), JSON/XML merging and name decoration for clients with `c != poisq`. |
| `GET` | `/api/search`, `/api/song*`, `/api/album*`, `/api/artist*` | Rewrites search queries from the Navidrome web UI and Feishin. |
| `GET`, `POST` | `/rest/getArtistInfo2` *(and `.view`)* | Substitutes the verified Russian biography from `poisq.db`, waiting on demand up to `BIO_FIRST_REQUEST_WAIT`. |
| `GET` | `/rest/getOpenSubsonicExtensions` *(and `.view`)* | Adds the `{"name":"poisq","versions":[1]}` extension to Navidrome's response. |
| `GET`, `POST` | `/rest/poisqCastZones` *(and `.view`)* | List of available Music Assistant speakers (requires valid Subsonic authentication). |
| `GET`, `POST` | `/rest/poisqCastPlay` *(and `.view`)* | Start a queue on a speaker (`zone`, `id`…, optional `offset`). |
| `GET`, `POST` | `/rest/poisqCastControl` *(and `.view`)* | Speaker control (`zone`, `action`, `position`, `volume`, `id`…). |
| `GET`, `POST` | `/rest/poisqCastStatus` *(and `.view`)* | Playback status and interpolated position (`zone`). |
| `GET` | `/_smart/test?q=...` | Search pipeline diagnostics (active only with `ENABLE_DEBUG_API=true`). |
| `GET` | `/_smart/aliases` | Read-only list of active aliases (active only with `ENABLE_DEBUG_API=true`). |

---

## 2. REST API v1: poisq Studio (`:4535`)

All routes are protected by `AdminGuardMiddleware` (`Host` check against DNS rebinding plus a CSRF `Origin` check for state-changing requests) and a `4 MiB` request body limit.

### State, sync and diagnostics

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/v1/health` | Library statistics, number of tracks with problems (`issues`), worker pause state, `serverTime` and an `aligner` reachability check (`2s` timeout). |
| `POST` | `/api/v1/scan/sync` | Immediate sync of the track catalog from `navidrome.db`. |
| `POST` | `/api/v1/scan/audit` | Asynchronous (`202 Accepted`) MusicBrainz and cover audit: for one `trackId` or `limitFolders` (default `20`). |
| `POST` | `/api/v1/db/reset` | Reset `poisq.db` (`keepKeys` defaults to `true`) followed by an immediate resync from Navidrome. |
| `GET` | `/api/v1/debug/fs` | Diagnostics of the `/music` mount (`?sub=`) and sample paths from `navidrome.db`. |

### Library, media streams and covers

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/v1/tracks` | Track list: `?status=` (`all`, `synced`, `plain`, `none`, `mojibake`, `no_cover`, `uncertain`, `ready`), `?artist=`, `?album=`, `?albumArtist=` (exact match), `?sort=` (`artist`, `title`, `album`, `duration`, `lyrics`, `updated`), `?dir=desc`, `?q=` (smart search), `?limit=` (default `500`, max `2000`), `?offset=`. The response's `jobs` holds unfinished jobs of the listed tracks. |
| `POST` | `/api/v1/tracks/bulk` | An action (`action`: `lyrics`, `timings`, `audit`, `loudness`) on `ids` (up to 2000) or on everything matching a filter (`all: true` plus the list conditions). Running jobs and finished lyrics are not touched. |
| `GET` | `/api/v1/tracks/stream` | Audio streaming (`?id=`) with `Range`; falls back to Navidrome `/rest/stream` when the service account is configured. |
| `GET` | `/api/v1/tracks/waveform` | Loudness envelope (`?id=`, 100 `min/max` pairs per second, cached on disk). |
| `POST` | `/api/v1/tracks/tags` | Manual track tag editing (`trackId`, `title`, `artist`, `album`, `albumArtist`, `year`) recorded in the Staging history. |
| `GET` | `/api/v1/covers/local` | Local or embedded cover of a folder/track (`?path=&album=&artist=`). |
| `GET` | `/api/v1/covers/candidates` | Search for up to 12 cover candidates in Cover Art Archive and iTunes (`?artist=&album=&mbid=&path=`). |
| `GET`, `POST` | `/api/v1/covers/ai-resolve` | AI arbitration of an ambiguous folder (`path` or Staging `id`) that updates the proposal. |
| `GET` | `/api/v1/navidrome/artist-image` | Artist photo (`?artist=`) from `navidrome.db`, the cache, Navidrome or the folder. |
| `GET` | `/api/v1/navidrome/album-cover` | Album cover (`?album=&artist=&path=&trackId=`). |

### Lyrics and job queue

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/v1/lyrics/cache` | Track data (`?trackId=`), cached provider variants (`provider_cache`) and the `confidence` map. |
| `POST` | `/api/v1/lyrics/save` | Atomically save the `.lrc` and track status (`trackId`, `source`, `content`, `verified`, optional `confidence`, `corrections`). |
| `POST`, `DELETE` | `/api/v1/lyrics/delete` | Delete the `.lrc` from disk and clear the track's lyrics, `provider_cache` and `confidence`. |
| `POST` | `/api/v1/lyrics/clear-all` | Clear all lyrics found by Studio: the database, candidates, queue and `.lrc` files written by Studio. Your own `.lrc` files and ones modified after writing remain. Studio recognizes its files by the `[re:poisq Studio]` line it writes into every `.lrc`, even after a database reset. The body is an empty object `{}`. |
| `POST` | `/api/v1/lyrics/enqueue` | Enqueue a job (`trackId`, `jobType`: `tournament`, `ai_consensus`, `whisper_karaoke`, `full_pipeline`; or `enqueueAll: true`). |
| `GET`, `POST`, `DELETE` | `/api/v1/jobs` | `GET`: jobs of the `?view=` section (`active`, `problems`, `done`) with track titles, 100 at a time (`?offset=`), logs only for `?logs=id,id` (`?trackId=` for a single track's job); `POST`: pause the whole queue (`paused`); `DELETE`: delete (`?id=`). |
| `GET`, `POST` | `/api/v1/setup` | What's already configured; `POST {"show": bool}` shows or hides «Начало работы» (*Getting started*). |
| `GET` | `/api/v1/tasks` | Summary of background work: lyrics, fixes, checks, loudness, biographies. |
| `POST`, `DELETE` | `/api/v1/jobs/action` | An action on a job: `id`, `action` (`pause`, `resume`, `retry`, `delete`), `stage` (`resume` or `restart`). Without `id`: `retry-problems`, `clear-done`, `cancel-pending`. Pause and delete interrupt a running job. |

### Staging buffer (Fixes)

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/v1/staging` (`?group=1&category=&sure=&trackId=&after=` groups by album) | List of proposals (`?status=pending`, limit `300`) with on-the-fly cover rechecks. |
| `GET` / `POST` / `DELETE` | `/api/v1/staging/batch` | Progress, start and stop of an action (`action`: `apply`, `ignore`, `restore`, `undo`) on `ids`, on everything matching a filter (`all`, `category`, `sure`, `folder`, `trackId`) or on a batch (`batchId` for `undo`). `covers`: the selected covers. |
| `POST` | `/api/v1/staging/apply` | Apply one (`id`) or several (`ids`) proposals; optionally `coverUrl`. |
| `POST` | `/api/v1/staging/ignore` | Reject a proposal (`id`). |
| `POST` | `/api/v1/staging/undo` | Roll back an applied proposal (`id`). |
| `POST` | `/api/v1/staging/clear-covers` | Clear all `pending` cover proposals. |
| `POST` | `/api/v1/staging/clear-all` | Clear all `pending` proposals. |

### Biographies and settings

| Method | Path | Purpose |
|---|---|---|
| `GET` | `/api/v1/artist-biographies` | Search artists from `navidrome.db` (`?query=&limit=`, `1..50`). |
| `GET`, `PUT`, `DELETE` | `/api/v1/artist-biographies/detail` | `GET ?id=`: the card and job status; `PUT`: save a manual Russian biography; `DELETE ?id=`: go back to the automatic one. |
| `POST` | `/api/v1/artist-biographies/reset` | Reset the automatic biography cache, keeping manual descriptions. |
| `POST` | `/api/v1/artist-biographies/rebuild` | Force a rebuild of an artist's biography (`artistId`, `202 Accepted`). |
| `GET`, `POST`, `DELETE` | `/api/v1/keys` | List, add and delete keys in the encrypted pool (`?id=`). |
| `GET`, `POST` | `/api/v1/cast` | Read/save Music Assistant settings and live `Discover` of speakers/providers. |
| `GET`, `POST` | `/api/v1/navidrome/account` | Read/save/clear the Navidrome service account, verified with `/rest/ping`. |

---

## 3. `poisq-aligner` HTTP API (`:4540`)

When `ALIGNER_TOKEN` is set, every route except `/healthz` requires an `Authorization: Bearer <token>` header (compared with `hmac.compare_digest`).

| Method | Path | Description |
|---|---|---|
| `GET` | `/healthz` | Service status (`ok`, `version: "0.0.1"`, `queue`, `running`). |
| `POST` | `/v1/jobs` | Enqueue an alignment job (`2 MiB` body limit): `audio_path`, `lines` (`1..2000`, up to 600 characters each), `lang`, `track_id`, `groq_key`, `fresh`. Idempotent by `track_id` for active jobs. Returns `202 Accepted` with `{id, status: "queued"}`. |
| `GET` | `/v1/jobs/<id>` | Job state (`queued | running | done | error | cancelled`), the last 200 `progress` entries, `error`/`error_code` and the final `result` (`lrc`, `lines`, `summary`). Results are kept for 24 hours. |
| `DELETE` | `/v1/jobs/<id>` | Cancel a job (sends `SIGTERM` to the process group of a `running` job). |
