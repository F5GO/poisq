# How do I get artist biographies in Russian?

Players show a biography on the artist page. Navidrome takes it from external services, usually in English. poisq replaces it with a fact-checked description in Russian.

## How it works

1. You open an artist in your player.
2. If there's no biography yet, poisq starts assembling one and waits up to 25 seconds. If it doesn't finish in time, the player gets an empty field, and the finished biography appears the next time you open the artist.
3. poisq first makes sure it's the right artist and not a namesake: it matches the artist against your albums through MusicBrainz and Yandex Music.
4. It gathers facts from Wikipedia, Yandex Music, Deezer, Discogs, TheAudioDB, Last.fm and, with a Tavily key, from the web.
5. It writes the text in Russian and checks that every fact is backed by a source.

English or unverified text is never passed to the player: an empty field is better than a mistake.

## What you need

- A **Groq** (or Gemini) key is required.
- **Yandex Music**, **Tavily**, **Last.fm**, **Discogs** are optional; more sources give fuller texts. See [Service keys](/en/guides/keys).

## View and edit in Studio

«Медиатека → Исполнители →» artist «→ Биография» (*Library → Artists → artist → Biography*):

- «Автоматическое описание» (*Automatic description*): what poisq has assembled, and the assembly progress.
- «Пересобрать описание» (*Rebuild description*): assemble it again, for example after adding keys.
- «Ручное описание на русском» (*Manual description in Russian*): your own text with an optional source link. A manual description always takes precedence over the automatic one and survives rebuilds and cleanup.
- «Вернуться к автоматическому» (*Back to automatic*): remove the manual description.

The artist list can be filtered to those without a biography.

## Clear

«Настройки → Система → Очистка → Очистить автоматические биографии» (*Settings → System → Cleanup → Clear automatic biographies*). New ones are assembled when the artist is opened in a player. Manual descriptions are kept.
