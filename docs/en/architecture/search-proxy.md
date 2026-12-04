# Smart search and the Subsonic proxy (:4534)

The public server (`internal/proxy`, `internal/search`) acts as a transparent reverse proxy in front of Navidrome. All ordinary requests pass through unchanged, while search, artist biographies, the OpenSubsonic extension announcement and Cast endpoints are handled by interceptors.

## Which routes are intercepted

| Route | Handling |
|---|---|
| `/rest/search`, `/rest/search2`, `/rest/search3` *(including `.view` and `ND_BASEURL` prefixes)* | Extracts the query from `query`/`q`/`any` (GET or an `application/x-www-form-urlencoded` POST up to 1 MiB), runs smart search and fans out up to 4 requests to Navidrome, merging JSON/XML. |
| `/api/search`, `/api/song*`, `/api/album*`, `/api/artist*` | Support for the Navidrome web UI and Feishin: rewrites the `title`/`name`/`_search`/`query`/`q` parameters or the JSON `filter` parameter without fan-out (only non-ASCII characters are lowercased). |
| `/rest/getArtistInfo2` *(including `.view`)* | Substitutes the verified Russian biography from `artistbio` and starts generation on demand if there is none. |
| `/rest/getOpenSubsonicExtensions` | Injects the `{"name":"poisq","versions":[1]}` extension into Navidrome's JSON and XML responses (`200 OK`, up to 2 MiB). |
| `/rest/poisqCast*` | Checks Subsonic authentication via `/rest/ping` (5-minute cache) and hands off to `internal/cast`. |
| `/_smart/test`, `/_smart/aliases` | Search diagnostics and a read-only view of aliases (active only with `ENABLE_DEBUG_API=true`, otherwise `404`). |

## Search dictionary and aliases

The dictionary (`internal/search/dictionary.go`) is built from the `artist`, `album` and `media_file` tables of `navidrome.db` every `SYNC_INTERVAL` (`2m`) and indexed into four in-memory structures at once:

- **Prefix tree (`Trie`)**: each node caches up to 20 best matches in descending weight order, so prefix search runs in `O(L)`.
- **Exact index (`exactMap`)**: instant lookup by string.
- **Length buckets (`tokensByLen`)**: for fuzzy search within the window `[len - maxDist, len + maxDist]`.
- **First-rune buckets (`tokensByRune`)**: speed up fuzzy prefix search.

Entity weights: artist `1000`, album `500`, track `100`, plus `playCount × 5`. For multi-word titles, individual words are indexed too (2 characters or longer, excluding 29 stop words such as `the`, `of`, `and`, `или`), linked to the parent entity (`ParentEntity`).

Aliases (`internal/search/alias_manager.go`, weight `800`) are assembled by priority:
1. The built-in `embedded_aliases.json` (**439** colloquial and transliteration aliases, for example `киш → Король и Шут`, `перцы → Red Hot Chili Peppers`, `метла → Metallica`).
2. The remote file from `ALIASES_SYNC_URL` (refreshed `5s` after startup and then every `24h`, `1 MiB` limit).
3. The local `ALIASES_FILE`: the highest priority, it overrides matches.

## Multi-level query pipeline

For each incoming query (`internal/search/engine.go`), a set of variants is generated first (`GenerateVariants`): the original text, the swapped QWERTY ↔ ЙЦУКЕН keyboard layout (`SwapLayout`), two-way phonetic transliteration (`enMultiCharPatterns`: 66 rules, `ruMultiCharPatterns`: 39 rules), collapsing and doubling of consonants (`of → off`, `offspring → ofspring`), `u↔oo` and `k↔c` substitutions, and removal of the articles `the`/`зе`/`де`.

Then two modes run (results are cached in `queryCache`, up to 4096 entries, reset when the dictionary version changes):

1. **Short queries (`≤ 3` runes)**:
   - prefix search in the `Trie` over the variants (a `+1000` bonus when the alphabet matches the input);
   - fuzzy prefix search (`dist ≤ 1`);
   - fallback to the swapped layout.
2. **Long queries (`≥ 4` runes)**:
   - a fast pass: exact match (`+2000`) and prefix search in the `Trie`, collecting up to 4 unique candidates;
   - fuzzy phrase and prefix search based on Damerau–Levenshtein distance (`AllowedMaxDistance`: `0` for `≤2`, `1` for `3..4`, `2` for `5+` runes);
   - for multi-word queries, phrase voting (`MatchPhraseTokens`: each significant word votes for its parent entity; an entity with `≥ 2` votes wins) or word-by-word fuzzy correction;
   - fallback to the swapped layout.

## Fan-out, merging and client adaptation

`search.ExpandQuery` builds up to **4 unique queries** in priority order: the rewritten query (`RewrittenQuery`), the original query, the query without stop words, an alternate transliteration/layout (`AlternateQuery`) and additional candidates.

If there's more than one query or the text changed, `FanoutManager` (`internal/proxy/fanout.go`):
1. Checks the in-memory response cache (`MemoryCache`: `2048` entries, TTL `45s` on the server / `30s` for merged responses), keyed by `authKey` (SHA-256 of the Subsonic credentials and authorization headers).
2. Coalesces identical concurrent requests via `SingleFlight`.
3. Runs parallel `GET` requests to Navidrome with a shared `5s` timeout and a `10 MiB` response limit (the `artistCount`/`albumCount`/`songCount` pagination ceiling is `500`, default `20`).
4. Merges the results (`merge_json.go` / `merge_xml.go`): deduplicates `artist`, `album` and `song` by `id` and trims to the requested limit.

### Title decoration for third-party clients

Many third-party Subsonic clients (Arpeggi, Amperfy, play:Sub, iSub) re-filter the server's results on the device by the user's search string and hide the found `The Offspring` if the user typed `офспринг`.

For every client except the native `c=poisq`, the proxy (`internal/proxy/client_adapter.go`) automatically appends the original query in parentheses to `name`/`title` if it isn't there already:

```text
The Offspring → The Offspring (офспринг)
```

The `c=poisq` client gets clean titles without parentheses.

## Proxy headers and CORS

- If the sender's IP isn't in `TRUSTED_PROXIES`, the server strips the incoming `Forwarded`, `X-Forwarded-*`, `X-Real-IP`, `True-Client-IP`, `CF-Connecting-IP`, `CF-Visitor` and `Remote-User` headers, preventing spoofing.
- Requests with an `Origin` header get CORS headers (`Access-Control-Allow-Origin: <origin>`, no `Access-Control-Allow-Credentials`, `Vary: Origin`), and `OPTIONS` requests get `204 No Content`.
