# Lyrics, the tournament and the aligner

The lyrics search and sync subsystem (`internal/lyrics`, `internal/worker`, `internal/ai`, `internal/aligner`, `aligner/`) runs asynchronously through a background queue and atomically writes finished `.lrc` files next to the audio files in `/music`.

## Lyrics providers

`TournamentOrchestrator` has 4 providers (`6s` timeout, `6s` duration tolerance, each with its own `ProviderLimiter` and `CircuitBreaker`):

| Provider | Limit / breaker | How lyrics are fetched | Formats |
|---|---|---|---|
| **LRCLIB** (`lrclib.net`) | 4 concurrent / `150ms`, breaker `4/3m` | Exact `GET /api/get` over artist variants → fallback `GET /api/search`. | `lrc`, `plain`, `instrumental` |
| **Yandex Music** (`api.music.yandex.net`) | 3 concurrent / `250ms`, breaker `4/3m` | Track search → with an OAuth token, a `/tracks/{id}/lyrics?format=LRC` request signed with **HMAC-SHA256** (`timeStamp` + `sign`) → fallback to the public `/tracks/{id}/supplement`. | `lrc`, `plain` |
| **NetEase Cloud Music** (`music.163.com/weapi`) | 3 concurrent / `250ms`, breaker `3/3m` | Encrypted `weapi` (double AES-128-CBC + RSA-1024 NoPadding): `/weapi/cloudsearch/pc` → `/weapi/song/lyric`. | `lrc`, `plain`, `instrumental` |
| **Genius** (`genius.com`) | 2 concurrent / `300ms`, breaker `3/3m` | `/api/search/multi` → HTML download (strictly `https://*.genius.com`), extraction of `div[data-lyrics-container="true"]` and junk cleanup (`Contributors`, `Embed`). | `plain` |

## Candidate scoring and the tournament

### Scoring (`internal/lyrics/matcher.go`)

Before comparison, `CleanTitle` removes harmless edition notes in brackets (`deluxe`, `remastered`, `юбилейное`), but keeps and strictly compares version markers (`live`, `remix`, `acoustic`, `instrumental`, `slowed`, `reverb`, `минусовка`). On a version conflict, a title mismatch or a duration difference beyond the tolerance, the candidate is rejected immediately.

Candidates that pass the filter get a total score on a `0..100` scale (acceptance threshold **`60.0`**):

```text
Total = Title × 30 + Artist × 25 + SyncBonus × 25 + Duration × 15 + Album × 5 - CensoredPenalty
```

- `SyncBonus`: `1.0` for `lrc`/`instrumental`, `0.25` for `plain`.
- A weak artist match (`0.4`) is allowed only with an exact duration match (`≤ 2.0s`).
- Censored lyrics with asterisks inside words get a `-10` penalty.
- Placeholder and truncated lyrics (starting with `[Куплет 2]` (*Verse 2*) without the first verse) are discarded by `IsDefectiveLyrics`.

### The four tournament phases (`internal/lyrics/tournament.go`)

The tournament queries providers in parallel and stops early as soon as a full `LRC` confirmed by consensus is found:

1. **The original query** (`artist`, `title`, `album`, `duration`).
2. **Local variants** (`GenerateQueryVariants`, up to 4): artist spelling variants (`МакSим`/`MakSim`, transliteration, `PrimaryArtist` without `feat.`) and the cleaned title.
3. **Discovery of the real name** (`discovery.go`, up to 4): aliases from MusicBrainz plus a search by title and duration alone (`±2s`) in LRCLIB, Yandex and NetEase; `LLMArtistJudge` checks ambiguous names.
4. **LLM query expansion** (`LLMQueryExpander`, up to 3 variants, cached in the `ai_alias_cache` table).

### Cluster consensus (`internal/lyrics/consensus.go`)

To keep lyrics of a different song out, providers vote (1 best candidate per provider, at least 20 words):
- Text similarity is measured with the Dice coefficient over a multiset of words.
- Two providers agree at a similarity of `≥ 0.80`; a cluster is confirmed at size `≥ 2`.
- An LRC is considered full (`IsFullLRC`) if it has at least `max(8, 0.7 × median line count)` lines, its timestamps are monotonic, and the last timestamp falls within `[0.35 × duration, duration + 10s]`.
- Selection priority: a full LRC from the cluster → a full LRC of a close edition (`sim ≥ 0.60`) → the best plain text from the cluster as the reference for acoustic alignment.

## Job queue (`internal/worker/queue_processor.go`)

The background worker runs in **a single goroutine**, checking the queue every `4s` (or immediately on `Wake()`) and processing up to 5 jobs per pass. On restart, stuck `running` jobs go back to `pending` (`RequeueOrphaned`).

| Job type (`job_type`) | What runs |
|---|---|
| `tournament` | Only the provider tournament, without AI or alignment. |
| `ai_consensus` | Tournament + LRC cleanup/merging by an LLM (`LyricsCleaner.BuildConsensus`). |
| `whisper_karaoke` | Forced acoustic alignment (if plain text already exists, the tournament is skipped). |
| `full_pipeline` *(default)* | Tournament → LLM cleanup if an LRC was found → otherwise acoustic alignment (`poisq-aligner` or cloud mode). |

Failure handling: up to 3 attempts with quadratic backoff (`15s`, `60s`); when quotas are exhausted or keys are cooling down, the job moves to `waiting_quota` without using up attempts. Every step is written to a telemetry ring buffer (`JobTelemetryTracker`, up to 200 jobs) and to `lyrics_jobs.error_log`.

## Two ways to create karaoke timings

### 1. The local `poisq-aligner` sidecar (recommended)

Enabled when `ALIGNER_URL` is set and the track has a reference text (`≥ 3` lines). If the service is unavailable (`ErrUnavailable`), the worker automatically falls back to cloud mode.

Pipeline (`aligner/runner.py` → `tools/aligneval/aligneval.py`):
1. **Vocal separation**: `Demucs` (`htdemucs`, `--two-stems=vocals`) plus downsampling to 16 kHz mono.
2. **ASR anchor ensemble**: 6 Groq Whisper runs (`vocals`, `prompt`, `mix`, `chunks` of 40s, `turbo`, sped-up `fast` at `1.15×`), Needleman–Wunsch alignment and median merging.
3. **Windowed and contextual `Qwen3-ForcedAligner-0.6B` pass**: refines line boundaries in `±1.5s` windows and with neighboring lines (`ctx`).
4. **Independent `MMS_FA` arbiter (`wav2vec2` CTC)**: checks the same contextual windows; on a disagreement of `> 1.0s`, the median of the estimates is taken.
5. **Post-processing**: filling gaps (`fill_gaps`), fixing stretched starts by RMS (`fix_stretched_starts`), snapping edges to the voice and leading timestamps by `ALIGNER_LEAD` (`0.5s`).

#### Confidence scoring (`aligner/confidence.py`)

A confidence level is computed for each line and stored in the `lrc_confidence` table:

| Level | Main conditions |
|---|---|
| `high` | The line was found, the difference from MMS is `≤ 0.3s`, no arbitration conflicts or stretches. |
| `medium` | A difference from MMS of `0.3..0.5s`, an estimate spread of `> 0.8s`, MMS arbitration kicked in, a stretch was fixed, or ASR support is `< 50%`. |
| `low` | The line wasn't found (estimated from neighbors), was aligned blindly (`filled`), differs from MMS by `> 0.5s` (or `> 0.3s` for repeated lines), or breaks monotonicity. |

If the share of `low` lines doesn't exceed **`25%`** (`LowRatio <= 0.25`), the track gets the `verified` status; problem lines are highlighted in the Studio timing editor.

### 2. Cloud mode (`Groq Whisper` + Needleman–Wunsch)

Used when `ALIGNER_URL` isn't set (or `poisq-aligner` is unavailable):
1. `AudioTranscoder` compresses the track in memory with `ffmpeg` (16 kHz mono, Opus 32 kbit/s, a `100–7500 Hz` band-pass filter, `15 MiB` limit).
2. `GroqWhisperClient` gets word-level timestamps (`whisper-large-v3`, fallback `whisper-large-v3-turbo`) and caches them in `provider_cache` under the `whisper_words_v3` key.
3. `SanitizeWhisperTimeline` removes typical silence hallucinations and applies **word duration clamping** (fixes words stretched over an instrumental break).
4. `needleman_aligner.go` runs a global Needleman–Wunsch DP alignment between the words of the reference text and Whisper's words, interpolates gaps and snaps lines to the physical word starts (`SnapLRCToAcousticWordsStats`). The LLM pass at this stage is off by default; it can be enabled with `KARAOKE_USE_GEMINI=true`.

## Atomic `.lrc` writing

`AtomicLRCWriter` (`internal/lyrics/atomic_writer.go`) checks the target path through `PathGuard`, writes the file to a temporary `.poisq_tmp_*.lrc` with mode `0644` and replaces `<track>.lrc` via `os.Rename`.
