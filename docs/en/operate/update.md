# How do I update poisq?

## Update

In the folder with `docker-compose.yml`:

```bash
docker compose pull
docker compose up -d
```

This downloads fresh poisq and Navidrome images and recreates only the containers that changed. The data in `./data` and your music are not touched. To update poisq alone:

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

Make a [backup](./backup) of the `data` folder. It takes a couple of seconds and guarantees a full rollback.

## Rollback

If the new version misbehaves, go back to the previous image by its digest from the `docker compose pull` output or from the package history on GitHub, and restore `data` from the backup:

```yaml
    image: ghcr.io/f5go/poisq@sha256:<digest>
```

## Automatic updates

Watchtower and similar tools treat poisq like any other container. For a service that writes to your library, it's safer to update by hand after backing up `data`.
