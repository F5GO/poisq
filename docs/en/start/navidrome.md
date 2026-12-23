# How do I set up Navidrome?

poisq is an add-on to Navidrome: it reads the Navidrome database, checks passwords through Navidrome and proxies to it everything it doesn't handle itself. So we start Navidrome first, and we start it **the way its official documentation recommends**: [navidrome.org/docs/installation/docker](https://www.navidrome.org/docs/installation/docker/).

::: tip Navidrome is already running?
If you already run Navidrome in Docker, you can skip this step. Note where its data folder (`/data`) and music folder (`/music`) are, and go on to [adding poisq](./poisq).
:::

## 1. Create a project folder

All files of the stack live in one folder. This is where `docker-compose.yml` and the `data` folder with the Navidrome and poisq databases will appear.

```bash
mkdir -p ~/poisq/data
cd ~/poisq
```

## 2. Give the data folder the right owner

In the official example, Navidrome runs not as root but as the user set in `user:`. That user must **own the data folder** and **be able to read the music**.

```bash
# Your UID and GID
id -u
id -g

# Hand the data folder over to this user
sudo chown -R $(id -u):$(id -g) ~/poisq/data
```

::: warning Logged in as root?
Then `id -u` returns `0`, and Navidrome will run as root. Take the UID:GID of the music owner or of a regular user, for example `1000:1000`, and use these numbers both in `chown` and in the `user:` line in the next step.
:::

If the music belongs to a different user (common on a NAS), take the music owner's UID:GID from `ls -n /path/to/your/music` and give the `data` folder to that user.

## 3. Create `docker-compose.yml`

This is the official Navidrome example with the paths filled in:

```yaml
services:
  navidrome:
    image: navidrome/navidrome:latest
    container_name: navidrome
    user: 1000:1000 # owns the data folder, can read the music
    ports:
      - "4533:4533"
    restart: unless-stopped
    environment:
      ND_LOGLEVEL: info
    volumes:
      - ./data:/data
      - /path/to/your/music:/music:ro
```

What matters here:

| Line | Why |
|---|---|
| `user: 1000:1000` | Replace with your UID:GID from step 2. Without this line Navidrome runs as root, which the official documentation advises against. |
| `./data:/data` | The Navidrome database `navidrome.db` and cache. poisq will mount this same folder later. |
| `/path/to/your/music:/music:ro` | Your music. Navidrome only needs to read it (`:ro`). |
| `4533:4533` | The web UI port. You need it now to create the admin user. We'll close it in the next step. |

::: info `PUID` and `PGID` don't work
That's a linuxserver.io image convention. The Navidrome image ignores them; use `user:`.
:::

## 4. Start it

```bash
docker compose up -d
docker compose logs -f navidrome
```

The log should show `Creating DB Schema`, `Scanner: Starting scan` and `Navidrome server is ready!`. Press `Ctrl+C` to leave the log.

## 5. Create the admin user

Open `http://<server-IP>:4533`. On the first visit Navidrome offers to create an admin account: enter a name and password and click **Create Admin**. Nothing else needs configuring.

Meanwhile Navidrome scans the music folder in the background. A thousand tracks take under a minute; fifty thousand take a quarter of an hour or longer.

## Check

- [ ] Your albums are visible in the Navidrome web UI.
- [ ] The file `navidrome.db` has appeared in `~/poisq/data`.

## If something went wrong

| Symptom | Cause and fix |
|---|---|
| The container exits with `unable to open database file` | The `user:` user can't write to `./data`. Repeat step 2. |
| The UI opens but the library is empty, the log shows `open /music: permission denied` | The `user:` user can't read the music. Give it ownership or allow everyone to read: `sudo chmod -R a+rX /path/to/your/music`. |
| The page doesn't open | Check that the container is running (`docker compose ps`) and that port 4533 isn't blocked by a firewall. |

The full list of Navidrome settings is in its documentation: [navidrome.org/docs/usage/configuration/options](https://www.navidrome.org/docs/usage/configuration/options/).

**Next:** [adding poisq →](./poisq)
