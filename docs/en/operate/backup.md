# What should I back up?

All of the stack's state lives in the `data` (Navidrome) and `poisq-data` (poisq) folders next to `docker-compose.yml`. Back up your music the way you usually do.

## What's in them

| File or folder | Owner | Contents | If lost |
|---|---|---|---|
| `navidrome.db` | Navidrome | Users, playlists, favorites, listening statistics | Users have to be created again |
| `poisq.db` | poisq | Fix decisions and undo history, lyrics and their variants, biographies, service keys (encrypted), devices, settings | History, keys and connected devices are gone |
| `.poisq_master_key` | poisq | The key that encrypts service keys and passwords in `poisq.db` | Encrypted data can't be decrypted: keys must be entered again |
| `secure-transport/` | poisq | Server keys for the secure connection (appears once it's enabled) | Every phone has to be paired again with a new QR code |
| `aliases.json` | poisq | Your artist spellings for smart search, if you created it | Your spellings are lost, built-in ones remain |
| `cache/` | Navidrome | Cover and transcoding cache | Nothing, it will be rebuilt |

::: warning `.poisq_master_key` and `secure-transport/` are secrets
Store them where you keep passwords: not in a public repository and not in an unencrypted cloud. Instead of the master key file, you can set the key through the `POISQ_SECRET_KEY` variable and keep it in a password manager.
:::

::: info Old layout
If there is no `poisq-data` folder, the poisq files are in `data` together with the Navidrome database: drop `poisq-data` from the command below.
:::

## How to make a backup

The databases run in WAL mode, so the simplest and most reliable way is to stop the stack for a minute:

```bash
cd ~/poisq
docker compose stop
(umask 077 && sudo tar czf ~/poisq-backup-$(date +%F).tar.gz data poisq-data --exclude=data/cache)   # the archive holds keys: readable only by you
docker compose start
```

## How to restore

```bash
cd ~/poisq
docker compose down
sudo tar xzpf ~/poisq-backup-YYYY-MM-DD.tar.gz
docker compose up -d
```

On a new server, set up `docker-compose.yml` first, then unpack the backup and start the stack. The music paths inside the containers (`/music`) must stay the same.

## What else the library keeps

poisq writes `.lrc` lyrics, `cover.jpg` covers and corrected tags straight into the music folder, so they end up in your regular music backup.
