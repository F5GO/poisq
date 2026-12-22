# How do I open Studio away from home?

Studio is a panel with full access to your library, so it never opens from the internet. It answers private and VPN addresses only, including addresses passed on by a reverse proxy. To reach it from outside, you first have to get "inside".

## SSH tunnel

If you have SSH access to the server:

```bash
ssh -L 4535:127.0.0.1:4535 <user>@<server>
```

Studio opens at `http://localhost:4535` while the session is open. This works with any way of publishing the port, including `127.0.0.1:4535:4535` from the template.

## VPN

Over Tailscale or WireGuard, Studio opens at the server's VPN address: `http://100.x.y.z:4535`. For that, the port must be published on more than `127.0.0.1`:

```yaml
    ports:
      - "127.0.0.1:4535:4535"
      - "100.x.y.z:4535:4535"   # the server's VPN address
```

Specify the address explicitly. `"4535:4535"` opens the port on every interface, and under IPv6, rootless Docker or Docker Desktop, Docker replaces the client address with its own: Studio takes an internet visitor for a local one, and it has no password. The VPN address must exist before the container starts: if Docker starts before the VPN, restart the stack.

If your VPN or home network uses addresses outside the private ranges and `100.64.0.0/10` (for example, your ISP's public IPv6 prefix), add them:

```yaml
    environment:
      LOCAL_NETWORKS: "2001:db8:1::/48"
```

## Studio behind a home reverse proxy

If you want to open Studio by name, for example `https://studio.home.example` through a proxy on your home network:

1. List the name in `ADMIN_HOSTS`, otherwise Studio replies `host not allowed`:

   ```yaml
       environment:
         ADMIN_HOSTS: "studio.home.example"
   ```

2. The proxy must pass the client address in `X-Real-IP` and be on a network listed in `TRUSTED_PROXIES`.

Names like `nas`, `*.local`, `*.lan`, `*.internal`, `*.home.arpa` and private IPs are allowed without configuration.

::: danger Don't publish Studio to the internet
Not even behind a reverse proxy password. If the proxy hides the client address, Studio's address-based protection stops working.
:::
