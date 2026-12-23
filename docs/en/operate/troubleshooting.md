# Something isn't working

Start with the logs:

```bash
docker compose logs --tail=200 poisq
docker compose logs --tail=200 navidrome
```

For more detail, set `LOG_LEVEL: "debug"` for poisq and restart it. Remember to switch back to `info`: the log grows fast in debug mode.

## Installation

| Symptom | Cause | Fix |
|---|---|---|
| Navidrome crashes with `unable to open database file` | The user from `user:` can't write to `data` | `sudo chown -R <UID>:<GID> data` |
| Navidrome is empty, the log says `open /music: permission denied` | No permission to read the music | Grant access to the user from `user:` or run `chmod -R a+rX` |
| poisq doesn't start, error about `NAVIDROME_URL` | The address lacks `http://` or `https://` | `NAVIDROME_URL: "http://navidrome:4533"` |
| After an update: `[FATAL] Хранилище poisq`, `[FATAL] нет прав на запись` or an empty Navidrome | The new `docker-compose.yml` with old data | [Move the data](./update#if-a-service-doesn-t-start-after-an-update) |
| poisq can't see `navidrome.db` | The services use different data folders | Both need `./data:/data` |

## Studio

| Symptom | Cause | Fix |
|---|---|---|
| The page doesn't open | The port is published only on `127.0.0.1` | An SSH tunnel or publishing on the server's address, see [First run](/en/start/first-run#open-studio) |
| `host not allowed: add it to ADMIN_HOSTS` | Studio is opened by a domain name | Add the name to `ADMIN_HOSTS` |
| 403 when opening through a proxy or VPN | The client address isn't private | Add the network to `LOCAL_NETWORKS` or check that the proxy is in `TRUSTED_PROXIES` |
| «Музыка пока не найдена» (*No music found yet*) | Navidrome is still scanning, or the `/music` paths differ | «Настройки → Медиатека → Обновить сейчас» (*Settings → Library → Refresh now*), check the mounts |

## Fixes and writing files

| Symptom | Cause | Fix |
|---|---|---|
| Applying ends with a write error | The music is mounted read-only for poisq | Remove `:ro` from the `poisq` service |
| Changes don't show up in the player | Navidrome hasn't rescanned the folder yet | Wait or start a scan in Navidrome |
| Files became inaccessible over SMB after writing | Older versions changed permissions in folders with ACLs | Update: the current version inherits permissions the way SMB does |

## Lyrics and AI

| Symptom | Cause | Fix |
|---|---|---|
| Timings aren't created | No Groq key, or the limit is used up | «Настройки → Сервисы и ключи» (*Settings → Services and keys*): the state and limit reset time of each key |
| Tasks are stuck | The queue is paused, or all keys are cooling down | «Задачи» (*Tasks*) → unpause; with exhausted limits, tasks resume by themselves |
| The player doesn't show lyrics | The client doesn't support OpenSubsonic lyrics, or Navidrome hasn't picked up the `.lrc` yet | Check in another client, wait for the scan |

## Access from the internet

| Symptom | Cause | Fix |
|---|---|---|
| The player gets error 50 | A "secure sign-in only" mode is on | Use the poisq app or the home port, or change the mode |
| The Navidrome web UI doesn't open from outside | By design | Open it at home on port 4536 |
| The app doesn't confirm the channel | The external address in Studio doesn't match the real one, or the proxy buffers responses | Check the address, turn off buffering (`proxy_buffering off`) |
| All users hit the sign-in attempt limit | The proxy doesn't pass the real client address | Pass `X-Real-IP`, see [Access from the internet](/en/guides/internet#real-client-address) |

## Start over

«Настройки → Система → Очистка → Удалить данные Studio» (*Settings → System → Cleanup → Delete Studio data*) deletes Studio's catalog, decisions and history. Music, `.lrc` files, keys, devices and settings remain, and the catalog is immediately reread from Navidrome. This can't be undone.

## Didn't find an answer

Open an issue in the [repository](https://github.com/F5GO/poisq/issues) and attach the image version and a piece of the log. Before posting, remove addresses, usernames and keys from the log.
