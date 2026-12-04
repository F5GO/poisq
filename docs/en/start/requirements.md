# What do I need?

## A server

Any Linux machine that can run Docker: a NAS (TrueNAS, Synology, Unraid, OpenMediaVault), a mini PC, a Raspberry Pi 4/5 or a VPS.

| | Minimum | Comfortable |
|---|---|---|
| CPU | 2 cores, `amd64` or `arm64` | 4 cores |
| Memory | 1 GB free | 2 GB or more |
| Disk for data | 1 GB | 5 GB for a large library |

poisq images are built for `linux/amd64` and `linux/arm64`; Navidrome images also for 32-bit ARM.

::: warning The precise timing service
The optional alignment service `poisq-aligner` is built for `linux/amd64` only, needs about 4 GB for its models and puts a noticeable load on the CPU. Not everyone needs it; see [Precise timings](/en/guides/aligner).
:::

## Music

A folder with your audio files (FLAC, MP3, M4A, OGG and anything else Navidrome understands) on the server's disk or on a mounted network share. It's most convenient when files are already arranged as `Artist/Album/track`, but that's not required: poisq will help you tidy up.

Find out and write down two things; you'll need them later:

```bash
# Full path to the music folder
ls /path/to/your/music

# Who owns the files: numeric UID and GID of the owner
ls -n /path/to/your/music | head -5
```

## Access to the server

- A way to run commands on the server: SSH or the NAS terminal.
- A browser on a computer in the same home network, to open Studio.

## Optional

- **A Groq key** (free) for timings, biographies and lyrics checks. Search, lyrics and tags work without it. All keys are listed in [Service keys](/en/guides/keys).
- **A domain and a reverse proxy with HTTPS** if you want to listen away from home. This is a separate step you can come back to later: [Access from the internet](/en/guides/internet).

**Next:** [installing Docker →](./docker)
