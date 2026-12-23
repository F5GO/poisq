# How do I get precise timings?

The regular «Создать тайминги» (*Create timings*) button builds line timings with cloud speech recognition (Groq Whisper). That's enough for most songs. If you need karaoke-level accuracy, connect the **poisq-aligner** alignment service.

## What it does

1. Demucs separates the vocals from the music.
2. Several Whisper (Groq) passes find what is sung and where.
3. Qwen3-ForcedAligner aligns each line together with its neighbors.
4. An independent MMS aligner resolves disputed spots.

On the test set, the median error is 0.08–0.11 s, and 80–88% of lines are within 0.3 s. The service flags doubtful lines, and the editor highlights them.

## Do you need it?

| | Without the service | With the service |
|---|---|---|
| Accuracy | Good enough for reading | Good enough for karaoke |
| Where it runs | In the Groq cloud | On your server; Groq only for recognition |
| Requirements | A Groq key | A Groq key, `amd64`, about 4 GB for models, several cores |
| Time per track | Seconds | Minutes |

If the service is off or unreachable, poisq falls back to cloud mode on its own.

## How to enable it

### 1. Add the service to `docker-compose.yml`

```yaml
  aligner:
    image: ghcr.io/f5go/poisq-aligner:latest
    container_name: poisq-aligner
    user: "1000:1000"           # the same user as poisq; must be able to read the music
    security_opt: ["no-new-privileges:true"]
    cap_drop: ["ALL"]
    read_only: true
    tmpfs: ["/tmp:size=256m,mode=1777"]
    profiles: ["aligner"]
    init: true
    restart: unless-stopped
    environment:
      MUSIC_ROOT: "/music"
      ALIGNER_THREADS: "6"        # leave a few cores for Navidrome and poisq
      # ALIGNER_TOKEN: "change-me"
    volumes:
      - /path/to/your/music:/music:ro   # the same music, read-only
      - ./aligner-cache:/cache          # models, vocal stems, results
```

### 2. Connect it to poisq

Add the variable to the `poisq` service:

```yaml
    environment:
      ALIGNER_URL: "http://aligner:4540"
      # ALIGNER_TOKEN: "change-me"   # if you set a token on the service
```

### 3. Start with the profile

First create the cache folder and give it to the user from the `user:` line:

```bash
mkdir -p aligner-cache && sudo chown 1000:1000 aligner-cache
```

```bash
docker compose --profile aligner up -d
```

The first start downloads the models, several gigabytes.

### 4. Check the Groq key

The service uses Groq for recognition, so «Настройки → Сервисы и ключи» (*Settings → Services and keys*) must have at least one Groq key.

## Check

«Настройки → Система → Точные тайминги» (*Settings → System → Precise timings*) should say «Подключён и отвечает» (*Connected and responding*). There is no separate button: the regular «Создать тайминги» (*Create timings*) now goes through the alignment service, and if it doesn't answer, poisq falls back to cloud mode on its own.

## Settings

The most useful ones:

| Variable | Default | Purpose |
|---|---|---|
| `ALIGNER_THREADS` | `0` (no limit) | How many cores to give the service. Limit it on a shared NAS |
| `ALIGNER_TOKEN` | empty | Access token for the service; set the same value on the service and in poisq |
| `ALIGNER_MAX_SEC` | `1500` | Maximum track length, in seconds |
| `ALIGNER_MUSIC_PATH` (in poisq) | same as `MUSIC_PATH` | If the music is mounted at a different path in the service |

All variables are in the [reference](/en/reference/configuration#poisq-aligner-variables); how the service works is described in [Lyrics and Aligner](/en/architecture/lyrics-aligner).
