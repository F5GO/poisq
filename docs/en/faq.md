# FAQ

## Can I add poisq to a Navidrome that's already running?

Yes. Add the `poisq` service to the same `docker-compose.yml` and mount Navidrome's data folder and music folder at the same paths: [How do I add poisq](/en/start/poisq). Navidrome needs no reconfiguration.

## Navidrome doesn't run in Docker. Will it work?

Yes, as long as poisq can see the `navidrome.db` file and the music. Set `NAVIDROME_URL` (a Navidrome address reachable from the poisq container), `NAVIDROME_DB_PATH` and `MUSIC_PATH`. The music paths in poisq must match how Navidrome sees them, otherwise Studio won't find the files.

## Will poisq damage my library?

Without your decision, poisq writes only two things to the library: `.lrc` lyrics files and MusicBrainz IDs it is at least 90% sure of (they are shown under «Применённые» (*Applied*) and can be undone). Other tags, covers and folder moves change only after you click «Применить» (*Apply*), and every such change can be undone. Audio is never re-encoded; FLAC files are verified by checksum before and after writing.

## Why does poisq need write access to the music?

To put `.lrc` and `cover.jpg` files and write corrected tags next to the tracks. That way Navidrome and every player see them. Navidrome itself still only needs read access.

## Do I need a paid AI?

No. Groq and Gemini offer free keys with daily limits. When a limit runs out, tasks wait for it to reset. You can add several keys, and poisq will rotate them.

## What data leaves my server?

- Track and album titles and artist names: to lyrics databases, MusicBrainz, cover catalogs and biography sources.
- The track's audio, compressed into a small file: to Groq when you create timings (or to the alignment service on your server, and from there to Groq).
- Song lyrics: to Groq or Gemini when the AI compares variants.
- The album folder's name and path: to Groq or Gemini when the AI analyzes an ambiguous folder to find a cover (folders with 1–2 tracks, singles, names like `Artist - Album`).
- The audio fingerprint and duration: to AcoustID during recognition.
- Navidrome usernames and passwords, and service keys (except to the service that issued the key), are never sent anywhere.

## Does smart search work in my player?

Yes, in any Subsonic player connected through poisq (port 4534 or 4536). The query is corrected on the server.

## Can I open the Navidrome web UI from the internet?

You can, with the «Открыть и веб-интерфейс Navidrome» (*Also open the Navidrome web UI*) mode in «Настройки → Приложение и доступ» (*Settings → App and access*), but it isn't recommended. At home, the Navidrome UI opens on home port 4536.

## Is there an Android app?

There's no separate poisq app for Android. Any Subsonic player will do, for example Symfonium: smart search, lyrics and biographies work in it too. The secure connection and speaker playback through poisq are available only in the poisq app.

## How do I remove poisq?

```bash
docker compose rm -sf poisq
```

Remove the service from `docker-compose.yml` and give port `4533` back to Navidrome if you connected to it directly. The `.lrc` files and covers poisq wrote stay in the library. The `poisq.db` and `.poisq_master_key` files and the `secure-transport` folder in `data` can be deleted.
