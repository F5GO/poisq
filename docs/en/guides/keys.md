# Which keys should I add, and why?

poisq works with no keys at all: smart search, lyrics from open databases and tag and cover checks need no sign-up. Keys unlock additional features. Add them in Studio under «Настройки → Сервисы и ключи» (*Settings → Services and keys*).

## What each key gives you

| Service | What it gives | Without it | Where to get it |
|---|---|---|---|
| **Groq** (main) | Timings from audio, biographies, picking disputed covers, lyrics checks | Timings can't be created; other AI work is taken over by Gemini, if connected | [console.groq.com/keys](https://console.groq.com/keys) |
| **Google Gemini** | Backup AI when the Groq quota is used up | When the Groq quota runs out, jobs wait | [aistudio.google.com/apikey](https://aistudio.google.com/apikey) |
| **Yandex Music** | More time-synced lyrics and Russian biographies. Requires an OAuth token of an account with a Plus subscription | Lyrics are looked up in LRCLIB, NetEase and Genius | See below |
| **Tavily** | Web search for biography sources | Biographies are assembled from music catalogs only | [app.tavily.com](https://app.tavily.com) |
| **Last.fm** | One more biography source | Other catalogs will do | [last.fm/api/account/create](https://www.last.fm/api/account/create) |
| **Discogs** | One more biography source | Other catalogs will do | [discogs.com/settings/developers](https://www.discogs.com/settings/developers) |
| **AcoustID: application key** | Identifying untagged tracks by their sound | Untagged tracks stay unknown | [acoustid.org/new-application](https://acoustid.org/new-application) |
| **AcoustID: user key** | Your personal AcoustID key. From January 1, 2027, audio lookup doesn't work without it | Until 2027 the application key is enough | [acoustid.org/api-key](https://acoustid.org/api-key) |

**Where to start:** Groq. If you listen to a lot of Russian music, add a Yandex Music token. If your library has untagged files, add both AcoustID keys.

## How to add a key

1. «Настройки → Сервисы и ключи → Добавить ключ» (*Settings → Services and keys → Add key*) next to the service.
2. Paste the key. A name for your own reference is optional.
3. «Сохранить ключ» (*Save key*).

Groq and Gemini keys are checked before saving by requesting the list of models; this doesn't spend any quota. If the service is unreachable, the key is saved unchecked and verified on first use.

## Several keys for one service

You can add several keys for the same service: poisq uses them in turn. If the service replies "too many requests", the key is set aside for as long as the service says (65 seconds if it gives no time), and work continues on the next key. If a Gemini daily quota is used up, the key waits until midnight Pacific Time (around 11:00 Moscow time). Studio shows when each key's limit expires. If a key is rejected, Studio marks it as not working.

When all keys are paused, the job queue waits and loses nothing.

## Yandex Music token

You need an OAuth token of an account with a Plus subscription: a string Yandex issues to an app after you sign in to your account. Once you have the token, paste it into Studio as a key for the «Яндекс Музыка» (*Yandex Music*) service.

Instead of adding a key in Studio, you can pass the token in the `YANDEX_MUSIC_TOKEN` (or `LYRICS_YANDEX_TOKEN`) environment variable. It is used only if no Yandex Music key has been added in Studio.

::: warning The token is access to your account
Don't publish the token or share it with anyone. If it leaks, sign out of all devices in your Yandex ID settings.
:::

## Key security

Keys are stored in the database encrypted (AES-256-GCM); Studio shows only a mask. The encryption key is the `poisq-data/.poisq_master_key` file or the `POISQ_SECRET_KEY` variable. Keep it with your backup; see [Backups](/en/operate/backup).
