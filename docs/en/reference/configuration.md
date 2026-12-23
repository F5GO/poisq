# Environment variables

All settings are read from environment variables when the process starts. Only variables actually used in the `poisq` and `poisq-aligner` code are listed below.

## Core `poisq` variables {#core-poisq-variables}

Loaded in `internal/config/config.go`:

| Variable | Default | Description |
|---|---|---|
| `LISTEN_ADDR` | `:4534` | Address and port of the public Subsonic proxy. |
| `ADMIN_LISTEN_ADDR` | `:4535` | Address and port of the **poisq Studio** web panel. |
| `LAN_LISTEN_ADDR` | *(empty: disabled)* | Home port of the transparent proxy, for example `:4536`: regular Subsonic clients and the Navidrome web UI on the home network. Answers only private and VPN addresses. Don't forward it to the internet. |
| `NAVIDROME_URL` | `http://navidrome:4533` | URL of the upstream Navidrome (`http://` or `https://`). |
| `NAVIDROME_DB_PATH` | `/data/navidrome.db` | Path to Navidrome's SQLite database (opened for reading). |
| `POISQ_DB_PATH` | `/data/poisq.db` | Path to poisq's own SQLite database; keys are stored next to it. A folder separate from Navidrome is recommended: `/config/poisq.db`. |
| `MUSIC_PATH` | `/music` | Library root for `PathGuard`, the scanner, LRC and the tagger. |
| `POISQ_SECRET_KEY` | *(empty)* | Master key for encrypting `api_keys` (AES-256-GCM). If unset, a `.poisq_master_key` file (`0600`) is created automatically next to `POISQ_DB_PATH`. |
| `SYNC_INTERVAL` | `2m` | How often the search dictionary and track catalog are synced with `navidrome.db`. |
| `TRUSTED_PROXIES` | `127.0.0.0/8,::1/128,10.0.0.0/8,172.16.0.0/12,192.168.0.0/16,fc00::/7` | CIDRs/IPs of reverse proxies whose `X-Forwarded-*`, `CF-*` and `Remote-User` headers the server trusts. `none` disables trust for everyone. |
| `LOCAL_NETWORKS` | *(empty)* | Extra networks allowed to reach Studio and the home port. Private, VPN (`100.64.0.0/10`) and local addresses are always allowed. |
| `CLIENT_IP_HEADER` | `X-Real-IP` | The single client address header that your reverse proxy overwrites. poisq doesn't trust any other address headers. |
| `LOG_LEVEL` | `info` | Log level (`debug`, `info`, `warn`, `error`). |
| `ALIASES_FILE` | `/data/aliases.json` | Local file with user aliases (takes precedence over built-in and remote ones). |
| `ALIASES_SYNC_URL` | `https://raw.githubusercontent.com/F5GO/poisq/main/aliases.json` | URL for the daily alias sync. |
| `ENABLE_DEBUG_API` | `false` | Enables the diagnostic routes `/_smart/test` and `/_smart/aliases` on port `:4534`. |
| `BIO_FIRST_REQUEST_WAIT` | `25s` | How long a `getArtistInfo2` request waits for the background biography build on first access. Allowed range: `5s..30s`. |
| `BIO_DAILY_LIMIT` | `200` | How many biographies per day may be built automatically when an artist is viewed. `0` means only manually from Studio. |
| `ALIGNER_URL` | *(empty)* | Base URL of the `poisq-aligner` service (for example `http://aligner:4540`). If empty, karaoke runs in cloud mode. |
| `ALIGNER_TOKEN` | *(empty)* | Bearer token for authorizing requests to `poisq-aligner`. |
| `ALIGNER_MUSIC_PATH` | *(empty)* | Library root inside the `poisq-aligner` container, if it differs from `MUSIC_PATH`. |

## Additional `poisq` module variables {#additional-poisq-variables}

Read directly by the corresponding packages:

| Variable | Read in | Default | Description |
|---|---|---|---|
| `ADMIN_HOSTS` | `internal/security/admin_guard.go` | *(empty)* | Comma-separated list of extra allowed `Host` values for Studio (DNS rebinding protection). |
| `LLM_PRIMARY` | `cmd/proxy/main.go` | `groq` | Primary LLM provider in `FallbackGenerator`: `groq` → `gemini` by default; `gemini` reverses the order to `gemini` → `groq`. |
| `GROQ_LLM_MODEL` | `internal/ai/groq_chat.go` | *(auto)* | Pins the Groq chat model instead of auto-discovery via `/openai/v1/models`. |
| `GEMINI_MODEL` | `internal/ai/gemini_client.go` | `gemini-3.8-flash` | Overrides the Gemini model (the deprecated `gemini-2.0-flash` and `gemini-2.5-flash` are forcibly replaced with `gemini-3.8-flash`). |
| `KARAOKE_USE_GEMINI` | `internal/ai/karaoke_merger.go` | `false` | When `true`, adds an extra LLM pass on top of the Needleman–Wunsch DP alignment in cloud karaoke. |
| `LYRICS_YANDEX_TOKEN` / `YANDEX_MUSIC_TOKEN` | `internal/lyrics/tournament.go` | *(empty)* | Fallback Yandex Music OAuth token from the environment, if no `yandex` key is added to the Studio pool. |

## `poisq-aligner` variables {#poisq-aligner-variables}

Read in `aligner/server.py` and `aligner/runner.py`:

| Variable | Default | Description |
|---|---|---|
| `ALIGNER_LISTEN` | `0.0.0.0` | Listening interface of the HTTP server. |
| `ALIGNER_PORT` | `4540` | HTTP server port. |
| `ALIGNER_TOKEN` | *(empty)* | If set, every route except `/healthz` requires `Authorization: Bearer <token>`. |
| `MUSIC_ROOT` | `/music` | Library root folder (`realpath` validation, protection against escaping the root). |
| `ALIGNER_CACHE_DIR` | `/cache` | Cache directory: models (`HF_HOME`, `TORCH_HOME`), saved stems/ASR and job result JSON. |
| `ALIGNER_THREADS` | `0` | CPU thread limit (`OMP_NUM_THREADS`, `MKL_NUM_THREADS`). `0` means no explicit limit. |
| `ALIGNER_KEEP_WORKDIRS` | `30` | How many of the latest per-track work directories (with `track_vocals16k.wav` and `asr_*.json`) to keep in the cache. |
| `ALIGNER_LEAD` | `0.5` | LRC timestamp lead in seconds (`max(0, start - lead)`). |
| `ALIGNER_MAX_SEC` | `1500` | Maximum track duration in seconds (25 minutes). |
| `ALIGNER_JOB_TIMEOUT` | `5400` | Hard timeout of one alignment job in seconds (90 minutes). |
| `ALIGNER_ASR_VARIANTS` | `vocals,prompt,mix,chunks,turbo,fast` | Set of Groq Whisper runs used to build the median anchor. |
| `ALIGNER_DEMUCS_DEVICE` | *(auto)* | Device for Demucs (`""` for auto cuda/cpu, `cpu`, `mps`). |
| `ALIGNER_QWEN_DEVICE` | `cpu` | Device for `Qwen3-ForcedAligner-0.6B` (`cpu` or `mps`). |
| `GROQ_API_KEY` | *(empty)* | Fallback Groq key, if none is passed in the `POST /v1/jobs` body. |
