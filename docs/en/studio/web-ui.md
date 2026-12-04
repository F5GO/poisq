# poisq Studio (:4535)

**poisq Studio** (`internal/admin`) is a single-page web panel for managing your music library, embedded in the Go binary (`//go:embed ui/*`). The interface is built without external frameworks on the **«Мастеринг»** (*Mastering*) design system (a flat monochrome palette, light and dark themes, `IBM Plex Sans` / `IBM Plex Mono` typography).

::: info Interface language
Studio's interface is in Russian only. Section and button names are given in Russian, with an English translation in parentheses.
:::

## Navigation and SPA routes

Routing happens on the client via `history.pushState`; the server returns `index.html` for every path without an extension (except `/api/*`) and disables caching of dynamic resources.

| Section | URL | Capabilities |
|---|---|---|
| **«Медиатека»** (*Library*) | `/library?view=&filter=&sort=&dir=&q=&artist=&album=&albumArtist=` | A summary of problems with an action for all affected tracks, smart search (`internal/search/library_match.go`: homoglyphs, transliteration, typos), tracks / artists / albums, sorting by column headers, selection and bulk actions, all of a track's problems with a button for each. The whole list state is kept in the URL. Albums are grouped by album artist, so compilations don't fall apart. |
| **Track** | `/library/track/<id>/<section>` | «Обзор» (*Overview*: lyrics, tags and cover, loudness, file properties), «Теги» (*Tags*: 8 main fields, the rest under «Ещё поля» (*More fields*), the source and protection of each field; only changed fields are sent), «Текст» (*Lyrics*), «История» (*History*) with restoring previous values. |
| **Bulk tag editing** | `/library/edit` | Up to 500 selected tracks: only the selected fields change; contributor roles and external IDs are replaced individually. |
| **Album** | `/library?album=&albumArtist=` (`&section=tools`) | Tracks; tools: loudness, ReplayGain, NFO, images. |
| **Artist** | `/library?artist=` (`&section=bio`, `&section=tools`) | Tracks; biography (automatic and manual); similar artists and photos. The artist list can be filtered to those without a biography (`&bio=none`). |
| **«Тексты»** (*Lyrics*) | `/lyrics`, `/lyrics/<trackId>?filter=&q=` | A list by state (no lyrics, no timings, needs checking, done), search across the whole library. Each track has one main action for its state, the rest is under «Ещё» (*More*): find or create again, edit as text, **variants from sources**, delete. A player with `Range`, synced lyrics; lyrics without timings are shown static. **Visual timing editor**; «Всё верно» (*All correct*) marks the lyrics as verified. On a phone, the list and the track are two screens. |
| **«Задачи»** (*Tasks*) | header button, `/lyrics/queue?view=` *(redirect from `/jobs`)* | The panel shows everything running in the background: lyrics, fixes, checks, loudness, biographies, with progress and stop. The page holds lyrics jobs: «В работе» (*In progress*), «Не получилось» (*Failed*), «Готово» (*Done*), log, pause and cancel (a running job is interrupted immediately), retry, cancel pending, clear history. |
| **«Исправления»** (*Fixes*) | `/fixes?view=&type=&sure=&track=` | Proposals grouped by album: the same change to many tracks takes one row. Sections «Ждут решения» (*Awaiting decision*), «Применённые» (*Applied*, in batches, with undo of a whole batch), «Отклонённые» (*Rejected*); filters by kind and confidence (90% and up), selection and actions on everything matching a filter. The server runs actions in the background: you can close the page or stop the work. Several fixes to the same track complement each other. A fix that only adds MusicBrainz IDs doesn't become a card: at 90% confidence or more it's applied automatically after the check and at startup (visible in «Применённые», can be undone); below that it's dropped. |
| **«Настройки»** (*Settings*) | `/settings/access`, `/library`, `/speakers`, `/keys`, `/system` *(old URLs redirect)* | «Приложение и доступ» (*App and access*), «Медиатека» (*Library*), «Колонки» (*Speakers*), «Сервисы и ключи» (*Services and keys*), «Система» (*System*). |

## Track card (drawer)

Clicking a track row in `/library` opens a slide-out details panel:
- metadata, file path, cover resolution, lyrics preview;
- quick start of lyrics search, AI karaoke, an audit of that track and deleting the `.lrc`;
- a built-in manual tag editing form (`POST /api/v1/metadata/tags/apply`): the edit goes to «Исправления» (*Fixes*), and the file changes after confirmation. A later edit of the same track complements the pending one.

## Visual timing editor (`timeline-editor.js`)

Opened with the **«Редактор таймингов»** (*Timing editor*) button in `/lyrics/<trackId>`:

- **Loudness waveform**: the server decodes the audio with `ffmpeg` to 8 kHz mono (`GET /api/v1/tracks/waveform`) and returns 100 `min/max` pairs per second, cached on disk in `<TempDir>/poisq-waveforms/`. Rendering uses an HTML5 `<canvas>` with DPR awareness and `requestAnimationFrame`.
- **Confidence indication**: lines rated `low` (red) or `medium` (amber) by `poisq-aligner` are highlighted in the list and on the waveform; there's a counter of problem lines and a **«Следующая неуверенная»** (*Next uncertain*) button.
- **Precise editing and hotkeys**:
  - drag markers with the mouse (order and a minimum `0.01s` gap are preserved);
  - nudge with the `←`/`→` arrows by `±0.1s` (`±0.01s` with `Shift`; `Alt + ←/→` inside a line's text field);
  - horizontal scrolling with the mouse wheel, zoom with `Ctrl/Cmd + wheel` or a logarithmic slider (up to `800 px/s`);
  - the **«▶ с метки»** (*▶ from marker*) button starts playback `2s` before the selected line;
  - an **Undo / Redo** stack of up to 200 steps (`Ctrl/Cmd+Z`, `Ctrl/Cmd+Shift+Z`) and a warning about unsaved edits.
- On save (`POST /api/v1/lyrics/save`), the `.lrc` file next to the audio is rewritten atomically, uncertainty flags are cleared from edited lines, and "before → after" pairs are stored in the `lrc_corrections` table.

## Settings sections (`/settings/*`)

1. **`/settings/access`, «Приложение и доступ» (*App and access*)**: the pairing QR code, the internet sign-in mode, devices, server key reset (`POST /api/v1/secure-transport/reset`: new root, working and ticket keys; all devices are revoked).
2. **`/settings/library`, «Медиатека» (*Library*)**: catalog state, a Navidrome account without admin rights (a fallback path to files and covers), the priority and mode of metadata sources.
3. **`/settings/speakers`, «Колонки» (*Speakers*)**: Music Assistant: address, long-lived token, file source, speakers.
4. **`/settings/keys`, «Сервисы и ключи» (*Services and keys*)**: what each key unlocks and what you lose without it, the state and the limit reset time. A new Groq or Gemini key is verified before saving by requesting the model list (no quota is spent); without a connection the key is saved unverified.
5. **`/settings/system`, «Система» (*System*)**: tasks, file writing, aligner, «Начало работы» (*Getting started*), clearing lyrics (only those found by Studio; your own `.lrc` files remain; Studio marks its own `.lrc` files with a `[re:poisq Studio]` line, so remove it to make a file count as yours), biographies and Studio data (`POST /api/v1/db/reset`, keeps keys, devices and settings).

## Getting started

On a new installation, «Медиатека» (*Library*) shows four steps: music found, an AI key, app pairing, library check. The state comes from `GET /api/v1/setup`; `POST {"show":false}` hides it. An installation that already has keys, jobs or decisions on fixes counts as set up.

The queue pause (`POST /api/v1/jobs`) is stored in settings and survives a restart.
