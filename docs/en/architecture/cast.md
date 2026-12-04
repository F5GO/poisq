# Playback on speakers (Music Assistant)

The Cast subsystem (`internal/cast`, `internal/proxy/cast_auth.go`) lets music clients that support the `poisq` OpenSubsonic extension (version `1`) send tracks and queues from Navidrome directly to speakers and rooms managed by a **Music Assistant** server.

## How it works

1. In **poisq Studio → «Настройки → Колонки»** (*Settings → Speakers*) you set the Music Assistant server URL (usually `:8095`), a long-lived Bearer token (encrypted and stored in `api_keys` under the `music_assistant` provider), a file source (`filesystem*`) pointing at the same library folder as Navidrome, and the list of allowed speakers. The configuration is stored in the `settings` table under the `"cast"` key.
2. The proxy announces `{"name":"poisq","versions":[1]}` support to clients in `getOpenSubsonicExtensions`.
3. When a client calls `/rest/poisqCast*`, the proxy (`internal/proxy/cast_auth.go`) verifies its Subsonic credentials (`u`, `t`, `s`, `p`, `apiKey`) with a `GET /rest/ping` request to Navidrome and caches a valid session for **5 minutes** (up to 1000 entries).
4. `cast.Service` translates Navidrome track IDs into Music Assistant URIs: it reads the library roots from `navidrome.db` (`library`) and the track path (`media_file`), computes the relative path and builds `<provider>://track/<relPath>`.
5. Commands are sent to Music Assistant over HTTP JSON-RPC (`POST <URL>/api`, `Authorization: Bearer <token>` header, `10s` timeout, `25s` for `play_index` because MA responds only after the speaker starts; `4 MiB` response limit).

## `/rest/poisqCast*` endpoints

All routes support `GET`, `POST` (form-urlencoded) and an optional `.view` suffix, and responses come in the standard OpenSubsonic JSON envelope (`version: "1.16.1"`, `type: "poisq"`, `openSubsonic: true`):

| Route | Parameters | Description |
|---|---|---|
| `/rest/poisqCastZones` | — | Returns the available and enabled speakers from the allowed list (`castZones`: `id`, `name`, `state`, `volume`). |
| `/rest/poisqCastPlay` | `zone`, `id` *(repeatable, up to 2000)*, `offset` *(seconds, optional)* | Clears the speaker's queue, immediately starts the first track at `offset` and loads the rest of the queue in the background. |
| `/rest/poisqCastControl` | `zone`, `action`, `position`, `volume`, `id`… | Controls playback, volume and the queue of the selected zone. |
| `/rest/poisqCastStatus` | `zone` | Returns the current queue and speaker state (`castStatus`: `state`, `index`, `position`, `volume`). With `state == "playing"`, the position is interpolated from `ElapsedUpdated`. |

### `action` values in `poisqCastControl`

| `action` | Music Assistant command | Notes |
|---|---|---|
| `play`, `pause`, `stop`, `clear`, `next`, `previous` | `player_queues/<action>` | Basic control. `stop` and `clear` cancel the background queue loading. |
| `seek` | `player_queues/get` → `player_queues/play_index` | Seeks the current index to `position` (in seconds). |
| `index` | `player_queues/play_index` | Jumps to track number `position` (waiting, if needed, until the background tail has loaded that index). |
| `remove` | `player_queues/delete_item` | Removes the queue item at `position` (after background loading finishes). |
| `add` | `player_queues/play_media` (`option: "add"`) | Appends up to 2000 tracks (`id`…) to the end of the queue. |
| `volume` | `players/cmd/volume_set` | Sets the speaker volume (`volume` is clamped to `0..100`). |

## Background loading of long queues

So that playback on a speaker starts instantly even for playlists of hundreds of tracks (`internal/cast/service.go`):
- `Play` synchronously sends only **the first track** (`player_queues/clear` → `play_media` → `play_index`).
- The remaining tracks (up to `maxCastQueueIDs = 2000`) are appended by a separate background goroutine `appendTail` in chunks of **5 tracks** (`tailChunk = 5`, `2m` timeout).
- Per-zone locks and synchronization with the tail guarantee that a new `Play`, `stop`/`clear`, `add`/`remove` or an `index` jump won't race with background loading.

## Subsonic error codes

| Code | Cause |
|---|---|
| `0` | Cast isn't configured (`ErrNotConfigured`) or communication with Music Assistant failed. |
| `10` | A required parameter is missing (`zone`, `id`, `action`). |
| `40` | Subsonic authentication error (`Wrong username or password`). |
| `70` | Unknown speaker (`ErrUnknownZone`) or unsupported method. |
