# How do I update poisq?

## Update

In the folder with `docker-compose.yml`:

```bash
docker compose pull
docker compose up -d
```

This downloads fresh poisq and Navidrome images and recreates only the containers that changed. The data in `./data`, `./poisq-data` and your music are not touched. To update poisq alone:

```bash
docker compose pull poisq && docker compose up -d poisq
```

If the alignment service is enabled, add its profile: `docker compose --profile aligner pull`.

## How often images are released

- `ghcr.io/f5go/poisq:latest` is built on every change to the `main` branch and additionally once a week. The weekly build brings security fixes for `ffmpeg` and `chromaprint` from Alpine even when the code hasn't changed.
- Before publishing, CI runs the tests and checks that audio recognition works in the built image.

## Migrations

poisq upgrades its database schema by itself at startup. Stored audio fingerprints are not recomputed on update; if their format changes, poisq queues the tracks again by itself.

## Before a major update

Make a [backup](./backup) of the `data` and `poisq-data` folders. It takes a couple of seconds and guarantees a full rollback.

## If a service doesn't start after an update

This happens when the new `docker-compose.yml` is used with old data: the services now run as a regular user, and the poisq database and keys live in a separate `poisq-data` folder. In all commands `1000:1000` is your UID:GID from the `user:` line.

**poisq logs `[FATAL] Хранилище poisq`, and Navidrome logs `unable to open database file` or starts empty.** Restore the previous `/data` mount of both services in `docker-compose.yml` (for a volume, also its name in the `volumes:` section at the end), make a [backup](./backup) and move the poisq files. Replace `$PWD/data` with whatever stands before `:/data`: a folder or the full volume name from `docker volume ls`.

```bash
docker compose down
docker run --rm -v "$PWD/data:/old" -v "$PWD/poisq-data:/new" alpine:3.24 sh -c 'set -e
  [ ! -e /new/poisq.db ] || { echo "poisq-data: poisq.db already exists"; exit 1; }
  for f in poisq.db poisq.db-wal poisq.db-shm .poisq_master_key secure-transport aliases.json; do
    if [ -e "/old/$f" ]; then mv "/old/$f" /new/; fi
  done
  chown -R 1000:1000 /old /new; chmod 700 /new'
docker compose up -d
```

If the command says `already exists` because poisq has already created an empty database, move it aside (`mv poisq-data poisq-data.old`) and repeat.

**`aligner` logs `[FATAL] нет прав на запись`.** Give it the cache left by earlier runs:

```bash
docker compose --profile aligner stop aligner
docker compose --profile aligner run --rm --cap-add CHOWN --user 0:0 aligner chown -R 1000:1000 /cache
docker compose --profile aligner up -d aligner
```

## Rollback

If the new version misbehaves, go back to the previous image by its digest from the `docker compose pull` output or from the package history on GitHub, and restore `data` and `poisq-data` from the backup:

```yaml
    image: ghcr.io/f5go/poisq@sha256:<digest>
```

## Automatic updates

Watchtower and similar tools treat poisq like any other container. For a service that writes to your library, it's safer to update by hand after backing up `data` and `poisq-data`.
