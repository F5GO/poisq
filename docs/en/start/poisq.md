# How do I add poisq to Navidrome?

poisq is added as a second service to the same `docker-compose.yml`. It needs three things from Navidrome:

1. **The network.** poisq reaches Navidrome by the name `navidrome` inside the Docker network, so both services must be in one file (or on one network).
2. **The data folder.** poisq reads the `navidrome.db` database to know the catalog. It keeps its own database and keys separately in `poisq-data`, which Navidrome can't access.
3. **The music folder.** The same folder, **at the same path `/music`**, but with write access: poisq writes `.lrc`, `cover.jpg` and corrected tags there.

## 1. Add poisq to `docker-compose.yml`

Create a folder for the poisq database and keys. Its owner is the same as in the `user:` line:

```bash
mkdir -p ~/poisq/poisq-data
sudo chown 1000:1000 ~/poisq/poisq-data
sudo chmod 700 ~/poisq/poisq-data
```

Open the file from the previous step and make it look like this. Changes to the `navidrome` service are marked with comments.

```yaml
services:
  navidrome:
    image: navidrome/navidrome:latest
    container_name: navidrome
    user: 1000:1000
    # The port is no longer published: only poisq talks to Navidrome, over the Docker network.
    # At home the Navidrome web UI opens through the poisq home port (:4536).
    # ports:
    #   - "4533:4533"
    restart: unless-stopped
    environment:
      ND_LOGLEVEL: info
    volumes:
      - ./data:/data
      - /path/to/your/music:/music:ro

  poisq:
    image: ghcr.io/f5go/poisq:latest
    container_name: poisq
    user: 1000:1000
    security_opt: ["no-new-privileges:true"]
    cap_drop: ["ALL"]
    read_only: true
    tmpfs: ["/tmp:size=256m,mode=1777"]
    restart: unless-stopped
    depends_on:
      - navidrome
    ports:
      - "4534:4534"            # public port: Subsonic and secure sign-in
      - "192.168.1.10:4536:4536"  # home port: replace with the server's home-network address
      - "127.0.0.1:4535:4535"  # Studio: from the server itself only
    environment:
      NAVIDROME_URL: "http://navidrome:4533"
      LAN_LISTEN_ADDR: ":4536"
      POISQ_DB_PATH: "/config/poisq.db"
      ALIASES_FILE: "/config/aliases.json"
    volumes:
      - ./data:/data                    # the same data folder as Navidrome
      - ./poisq-data:/config            # poisq database and keys, for poisq only
      - /path/to/your/music:/music      # the same music, but writable
```

The other poisq defaults already fit this layout: the Navidrome database is expected at `/data/navidrome.db`, the music is at `/music`. The full list is in the [environment variable reference](/en/reference/configuration).

## 2. Why these ports

poisq listens on three ports, each with its own audience:

| Port | Who connects | Can it be exposed to the internet? |
|---|---|---|
| **4534** public | The poisq app and Subsonic clients from the internet. Lets through only the Subsonic API and secure sign-in; the Navidrome web UI is closed here. | Yes, it's the only such port. How to do it safely is covered in [Access from the internet](/en/guides/internet). |
| **4536** home | Any Subsonic player and the Navidrome web UI on the home network. Answers private and VPN addresses only. | **No.** |
| **4535** Studio | Your browser. Answers private and VPN addresses only. | **No.** |

Navidrome's port 4533 is no longer needed from outside: you've already created the admin user, and the Navidrome UI now opens at `http://<server-IP>:4536`.

## 3. Start it

```bash
docker compose up -d
docker compose logs -f poisq
```

On first start poisq creates `poisq.db` and the encryption master key, and reads the catalog from Navidrome. There should be no errors like `no such table` or `unable to open` in the log.

## 4. File permissions

poisq runs as the user from the `user:` line, so that user must be able to write to the music folder: the simplest choice is the UID:GID of its owner (`ls -n /path/to/your/music`). New folders and files get the permissions of their parent folder. In folders with ACLs (TrueNAS, SMB shares), permissions are inherited the same way as for files created over the network.

## Check

```bash
docker compose ps
```

- [ ] Both containers are `running`.
- [ ] `http://<server-IP>:4536` from the home network opens the Navidrome sign-in page.
- [ ] `poisq.db` and `.poisq_master_key` have appeared in `~/poisq/poisq-data`.

::: warning Keep `.poisq_master_key`
This file encrypts the service keys you'll add in Studio. Without it, you'll have to enter the keys again after moving to another server. Instead of the file, you can set the key yourself with the `POISQ_SECRET_KEY` variable. See [Backups](/en/operate/backup).
:::

::: details The repository's `docker-compose.yml` looks different
The [`docker-compose.yml`](https://github.com/F5GO/poisq/blob/main/docker-compose.yml) at the repository root follows the same layout with more comments. It also describes the optional `aligner` service; see [Precise timings](/en/guides/aligner).
:::

## If something went wrong

| Symptom | Cause and fix |
|---|---|
| poisq keeps restarting, the log shows an error about `navidrome.db` | The services use different data folders. Both must have the same `./data:/data`. |
| Studio says «Музыка пока не найдена» (*No music found yet*) | Navidrome is still scanning, or the music paths differ. Music must be mounted at `/music` in both services. |
| Applying fixes ends with a write error | The music is mounted with `:ro` for poisq. Remove `:ro` from the `poisq` service. Or the `user:` user can't write to the music folder. |
| The log shows `unable to open database file` or `permission denied` for `/config` | The `poisq-data` folder belongs to another user. Repeat the `chown` from step 1. |

**Next:** [first run →](./first-run)
