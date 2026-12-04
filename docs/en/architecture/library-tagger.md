# Library audit, covers and the tagger

The `internal/metadata` and `internal/tagger` subsystems keep the library's tags and covers clean. Every change first goes into a safe **Staging buffer** (`staging_changes`), and no file in `/music` is modified until the user explicitly confirms it in Studio.

## Sync and deduplication (`folder_scanner.go`)

`LibraryScanner.SyncFromNavidromeDB` runs at startup and then every `SYNC_INTERVAL` (`2m`):

1. Reads all records from `navidrome.db` (`media_file`), separating the main catalog from copy folders (`IsCopyPath` recognizes the suffixes `- копия`, `— копия`, `(копия)` (*copy*), `_copy`, `(1)`).
2. Deduplicates tracks on the fly by `TrackDedupKey(artist, title, durationBucket)`, preferring the main catalog over copies (unique tracks from copy folders are kept).
3. Checks the folder's local cover (`InspectFolderCover`) and whether a `.lrc` file exists next to the audio.
4. Checks `artist`, `title` and `album` for broken CP1251 encoding (`DetectAndFixMojibake`) and, if found, immediately creates a Staging proposal (`change_type="mojibake"`, `confidence=98`).
5. Normalizes macOS NFD sequences (`и+̆ → й`, `е+̈ → ё`), writes tracks in batches of 500 and runs `TrackRepository.DeduplicateTracks()` to clean up duplicates (ranked by being a non-copy, having `verified`/`synced` lyrics, having no mojibake, and cover resolution).

## Fixing CP1251 encoding (`mojibake_fixer.go`)

The detector works without external libraries using a built-in CP1251 → Unicode table and recognizes two classes of damage:
- **Form B (raw CP1251 bytes in invalid UTF-8)**: detected with `≥ 3` high bytes and a valid Russian word structure (both vowels and consonants present).
- **Form A (CP1251 read as Latin-1 and saved as UTF-8)**: to avoid damaging Western diacritics (`Björk`, `Motörhead`), it requires no Cyrillic, at least 3 characters from the `0xC0..0xFF`/`0xA8`/`0xB8` range making up `≥ 50%` of all letters, and a valid Cyrillic structure after decoding.

## Deep MusicBrainz audit and the Folder-as-Album Lock rule

The deep audit (`RunDeepAudit` / `RunTrackAudit`) is started from Studio and checks folders (skipping `IsCopyPath`):

- **Folder-as-Album Lock (`ComputeFolderAlbumLock`)**: if a folder has `≥ 2` tracks and at least half of them have a track number or a dominant album, the folder is treated as a whole album: the audit keeps a single album title and doesn't break it into singles.
- **MusicBrainz (`musicbrainz_client.go`)**: requests to `https://musicbrainz.org/ws/2` go through `ResilientClient`, limited to 1 request per `1100ms`. At `Score ≥ 85`, `musicbrainz` proposals are created (canonical artist, album, year, MBID), or an `artist_canonical` fallback. In the track and album artist, only the spelling of the folder's main artist changes (case-insensitively): other contributors separated by `;` (guests, remixers, compilation artists) are kept. The release artist is built from the full `artist-credit` with join phrases (`A & B`), not just from the first name.

## Audio recognition (`acoustic_identification.go`)

Untagged tracks (empty artist or `[Unknown Artist]`, empty title or one like "Track 01") without a recording MBID are recognized the way MusicBrainz Picard's "Scan" button does it:

1. **Fingerprint**: `fpcalc -json -length 120` (Chromaprint from the image's `chromaprint` package) with a 60 s timeout and bounded output. The fingerprint is stored in the `acoustic_fingerprints` table and recomputed only when the file (size or mtime) or the `fingerprinterVersion` changes.
2. **AcoustID**: `POST https://api.acoustid.org/v2/lookup` (gzip body, keys in the `Acoustid-App-Key` / `Acoustid-User-Key` headers). Only the fingerprint and duration are sent. The response already contains recordings, release groups, releases and track numbers, so no separate MusicBrainz requests are needed.
3. **Selection**: the best result by `score`, and within it a recording whose duration is within 7 s. Release: the album of the folder's neighboring tracks, then a studio album, then the earliest; compilations and live albums come last.
4. **Proposal**: at `score ≥ 0.90`, an `acoustid_match` proposal is created (the «Теги» (*Tags*) section); from 0.50 to 0.90, the options are shown in the track card for manual choice. Files change only after confirmation, with the usual undo.

A fingerprint is taken only on a button press: there are no automatic AcoustID requests. The «Распознать по звуку» (*Recognize by audio*) button is in the track card and in «Исправления» (*Fixes*) and checks one track right away; there's no audio check of the whole library. Sending fingerprints is off by default and is enabled in «Настройки → Сервисы и ключи» (*Settings → Services and keys*).

The deep MusicBrainz audit doesn't search for tracks by Navidrome placeholders (`[Unknown Artist]`, `[Unknown Album]`): otherwise it would find MusicBrainz's special `[unknown]` artist and propose "fixing" one placeholder into another. Such tracks get an `unidentified` mark in «Исправления» («Трек не распознан», *Track not recognized*) without the «Применить» (*Apply*) and «Отклонить» (*Reject*) buttons: instead there are «Распознать по звуку» (*Recognize by audio*) and «Ввести теги» (*Enter tags*). A batch «Применить» skips these marks; after recognition the mark is removed and replaced by an `acoustid_match` proposal.

## File layout (`library_layout.go`, `file_mover.go`)

Files that don't live in `Artist/Album/` get a `file_move` proposal (the «Расположение» (*Layout*) section of «Исправления»). Nothing is moved without confirmation, and "Apply all" for tags skips such proposals.

- **The library root** is taken from Navidrome's `library` table. Within it, the search descends through wrappers: a single subfolder without audio, or a subfolder holding at least two thirds of the tracks with at least two subfolders. Copies (`… — копия`) are neither counted nor touched. The root can be set manually in «Настройки → Корень медиатеки» (*Settings → Library root*).
- **Names**: folders by the album artist and album tags (a new album folder gets the year in parentheses: `Album (1988)`, using the earliest year among the album's tracks), file `01 - Title.ext`, and for multi-disc albums `1-01 - Title.ext`. Unsafe characters are replaced and length is limited to 255 bytes. An existing folder fits if it matches ignoring case and punctuation (`2003 - Album`, `Album (2003)`, `CD1`), so there are no needless renames. A file in the right folder with an "ugly" name (`17.mp3`) gets a «Переименовать файлы» (*Rename files*) proposal.
- **What isn't proposed**: tracks with placeholders, tracks and folders with pending tag edits (those are resolved first), copies, and files whose destination is already taken by another file.
- **Unit of moving**: the whole folder (covers, scans, NFO) when all its tracks go to one album; otherwise individual tracks with same-named files (`.lrc`, `.txt`).
- **Moving**: the plan is written to the `file_moves` log, files are copied to temporary `.poisq_move_*` files, verified by SHA-256 and published via `link` without overwriting. Database paths are updated in one transaction, sources are deleted only after the copies are verified, and empty folders (or ones with only `.DS_Store` and similar) are removed. After a crash, at startup a move in the copy stage is rolled back and one in the delete stage is completed. «Отменить» (*Undo*) moves the files back the same way.
- **Owner and permissions**: the service in the container usually runs as root. New folders get the permissions and owner of the parent folder; files get the owner of the source (or of the folder, for a new file). The same applies to writing tags, `cover.jpg` and `.lrc` (`security.AdoptOwnership`). If the folder's permissions are set by ACLs (default POSIX ACLs or NFSv4 ACLs on TrueNAS), temporary files are created with `0666` minus umask and `chmod` isn't called: the file system inherits permissions, as for files created over SMB. Previously a file was created with `0600` and then got `chmod 0644`, which cut down the ACL mask and left the user with read-only access. Folders and files from earlier moves are fixed once at startup.
- **New Navidrome ID**: if Navidrome assigns a new ID to a file at a known path, the track row and all related Studio data move to the new ID instead of being deleted.

## Finding, extracting and filtering covers

### Finding a local cover (`cover_locator.go`, `embedded_cover.go`, `image_reader.go`)
1. `FindCoverAnywhere` looks for files with priority names (`cover`, `folder`, `front`, `album`, `art`, `artist`, `default`, `thumb`) and `.jpg`/`.jpeg`/`.png`/`.webp` extensions in the track's folder, its subfolders (`artwork`, `scans`, `covers`, `images`), child folders and up to 3 parent folders (without leaving `MUSIC_PATH`), with fuzzy path resolution (`ResolveFuzzyDirectory`).
2. If there's no file, `ExtractCoverFromAudioFile` reads the embedded cover: with a native ID3v2 parser (`PIC`/`APIC`, up to 30 MB) for MP3, a native `PICTURE` block parser for FLAC, and `ffmpeg` (`10s` timeout) for other formats.
3. Dimensions are determined via `image.DecodeConfig` with a manual header parser for WebP (`VP8`/`VP8L`/`VP8X`), PNG and JPEG (`SOF`).

### Finding high-res covers (`cover_fetcher.go`, `cover_filter.go`, `scanner_arbiter.go`)
If there's no local cover or its resolution is below `1200×1200`, the audit looks for candidates:
1. **Cover Art Archive** (`HEAD https://coverartarchive.org/release/<mbid>/front-1200`, score `95`). The release MBID is taken first from the folder's tracks (file tags, audio recognition, an applied MusicBrainz fix), then from a search by title. If the edition has no cover, the release group is checked (`/release-group/<mbid>/front-1200`). Only a valid MBID goes into the URL.
2. **Apple Music / iTunes Search API** (`limit=15`, up to 3 requests), replacing the `100x100bb` preview with `3000x3000bb`.
3. **Deezer** (`api.deezer.com/search/album`, then `/search/track` for singles; no key). The 1000×1000 `cover_xl` is requested as 1200×1200. Deezer has noticeably more Russian music than iTunes.
4. **Filtering (`cover_filter.go`)**: 35+ stop words (`karaoke`, `караоке`, `tribute`, `instrumental`, `минусовка`, `soundalike`, `sing2piano`, `karafun` and others) weed out junk compilations; for non-compilations an artist match is required, with a scoring threshold of `≥ 40`.
5. **AI arbitration of ambiguous folders (`scanner_arbiter.go`, `ai.MetadataArbiter`)**: for folders with `1–2` tracks, folders with a ` - ` separator in the name, or singles (`Title == Album`), an LLM determines the canonical album and an exact `CoverSearchTerm` query for iTunes.
6. A Staging proposal is created only if the found cover is strictly larger than the current one.

After an audio recognition is applied, a cover is searched for immediately in the background: for the track's folder or, if the track is waiting to be moved into an album folder, for the new folder after the move. If no cover is found, a `[COVER] … не найдена` (*not found*) entry stays in the log.

When saving a cover (`DownloadAndSaveAtomically`), the URL is checked for SSRF (local/private IPs are forbidden, including on redirects of up to 5 hops), downloaded up to `15 MB`, validated as an image and atomically written to `cover.jpg`.

## Atomic tagger and rollback (`internal/tagger`)

Tags are written with the **`ffmpeg`** CLI, copying the audio stream without re-encoding (`-map 0 -c copy -map_metadata 0`, `30s` timeout).

- **Writable formats**: **FLAC, MP3, M4A, OGG, OPUS** (the intersection of `allowedWriteExts` and `allowedAudioExts`).
- **Format specifics**:
  - **MP3**: forced ID3v2.4 without ID3v1 (`-id3v2_version 4 -write_id3v1 0`).
  - **FLAC / OGG / OPUS**: `ORIGINALDATE` is also written when `Year > 1900`.
- **Picard mapping (`picard_mapper.go`)**: besides the basic `artist`, `album`, `album_artist`, `title`, `date`, `track`, paired MusicBrainz tags are written (`MUSICBRAINZ_ALBUMID` + `MusicBrainz Album Id`, `MUSICBRAINZ_ARTISTID` + `MusicBrainz Artist Id`, `MUSICBRAINZ_TRACKID` + `MusicBrainz Release Track Id`).

### Double integrity check (`atomic_tag_writer.go`, `tag_reader.go`)
1. A temporary `.poisq_tmp_*<ext>` file is created in the same folder; its size must be `> 0` and `≥ 95%` of the original.
2. **FLAC bit-perfect**: before and after `ffmpeg` runs, the 16-byte MD5 of the uncompressed PCM audio stream is extracted from the `STREAMINFO` header (bytes `26..42`). On the slightest mismatch, the temporary file is deleted and the original stays untouched.
3. Only after these checks pass are the file's permissions restored and an atomic `os.Rename` performed.

### History and rollback (`rollback.go`)
Before writing tags, a temporary copy `.poisq_backup_<transaction>.<ext>` is created next to the file: if writing or verification fails (or the service crashes midway), the file is restored from it. After a successful write the copy is deleted, so the library doesn't grow. Changed fields are saved in `metadata_field_history`, and **Undo** (`UndoProposal`) writes the previous values back: fields that haven't changed since get their old values, added tags (MusicBrainz IDs, ReplayGain) are removed, and the record moves to the `reverted` status. If a later Studio fix changed the same field, undo refuses until that fix is undone. Cover and NFO copies are small and are kept for an exact restore. At startup, Studio deletes audio file copies left over from earlier versions and copies the database doesn't know about (for example, after «Удалить данные Studio» (*Delete Studio data*)); copies of unfinished writes, covers and NFO remain.
