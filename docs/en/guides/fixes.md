# How do I tidy up tags, covers and folders?

poisq's main rule: **files don't change until you apply a fix**, and any applied fix can be undone. Everything poisq finds goes to the «Исправления» (*Fixes*) section, and you make the decision.

## What poisq finds

| Problem | What it suggests |
|---|---|
| Garbled Cyrillic (`Ìóìèé Òðîëëü` instead of «Мумий Тролль») | Re-encoding CP1251 → UTF-8. Names with umlauts (*Björk*, *Motörhead*) are left alone |
| No cover, or one smaller than 1200×1200 | A `cover.jpg` from Cover Art Archive, Apple Music or Deezer, only if the one found is strictly larger than the current one |
| Tags disagree with MusicBrainz | Corrected titles, artists, albums, dates and MusicBrainz IDs |
| Untagged track | Identification by sound through AcoustID (requires [AcoustID keys](/en/guides/keys)) |
| File sits in the wrong folder | A move to `Artist/Album (year)/NN - Title.ext` |

An album is checked as a whole: poisq won't split a regular album into random compilations.

## Run a check

- **The whole library:** «Медиатека → Проверить медиатеку» (*Library → Check library*), or the button in «Исправления» (*Fixes*).
- **Selected tracks:** select them in «Медиатека» (*Library*) and click «Проверить теги и обложки» (*Check tags and covers*).
- **One track:** open the track and start the check from its card.

## Review fixes

«Исправления» (*Fixes*) is split into «Ждут решения» (*Pending*), «Применённые» (*Applied*) and «Отклонённые» (*Rejected*). The same change to many tracks of an album takes one row.

- «Применить» (*Apply*) or «Отклонить» (*Reject*) one at a time, or «Применить все» (*Apply all*) / «Отклонить все» (*Reject all*) under the current filter.
- The confidence filter shows only confident suggestions (90% and up), a good place to start.
- Applying runs on the server in the background: you can close the page, and you can stop the work.
- In «Применённые» (*Applied*) you can «Отменить» (*Undo*) a single fix or a whole batch.

A fix that only adds MusicBrainz IDs doesn't become a separate card: at 90% confidence or higher it is applied automatically and shows up in «Применённые» (*Applied*), where it can be undone.

## How poisq writes files

- **Audio is never re-encoded.** Only tags change; the audio stream is copied as is.
- **FLAC is verified.** The checksum of the uncompressed audio is compared before and after writing. If it doesn't match, the file is not changed.
- **Technical tags are preserved:** `REPLAYGAIN_*`, `ISRC`, `BARCODE` and custom fields.
- **Writes are atomic:** first a temporary copy, then a replacement. A failure halfway won't leave a damaged file.
- **A snapshot of the tags is saved before the change**; undo works from it.

## Edit tags by hand

- **One track:** «Медиатека» (*Library*) → track → the «Теги» (*Tags*) tab. Main fields are shown right away, the rest under «Ещё поля» (*More fields*). Each field shows where it came from, and you can protect it from automatic fixes.
- **Many tracks:** select up to 500 tracks → «Изменить теги» (*Edit tags*). Only the fields you tick are changed.

A manual edit also goes to «Исправления» (*Fixes*) and changes the file after you confirm it. A track's «История» (*History*) tab shows all changes and restores earlier values.

## Identify a track by its sound

For tracks without a title or artist:

1. Add the [AcoustID keys](/en/guides/keys).
2. Open the track and click «Распознать по звуку» (*Identify by sound*).
3. Accept the suggested tags in «Исправления» (*Fixes*).
4. If the track sits in the wrong folder, a «Переместить в папку альбома» (*Move to album folder*) suggestion appears, and a cover for the album is looked up right away.

Only the audio fingerprint and duration are sent to AcoustID: no file names, paths or tags.

## Sort files into folders

poisq suggests a move when a file isn't where its tags say it belongs: in an "Inbox" folder, directly in the artist's folder, in an `Artist – Album` folder.

- New folders are named `Album (year)`, files `01 - Title.flac`, and on multi-disc albums `1-01 - Title.flac`.
- Existing folders with a similar name are reused as is: `Король и Шут` won't become `КОРОЛЬ И ШУТ`.
- A track's `.lrc`, covers and NFO move with it. Folders left empty after the move are deleted.
- Files are copied, verified by checksum and only then removed from the old location. «Отменить» (*Undo*) moves everything back.

Studio finds the library root, where the artist folders live, on its own. If it got it wrong, set it in «Настройки → Медиатека → Корень медиатеки» (*Settings → Library → Library root*).

## Loudness and ReplayGain

An album's tools section has «Громкость и ReplayGain» (*Loudness and ReplayGain*): poisq measures loudness and offers to write ReplayGain tags so tracks play at the same volume. This also goes through «Исправления» (*Fixes*).
