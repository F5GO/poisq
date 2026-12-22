# What do I do after the first start?

The containers are running. Now let's open **poisq Studio**, the web panel where everything else is configured, and go through the four "Getting started" steps.

## 1. Open Studio {#open-studio}

Studio listens on port 4535 and answers private and VPN addresses only. In the template the port is published on `127.0.0.1`, so Studio can only be opened from the server itself. Pick a convenient way.

### Option A. SSH tunnel (always works)

On your computer, run:

```bash
ssh -L 4535:127.0.0.1:4535 <user>@<server-IP>
```

While the session is open, Studio is available in your browser at `http://localhost:4535`.

### Option B. Open Studio on the home network

If the server is at home, you can publish the port on its home-network address. In `docker-compose.yml`, change the port line of the `poisq` service (use your server's address instead of `192.168.1.10`):

```yaml
      - "192.168.1.10:4535:4535"   # was "127.0.0.1:4535:4535"
```

and restart: `docker compose up -d`. Studio will open at `http://<server-IP>:4535` from any computer on the home network. Studio itself rejects requests from public addresses, but **don't forward this port on your router or through FRP**.

### Option C. Over VPN

Over Tailscale, WireGuard and similar, Studio opens just as it does at home: VPN addresses (`100.64.0.0/10` and private networks) are allowed. If your VPN uses other addresses, add them to `LOCAL_NETWORKS`.

::: info Studio opens by IP, but not by any name
Studio accepts private IP addresses, `localhost`, names without a dot (`nas`) and names in the `.local`, `.lan`, `.internal`, `.home.arpa` and `.localhost` zones. This protects against DNS rebinding attacks. If you open Studio by another name, for example through a reverse proxy at `studio.home.example`, list it in the `ADMIN_HOSTS` variable. See [Studio away from home](/en/guides/studio-access).
:::

## 2. Go through "Getting started"

On a new installation, the «Медиатека» (*Library*) page in Studio shows four steps.

### Step 1. Music found

Studio reads the catalog from the Navidrome database on its own; this takes from a few seconds to a few minutes. If the step doesn't get checked:

- make sure Navidrome has finished scanning;
- open «Настройки → Медиатека» (*Settings → Library*) and click «Обновить сейчас» (*Refresh now*);
- make sure both containers see the music at `/music`.

### Step 2. AI key

Add a **Groq** key in «Настройки → Сервисы и ключи» (*Settings → Services and keys*). The key is free; get it at [console.groq.com/keys](https://console.groq.com/keys). Studio checks the key before saving it, without spending any quota.

The key is needed for timings, biographies and disputed covers. Lyrics, search and tags work without it, so you can skip this step. Which other keys exist and what they give you is covered in [Service keys](/en/guides/keys).

### Step 3. Connect the app

This step is about the poisq iPhone app and the secure connection over the internet. If for now you only listen at home or in another player, skip it and come back later: [poisq app](/en/guides/app).

### Step 4. Check the library

Click «Проверить медиатеку» (*Check library*). poisq will find broken encoding, missing and small covers, discrepancies with MusicBrainz and misplaced files. Everything it finds appears in «Исправления» (*Fixes*). Files are not changed. How to review fixes is covered in [Tags, covers and folders](/en/guides/fixes).

## 3. A Navidrome account for Studio (optional)

Studio reads the Navidrome database and the files directly. The account is needed only for fallback paths: playing a track whose file isn't in `/music`, and showing a cover that is neither on disk nor in the Navidrome cache. If your music is mounted correctly, you can skip this step.

1. In Navidrome (`http://<server-IP>:4536`), create a regular user without admin rights, for example `studio`.
2. In Studio, open «Настройки → Медиатека → Учётная запись Navidrome для Studio» (*Settings → Library → Navidrome account for Studio*), enter the name and password and click «Проверить и сохранить» (*Check and save*).

The password is stored encrypted.

## Check

- [ ] Studio opens, and your tracks are visible on the «Медиатека» (*Library*) page.
- [ ] The first suggestions have appeared in «Исправления» (*Fixes*), or Studio reported that everything is fine.

**Next:** [connecting a player →](./players)
