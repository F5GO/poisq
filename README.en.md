[Русский](README.md) | **English**

# poisq (v0.0.1) — a smart AI toolkit for your music library and a Subsonic proxy

**poisq** is a high-performance Go microservice for the [Navidrome](https://www.navidrome.org/) music server. It combines a very fast smart Subsonic search, careful AI-assisted tag cleanup following the **MusicBrainz Picard** standard, cascading lyrics lookup (**LRC Tournament** across 4 databases with smart search and lyrics cross-checking), karaoke generation (**Groq Whisper + Gemini 2.5 Flash**) and a built-in web admin panel.

Documentation: [f5go.github.io/poisq/en](https://f5go.github.io/poisq/en/)

---

## 🎯 Key features

### 1. Smart fuzzy search (public port `:4534`)
- **Forgot to switch the keyboard layout:** finds *Nirvana* for `Тшкмфтф` or *Кино* for `rbyj`.
- **Typed a name phonetically in Russian:** understands `офспринг` as *The Offspring* and `металика` as *Metallica*.
- **Made a typo:** fixes random mistakes such as `щеаызкштп` or `splean` on the fly.
- **Instant autocomplete from 1–2 letters:** suggests the artist right away (for example, `оф` -> *The Offspring*).
- **Clean proxy:** the public port `:4534` carries no extra logic. Lyrics are served to clients by Navidrome itself, which natively picks up `<filename>.lrc` files from the track folder.

### 2. Careful staged tag cleanup and library protection (port `:4535`)
- **Staging (no blind overwrites):** the scanner never renames files or overwrites tags blindly. All suggestions go into the `poisq.db` database, and the user decides with one click in the web interface.
- **One-click undo:** before any change the service saves a full JSON snapshot of the file's original tags. Any edit can be rolled back instantly.
- **MusicBrainz Picard standard (bit-perfect audio):**
  - The audio stream is never re-encoded (`ffmpeg -map 0 -c copy -map_metadata 0`).
  - For FLAC, the 16-byte `STREAMINFO MD5` checksum of the decoded audio is compared before and after writing tags. If it does not match, the file is left untouched.
  - All existing technical and user tags are preserved (`REPLAYGAIN_*`, `ISRC`, `BARCODE`).
- **Folder-as-Album Lock:** the algorithm analyzes the whole folder and refuses to split numbered albums into random compilations.

### 3. Encoding fixes and cover art
- **Mojibake Fixer (CP1251 -> UTF-8 NFC):** automatically repairs broken Cyrillic (Windows-1251 read as Latin-1) while protecting Western European names with umlauts (*Björk*, *Motörhead*), and forces Unicode NFC normalization (important on macOS).
- **High-resolution cover art:** if a folder has no good cover ($\ge 500\times500$), the service downloads the original from Cover Art Archive or Apple Music (**iTunes Search API at 3000x3000bb.jpg**) and saves `cover.jpg` atomically.

### 4. LRC lookup cascade (LRC Tournament across 4 databases)
Each request starts a parallel concurrent query (goroutine fan-out) to 4 sources:
1. **LRCLIB API** — an open international database of synced lyrics.
2. **Yandex Music API** — the main source for Russian-language music (supports HMAC-SHA256 signing and an OAuth token with a Plus subscription).
3. **NetEase Cloud Music (163.com)** — an Asian database, great for rare releases, soundtracks and electronic music.
4. **Genius API / scraper** — the reference text for rap, rock and underground music.

- **`provider_cache` table:** all raw responses are stored in SQLite, so the UI can switch between lyrics variants without new network calls.
- **Failure protection:** per-provider rate limiters, smart retry (exponential backoff + jitter) and a circuit breaker (a failing provider is disabled for 3 minutes).

### 5. AI validation and cloud karaoke (Groq Whisper + Gemini 2.5 Flash)
- **AI consensus (Gemini 2.5 Flash):** strips embedded translations (Chinese lines in NetEase), transliteration and structure markers (`[Verse 1]`, `[Chorus x2]`) from lyrics, and merges precise timestamps with the reference spelling.
- **Two-step karaoke generation:**
  1. *Audio -> Groq (`whisper-large-v3-turbo`):* the audio file is compressed in memory with `ffmpeg` into a light mono Opus stream (16 kHz, 32 kbps, ~1 MB) and sent to the Groq API with `timestamp_granularities=["word", "segment"]`. Accurate acoustic timestamps are ready in 1–2 seconds.
  2. *Merge -> Gemini 2.5 Flash:* the timestamps are combined with the reference lyrics, replacing recognition mistakes with fully correct lines aligned to the millisecond.
- **Atomic write:** the final verified synced lyrics are stored in `poisq.db` and written next to the track as `<filename>.lrc` (`.tmp` -> `os.Rename`).

### 5a. Precise karaoke timing: the alignment service (`poisq-aligner`)
For songs without a ready `.lrc`, the timing of each line can be computed from the audio itself by a separate service (`aligner/`):
Demucs separates the vocals → a Whisper ensemble (Groq) finds what is sung and where → Qwen3-ForcedAligner aligns each line in a window together with its neighbors →
an independent CTC aligner (MMS) arbitrates disputed spots. On 7 test songs the median error is **0.08–0.11 s**, and **80–88% of lines are within 0.3 s**.
- **Per-line confidence:** the service honestly flags doubtful lines (about 18% of lines get low confidence, and they contain 81% of the large errors). Studio's editor highlights them and has a "Next uncertain line" button.
- **Manual edits teach the system:** timings you correct in the editor are saved ("before → after") as real ground truth for testing and tuning the algorithm.
- **Safe fallback:** while the service is disabled or unavailable, the previous cloud mode (Groq Whisper + Gemini) keeps working. To enable it, run `docker compose --profile aligner up -d` and set `ALIGNER_URL` for poisq. Details are in [`aligner/README.md`](aligner/README.md).

### 6. Secure API key pool (AES-256-GCM + LRU)
- Keys are encrypted with **AES-256-GCM** using the service master key. The web interface shows only a mask (`AIza••••••cret`).
- **LRU rotation:** load is spread evenly across all active keys.
- **429 Too Many Requests:** the key goes into a **65-second** cooldown and the next key is used immediately.
- **Daily quota exhausted (RESOURCE_EXHAUSTED):** the key is marked `exhausted_daily` until the quota resets at midnight PST (~11:00 Moscow time).
- **Authorization errors (400/401/403):** the key is marked `invalid` and the UI shows a notice.
- When all keys are exhausted, the queue pauses safely without crashing.

---

## 🏛 Two-port architecture

```
[ Clients (Feishin, Symfonium, Web) ]            [ Administrator's browser ]
                 │                                            │
                 ▼                                            ▼
        Public port :4534                           Internal port :4535
     (smart search proxy only)                   (Admin UI & AI toolkit)
                 │                                            │
                 ├─────────────────────────┐                  │
                 ▼                         ▼                  ▼
       [ Navidrome (:4533) ]       [ Library: /music (rw) ] ◄─────┤
                 │                         ▲                      │
                 └─────────────────────────┴──────────────────────┘
                          (Navidrome natively reads
                           .lrc, cover.jpg and tags)
```

1. **Public port `:4534` (`LISTEN_ADDR`)**:
   - Intercepts search requests (`/rest/search*`, `/api/*`), fixes keyboard layout and typos, and merges the results (fan-out).
   - All other calls (including streaming and Navidrome's lyrics) are proxied transparently.
   - Admin functions and file writes simply do not exist on this port.
   - The Navidrome web interface is closed by default; "secure sign-in only" mode blocks plain Subsonic here (see [Storage and security](docs/en/reference/storage-security.md)). This is the only port exposed to the internet through FRP/CDN.
2. **Home port `:4536` (`LAN_LISTEN_ADDR`, disabled by default)**:
   - The classic transparent proxy with smart search for the home network: regular Subsonic clients and the Navidrome web interface.
   - The web interface filter and the "secure sign-in only" policy do not apply here. Never expose it to the internet.
3. **Internal port `:4535` (`ADMIN_LISTEN_ADDR`)**:
   - Serves the SPA control panel with a built-in frontend (`//go:embed`).
   - Binds to `127.0.0.1` or an internal VPN network.
   - Protected by HTTP middleware against CSRF and DNS rebinding; requests from public addresses, including through a proxy, are rejected (`LOCAL_NETWORKS`).

---

## 🚀 Quick start (Docker Compose)

### 1. `docker-compose.yml`

```yaml
services:
  # Official Navidrome music server
  navidrome:
    image: deluan/navidrome:latest
    container_name: navidrome
    user: "1000:1000" # UID:GID of the music owner
    security_opt: ["no-new-privileges:true"]
    cap_drop: ["ALL"]
    restart: unless-stopped
    environment:
      ND_SCANSCHEDULE: "15m"
      ND_LOGLEVEL: "info"
      ND_SESSIONTIMEOUT: "24h"
      ND_BASEURL: ""
    volumes:
      - /path/to/your/music:/music:ro
      - ./data:/data
    # The Navidrome port is not published: only poisq talks to it. At home use the poisq home port (:4536).
    # ports:
    #   - "4533:4533"

  # Smart search (:4534) + AI toolkit and control panel (:4535)
  poisq:
    image: ghcr.io/f5go/poisq:latest
    container_name: poisq
    user: "1000:1000"
    security_opt: ["no-new-privileges:true"]
    cap_drop: ["ALL"]
    read_only: true
    tmpfs: ["/tmp:size=256m,mode=1777"]
    restart: unless-stopped
    depends_on:
      - navidrome
    ports:
      # Public port — Subsonic and Secure Transport; the only one exposed to the internet
      - "4534:4534"
      # Home port — transparent proxy for the home network; NOT exposed to the internet.
      # Published only on the server's home-network address (LAN_BIND_IP in .env, for example 192.168.1.10):
      # a port published on all interfaces can accept internet clients as local under IPv6, rootless Docker or Docker Desktop
      - "${LAN_BIND_IP:-127.0.0.1}:4536:4536"
      # Internal admin port — reachable only from the host / SSH tunnel / VPN
      - "127.0.0.1:4535:4535"
    environment:
      LISTEN_ADDR: ":4534"
      ADMIN_LISTEN_ADDR: ":4535"
      LAN_LISTEN_ADDR: ":4536"
      NAVIDROME_URL: "http://navidrome:4533"
      NAVIDROME_DB_PATH: "/data/navidrome.db"
      POISQ_DB_PATH: "/config/poisq.db"
      ALIASES_FILE: "/config/aliases.json"
      MUSIC_PATH: "/music"
      # The master key is created automatically in /config/.poisq_master_key. If you already set POISQ_SECRET_KEY, keep its value
      SYNC_INTERVAL: "2m"
      LOG_LEVEL: "info"
    volumes:
      - ./data:/data
      - ./poisq-data:/config # poisq database and keys; Navidrome can't see them
      - /path/to/your/music:/music:rw
```

### 2. Start the containers

Create the data folders first and hand them to the user from `user:`:

```bash
mkdir -p data poisq-data && sudo chown 1000:1000 data poisq-data && sudo chmod 700 poisq-data
```

A service doesn't start after an update? [How to fix it](docs/en/operate/update.md#if-a-service-doesnt-start-after-an-update).

```bash
docker compose up -d
```

### 3. Access the services

- **Music players (Feishin, Symfonium, Amperfy, Web):**
  - Server address: `http://<IP_OR_DOMAIN>:4534`
  - Username and password: your Navidrome credentials.
- **poisq Studio control panel:**
  - Open in a browser: `http://127.0.0.1:4535` (or through an SSH tunnel: `ssh -L 4535:127.0.0.1:4535 user@server`).

---

## 🖥 poisq Studio control panel (:4535)

The interface uses a dark macOS / Linear-style theme and has 4 sections:

1. **Library health dashboard:**
   - Number of tracks and album folders.
   - Detector of missing and low-quality covers ($< 500\times500$).
   - Counter of files with broken CP1251 encoding.
   - Lyrics coverage (missing / plain / synced LRC / AI-verified).
   - Task queue monitoring with a worker pause button.
2. **Staging screen:**
   - Table of suggestions from MusicBrainz and the Mojibake Fixer with status filters.
   - "Current data (before)" $\leftrightarrow$ "Suggestion (after)" comparison.
   - **[Apply]**, **[Ignore]** and **[↩ Undo]** buttons.
   - In the track card: **manual tag editing** (title, artist, album, album artist, year) written to the file with undo support, and **single-track check** (MusicBrainz + cover for its folder) instead of auditing the whole library.
3. **LRC & AI karaoke manager:**
   - Track list with quick search and lyrics status filter.
   - One-click switching between variants from the provider cache (`provider_cache`).
   - Timestamp shifts of $\pm 100$ and $\pm 500$ ms.
   - Pipeline buttons: *"Query databases"*, *"AI consensus (Gemini 2.5)"*, *"Generate karaoke (Whisper + Gemini)"*.
   - *"Save to DB + write .lrc"* button for atomically saving the file next to the audio.
   - **Timing editor with a large waveform:** a list of lines (time and text are edited inline) and the track waveform with markers. A marker can be dragged with the mouse, nudged with the arrow keys (±0.1 s, ±0.01 s with Shift), played from, zoomed, and edits can be undone and redone. Doubtful lines (as rated by the alignment service) are highlighted in red and amber.
4. **API key pool management:**
   - Adding keys for Gemini, Groq, Yandex Music and Genius.
   - Rotation table with live cooldown counters (countdown in seconds) and daily limits until 11:00 Moscow time.

---

## ⚙️ Environment variables

| Variable | Default | Description |
| :--- | :--- | :--- |
| `LISTEN_ADDR` | `:4534` | Public address of the Subsonic proxy (smart search only) |
| `ADMIN_LISTEN_ADDR` | `:4535` | Internal address of the control panel and AI toolkit |
| `LAN_LISTEN_ADDR` | *(empty — disabled)* | Home port of the transparent proxy without encryption, for example `:4536`. Do not expose it through FRP/CDN |
| `NAVIDROME_URL` | `http://navidrome:4533` | URL of the upstream Navidrome instance |
| `NAVIDROME_DB_PATH` | `/data/navidrome.db` | Path to Navidrome's SQLite database |
| `POISQ_DB_PATH` | `/data/poisq.db` | Path to poisq's own SQLite database |
| `MUSIC_PATH` | `/music` | Library root directory (mounted `:rw`) |
| `POISQ_SECRET_KEY` | *(generated automatically)* | Master secret for encrypting API keys (AES-256-GCM) |
| `SYNC_INTERVAL` | `2m` | Interval of the background dictionary and track sync |
| `TRUSTED_PROXIES` | `127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7` | Reverse proxies (nginx, frpc, cloudflared) whose `X-Forwarded-*`, `X-Real-IP`, `CF-*` and `Remote-User` headers poisq accepts. These headers are removed for everyone else. `none` — trust nobody |
| `LOCAL_NETWORKS` | *(empty)* | Extra networks allowed to reach Studio and the home port. Private, VPN (`100.64.0.0/10`) and loopback addresses are always allowed |
| `LOG_LEVEL` | `info` | Log level (`debug`, `info`, `warn`) |
| `ENABLE_DEBUG_API` | `false` | Enables the `/_smart/*` diagnostic endpoints on port :4534 |
| `ALIGNER_URL` | *(empty)* | Address of the acoustic alignment service, for example `http://aligner:4540`. Empty — the previous cloud karaoke mode |
| `ALIGNER_TOKEN` | *(empty)* | Access token for the alignment service (if it is also set in the service) |
| `ALIGNER_MUSIC_PATH` | *(same as `MUSIC_PATH`)* | Library path inside the alignment container, if it differs |

---

## 🛠 Development

```bash
# Static analysis
go vet ./...

# Build the binary
go build -o bin/poisq ./cmd/proxy
```

## 📄 License

Copyright © 2026 Nikolay Oleynikov.

Licensed under the [GNU AGPL-3.0](LICENSE). You may use, modify and distribute the code. If you run a modified version as a service for other people, you must publish its source code under the same license.
