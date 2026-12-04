# How do I fill my library with song lyrics?

Lyrics that poisq finds and creates are saved as an `.lrc` file next to the track (`07 - Отпускаю.flac` → `07 - Отпускаю.lrc`). Navidrome picks up such files on its own and serves them to players, so lyrics appear in every client, not just in Studio.

## Where lyrics come from

poisq queries four databases at once and compares the answers:

1. **LRCLIB**, an open database of time-synced lyrics.
2. **Yandex Music**, the main source for Russian music (requires a [token](/en/guides/keys#yandex-music-token)).
3. **NetEase Cloud Music**: rare releases, soundtracks, electronic music.
4. **Genius**, the reference text for rap and rock, usually without timings.

If the databases disagree, the version most of them agree with wins. If no ready-made lyrics are found, poisq repeats the search with other spellings: transliterations and aliases of the artist from MusicBrainz, the title without edition notes, and, if an AI key is available, variants suggested by the AI.

Markers like `[Припев x2]` (*[Chorus x2]*) are always removed. If an AI key is connected, the time-synced lyrics found are also checked against the other versions: the AI removes embedded translations and transliterations. All versions found are kept, and you can switch between them without searching again.

## Find lyrics for the whole library

On the «Медиатека» (*Library*) page, the issue summary shows how many tracks are «Без текста» (*No lyrics*) and a «Найти тексты» (*Find lyrics*) button for all of them at once. To process only some, select the tracks in the list and click «Найти тексты» (*Find lyrics*) above it.

The search runs in the background. Progress is shown by the «Задачи» (*Jobs*) button in the header; you can close the page.

## The «Тексты» (*Lyrics*) section

«Тексты» (*Lyrics*) groups tracks by state: «Без текста» (*No lyrics*), «Без таймингов» (*No timings*), «Проверить» (*Review*), «Готовые» (*Ready*). The buttons on a track depend on its state:

| State | Buttons |
|---|---|
| No lyrics | «Найти текст» (*Find lyrics*), «Вставить текст» (*Paste lyrics*) |
| No timings | «Создать тайминги» (*Create timings*), «Расставить вручную» (*Set manually*, opens the timing editor) |
| Timed, not reviewed | «Проверить тайминги» (*Review timings*), or «Проверить отмеченные строки» (*Review flagged lines*) if some lines are doubtful; «Всё верно» (*All correct*) |
| Reviewed | «Редактировать тайминги» (*Edit timings*), «Следующий трек» (*Next track*) |

Under «Ещё» (*More*): «Найти текст заново» (*Find lyrics again*), «Создать тайминги заново» (*Create timings again*), «Править текстом» (*Edit as text*; the time goes before the line: `[00:12.00]`), «Варианты из источников» (*Versions from sources*), «Удалить текст» (*Delete lyrics*).

## If timings exist nowhere

«Создать тайминги» (*Create timings*) builds line timings from the audio. This requires a [Groq](/en/guides/keys) key: the track is compressed on the fly into a small file, Whisper recognizes what is sung and when, and poisq matches that against the reference lyrics.

For maximum accuracy there is a separate alignment service: it isolates the vocals and aligns every line, with a median error of about 0.1 seconds. When it is connected, the same «Создать тайминги» (*Create timings*) button works through it. It is installed separately: [Precise timings](/en/guides/aligner).

## Fix timings by hand

The timing editor button opens the track's waveform with the list of lines:

- drag a line's marker with the mouse;
- the `←` `→` arrows move it by 0.1 s, with `Shift` by 0.01 s (inside a line's text field, use `Alt` + arrows);
- the mouse wheel scrolls the waveform, `Ctrl`/`⌘` + wheel zooms;
- «▶ с метки» (*▶ from marker*) plays from the selected line;
- «Отменить» (*Undo*) and «Повторить» (*Redo*): `Ctrl`/`⌘`+`Z`, `Ctrl`/`⌘`+`Shift`+`Z`;
- if timings were built by the alignment service, doubtful lines are highlighted, and «Следующая неуверенная» (*Next uncertain*) jumps to the next such line.

«Сохранить» (*Save*) overwrites the `.lrc` next to the track. Your corrections are remembered and help evaluate the quality of the algorithm.

## Your own `.lrc` files

If your own `.lrc` was already next to the track, poisq leaves it alone. Files written by Studio are marked with the line `[re:poisq Studio]`. Remove that line, and Studio will treat the file as yours: clearing lyrics won't delete it.

«Очистить все тексты песен» (*Clear all song lyrics*) under «Настройки → Система → Очистка» (*Settings → System → Cleanup*) deletes only lyrics found and saved by Studio, their `.lrc` files and the search queue. Your own `.lrc` files remain.

## Jobs

«Задачи» (*Jobs*) in the header shows everything running in the background. The lyrics jobs page splits them into «В работе» (*In progress*), «Не получилось» (*Failed*) and «Готово» (*Done*): you can pause the queue, cancel jobs and retry failed ones. The pause survives a restart.
