# How do I listen away from home?

There are two ways; pick one.

| | VPN to home | Public address |
|---|---|---|
| What you need | Tailscale, WireGuard or similar on the server and phone | A domain, a reverse proxy with HTTPS, one forwarded port |
| Which players | Any, through home port 4536 | Any Subsonic player; the poisq app with encryption |
| Who can see the server | Only your devices | The whole internet (but only the Subsonic API) |
| Difficulty | Low | Medium |

**If in doubt, start with a VPN.** Install a VPN client on the server and phone, and the player keeps using `http://<server-VPN-address>:4536`. Studio opens the same way. poisq allows Tailscale addresses (`100.64.0.0/10`) and private networks on its own. If your VPN hands out other addresses, add them to `LOCAL_NETWORKS`.

The rest of this page is about a public address.

## The one-port rule

**Only port 4534** is exposed to the internet. Ports 4535 (Studio) and 4536 (home) are not forwarded anywhere: not on the router, not through FRP, not through a reverse proxy.

The home port is published on one address only: the server's home-network or VPN address. Where to set it depends on your `docker-compose.yml`:

- **The file from [this guide](/en/start/poisq):** the address is written directly in the port line, `"192.168.1.10:4536:4536"`.
- **The file from the repository:** the address comes from the `LAN_BIND_IP` variable (default `127.0.0.1`). Set it in `.env` next to the file, for example `LAN_BIND_IP=192.168.1.10`.

Do not publish 4536 on all interfaces: under IPv6, rootless Docker or Docker Desktop, Docker replaces the client address with its gateway address, and poisq takes an internet client for a local one.

Even if that happens by mistake, Studio and the home port reject requests from public addresses. But this protection only works as long as the reverse proxy tells poisq the real client address. Plain TCP forwarding (FRP in `tcp` mode, port forwarding on the router) hides the address, so these ports must never be forwarded at all.

## What's available on port 4534

- The Subsonic and OpenSubsonic API (`/rest/*`) with smart search and biographies.
- The poisq app's secure sign-in.
- The Navidrome web UI and its own API are **closed** by default.

## 1. A reverse proxy with HTTPS

You need a domain pointing to your external IP and a reverse proxy that obtains a certificate and forwards requests to `poisq:4534`.

::: code-group

```txt [Caddy]
music.example.com {
    reverse_proxy poisq:4534 {
        header_up X-Real-IP {remote_host}
        flush_interval -1
    }
}
```

```nginx [nginx]
server {
    listen 443 ssl;
    server_name music.example.com;
    # ssl_certificate ... ; ssl_certificate_key ... ;

    location / {
        proxy_pass http://127.0.0.1:4534;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
        proxy_buffering off;          # music and secure sign-in are streamed
        proxy_read_timeout 300s;
    }
}
```

:::

If the proxy runs in the same `docker-compose.yml`, point it at `poisq:4534`. If it runs on the host, at `127.0.0.1:4534`.

### Nginx Proxy Manager

In **Hosts → Proxy Hosts → Add Proxy Host**, fill in:

1. **Details:** your domain, scheme `http`, port `4534`. For the host, use `poisq` if NPM is in the same Docker network, otherwise the server's home-network address.
2. On the same tab, leave "Block Common Exploits" and "Cache Assets" **off**. The first answers 403 to some ordinary requests, such as adding an internet radio station or searching for certain words. The second caches images and isn't needed for the API.
3. **SSL:** request a certificate and turn on "Force SSL".
4. **Advanced:** turn off buffering, because music and secure sign-in are streamed:

   ```nginx
   proxy_buffering off;
   proxy_read_timeout 300s;
   ```

NPM passes `X-Real-IP` by itself. Do not expose the NPM admin panel (port 81) to the internet.

### The real client address {#real-client-address}

poisq limits the rate of sign-in attempts per client address. So the proxy must pass the address in the `X-Real-IP` header and **overwrite** it, not append to it.

- poisq trusts address headers only from proxies listed in `TRUSTED_PROXIES`. By default these are local and private networks, so a proxy on the same server or in the Docker network works without configuration.
- If your proxy passes the address in a different header, set it in `CLIENT_IP_HEADER`.

### FRP and CDN

If the server has no public IP, FRP or another tunnel to a VPS will do. Forward **only 4534** through it, and terminate HTTPS on the VPS with a reverse proxy. The poisq app's secure sign-in also works through a CDN: encryption runs on top of regular HTTPS, and the CDN sees only the address, time and traffic volume.

## 2. Check

```bash
curl -s "https://music.example.com/rest/ping?f=json"
```

A reply containing `subsonic-response` means poisq is reachable. And `https://music.example.com/` should return 404: the Navidrome web UI is closed from outside.

## 3. Choose who gets in

Studio: «Настройки → Приложение и доступ → Вход из интернета» (*Settings → App and access → Sign-in from the internet*). This setting applies only to the public port; it doesn't affect the home network.

| Mode | Who can sign in over the internet | When to choose it |
|---|---|---|
| «Любые Subsonic-клиенты» (*Any Subsonic clients*), the default | Every player with the right password | You use third-party players away from home. Passwords of regular clients are visible to the CDN, if there is one |
| «Только защищённый вход для выбранных аккаунтов» (*Secure sign-in only for selected accounts*) | The listed accounts only from the poisq app, everyone else as usual | Some people use the poisq app, others use other players |
| «Только защищённый вход» (*Secure sign-in only*) | Only the poisq app paired by QR. Everyone else is refused even with the right password | Everyone uses the poisq app |
| «Открыть и веб-интерфейс Navidrome» (*Also open the Navidrome web UI*) | Plus the Navidrome web UI from the internet | Not recommended |

The "secure sign-in only" modes can be enabled after you [connect the poisq app](/en/guides/app).

::: warning If regular clients already went through a CDN
A regular Subsonic sign-in sends a password token in the request URL, and the CDN can see it. After switching to secure sign-in, change your users' passwords in Navidrome.
:::
