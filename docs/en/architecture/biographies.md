# Artist biographies

The biography subsystem (`internal/artistbio`, `internal/proxy/artist_info.go`, `internal/ai/biography_*.go`) ensures that music clients get a verified Russian-language artist description in `getArtistInfo2` (or an empty field instead of English or unverified text).

## Delivery via Subsonic `getArtistInfo2`

The proxy intercepts `GET` and `POST` requests to `/rest/getArtistInfo2` (and `.view`):

1. It checks the local effective biography (`Store.EffectiveBiography`, `75ms` read timeout).
2. If there's no finished biography and Navidrome's response is valid, it queues a job with `Coordinator.Request(ctx, artistID, false)` and waits for it to finish for up to `BIO_FIRST_REQUEST_WAIT` (`25s` by default, allowed range `5s..30s`).
3. The final decision when building the response:
   - If `poisq.db` has a manual description or a confirmed automatic biography, it's placed in the `biography` field (JSON and XML are rewritten strictly and safely).
   - If `poisq.db` has nothing but Navidrome returned Russian text (`DetectBiographyLanguage`: `QualityOK`, `ru`, confidence `≥ 0.90`, Russian share `≥ 0.80`), it's passed through unchanged.
   - Otherwise the `biography` field is cleared (`""`), so English text or markup never reaches clients.

## Manual edits take priority

In the `artist_biographies` table, the manual description (`manual_text`, `manual_source_url`) is stored separately from the reference to the automatic candidate (`automatic_candidate_id`).

- When saved through Studio, manual text must pass `DetectBiographyLanguage` (`ru`, `QualityOK`, `Confidence ≥ 0.90`, `RussianShare ≥ 0.80`).
- While `manual_text` is set, `EffectiveBiography` always returns it with the `Manual: true` flag, even if the background pipeline rebuilds the automatic version.
- The global biography cache reset in Studio clears automatic candidates, the web search cache and jobs, but **keeps all manual descriptions**.

## Coordination and lifecycle

`Coordinator` (`internal/artistbio/coordinator.go`) runs as a single sequential worker (a queue of 100 artists, a `20s` pause between starts, a `150s` job timeout, up to 2 retries with a `15s` pause). At service startup, `RecoverStaleJobs` moves interrupted `queued`/`running` jobs to `retryable`.

Job state machine (`artist_bio_jobs`):
- `queued` / `retryable` → `running` → `ready` | `no_data` | `retryable`.
- Live progress across 9 stages (`identity`, `catalog`, `source_validation`, `evidence`, `web_discovery`, `summary_edit`, `summary_rewrite`, `summary_verify`, `summary_store`) is shown in Studio in real time.

## Biography build stages (`SynthesisPipeline`)

### 1. Artist identification (`identity.go`, `resolver.go`)

To avoid mixing up namesakes, the artist's identity is matched against the local library (`TrackRepository.ArtistIdentityContext`: albums, tracks, years; other artists' albums where the artist is only a guest are excluded).

- Candidates are requested from **MusicBrainz** (up to 8 artists plus release groups and recordings), falling back to **Yandex Music** if MusicBrainz gives no confirmed match.
- Deterministic scoring weighs an MBID match (`1.0`), ISRC (`0.99`), name/transliteration equivalence (`+0.45`), and album and track overlap (`≥ 2` matches give `0.96`). The auto-confirmation threshold is **`0.95`**.
- In ambiguous cases (`Confidence ≥ 0.60`, no contradictions and a mandatory album/track overlap; "name only" candidates never reach the LLM), `LLMArtistJudge.ArbitrateIdentity` is called.
- The confirmed identity is cached in `artist_bio_identity` for **30 days**.

### 2. Gathering from 7 catalog sources (`ingestion.go`, `source_*.go`)

For a confirmed artist (up to 4 sources in parallel per artist, a global limit of 8), exact external links are first requested from MusicBrainz (`LookupArtistLinks`: Wikidata, Wikipedia, Deezer, Apple Music, Discogs, Yandex Music), and then 7 sources are queried:

1. **Wikipedia / Wikidata** (`source_exact.go`): only via exact links (`WikipediaURL`, `WikidataID`, the `P434 == mbid` property, or an exact `ru.wikipedia.org` title match that mentions a local album or tracks). The full text is trimmed to `8 KB`, cutting off the «Дискография» (*Discography*), «Примечания» (*Notes*) and «Ссылки» (*Links*) sections.
2. **Yandex Music** (`source_yandex.go`): `/artists/<id>/brief-info` (first without a key, on `401/403` with the `yandex` OAuth key).
3. **Deezer** (`source_deezer.go`): API album matching plus parsing the description block from the `/ru/artist/<id>` page.
4. **Apple Music** (`source_catalogs.go`): the `ru` catalog, `editorialNotes` (requires an `apple_music` key).
5. **Discogs** (`source_catalogs.go`): the profile with BB tags stripped (requires a `discogs` key).
6. **TheAudioDB** (`source_exact.go`): lookup by MBID (`strBiographyRU`, fallback `strBiographyEN`).
7. **Last.fm** (`source_exact.go`): `artist.getinfo` by MBID with HTML and footers stripped (requires a `lastfm` key).

### 3. Language check and validated translation (`language.go`, `validation.go`)

`DetectBiographyLanguage` deterministically rejects short texts (`< 80` letters), dangerous markup, excessive links and repetition, and then detects the language (`ru`, `uk`, `be`, `en`, `de`, `fr`, `es`, `it`, `pl`, `mixed`, `und`).

- Russian text (`Confidence ≥ 0.90`, `RussianShare ≥ 0.80`) is immediately `accepted`.
- Foreign text is translated in segments by `BiographyAI.Translate` with a strict check that protected entities (URLs, numbers, dates, quotes) are preserved, and passes an independent translation accuracy check (`VerifyGrounding`, threshold `≥ 0.95` and the `meaning:preserved` code).

### 4. Tavily web search (`web_search.go`)

If the catalog sources don't provide enough material (`< 2` independent providers or `< 1200` runes of text), and also in fallback mode for an unresolved artist with local albums, **Tavily Search** is used (requires a `tavily` key).

- A cascade of queries runs (`basic`, a release-specific refining query, `advanced` when sources are lacking).
- Low-quality domains (social networks, forums, lyrics and ticket sites) are blocked, Wikipedia mirrors are collapsed into a single `wikipedia` origin, and URLs are checked for SSRF.
- Results are cached in `artist_bio_web_cache` (90 days for non-empty, 30 days for empty).

### 5. Three-step AI synthesis (`biography_synthesis.go`, `artist_grammar_profile.go`)

With at least **2 independent sources**, synthesis runs strictly in JSON mode (the preferred Groq model is `openai/gpt-oss-120b`, with fallback):

1. **`Collect`**: extracts up to 6 fact cards from web snippets, deterministically discarding cards with invented numbers or years.
2. **`Edit`**: writes a coherent Russian biography (`150..1200` runes, `1..12` sentences). Before generation, `InferArtistGrammarProfile` deterministically determines the artist's number and gender (`solo male/female`, `duo`, `group`) to avoid agreement errors; after generation, the Cyrillic share, the absence of English dates and units, preservation of the original Latin name and the backing of every number are checked.
3. **`Verify`**: checks every sentence against the source fragments (`grounded`, confidence `≥ 0.90`). On failure, a second attempt runs with the verifier's feedback, and as a last resort only confirmed sentences are kept (`FilterGroundedSummary`).

A caption is automatically appended to the finished summary:
`Саммари создано ИИ на основе проверенных источников: <список>.` (*Summary created by AI from verified sources: &lt;list&gt;.*)

If synthesis fails (for example, only 1 source was found), the best `accepted` catalog candidate is chosen by rank (`ai_summary` > `official` > `yandex_music` > `wikipedia` > `apple_music` > `deezer` > `theaudiodb` > `lastfm` > `discogs`; original Russian takes precedence over a translation).
