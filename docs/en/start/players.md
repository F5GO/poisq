# How do I listen from my phone and computer?

poisq speaks Subsonic, just like Navidrome. So any player with Subsonic or OpenSubsonic support will do: Symfonium, Amperfy, play:Sub, Substreamer, Feishin, Supersonic, Sonixd and others. You don't need a special player for poisq.

## At home: home port 4536

Add a server in your player's settings:

| Field | Value |
|---|---|
| Address | `http://<server-IP>:4536` |
| Username and password | Your Navidrome account |
| Server type | Subsonic, OpenSubsonic or Navidrome (if the player asks) |

The home port answers addresses from the home network and VPN only, so encryption isn't required for it.

::: tip Does your player use the "Navidrome API"?
Some clients (Feishin, for example) can talk to Navidrome through its own API. That works on the home port. On public port 4534 Navidrome's own API is closed; choose Subsonic mode there.
:::

## Check smart search

Search your player for something misspelled:

| Query | What should be found | Why |
|---|---|---|
| `rbyj` | Кино | forgot to switch the keyboard layout |
| `металика` | Metallica | spelled by ear in Russian |
| `splean` | Сплин | transliteration and a typo |
| `оф` | The Offspring | suggestions from the first letters |

If these are found, poisq works. Search corrects queries in any player, because the correction happens on the server.

## Lyrics in the player

Lyrics that poisq finds or creates are saved as `.lrc` files next to the tracks, and players get them from Navidrome. Time-synced lyrics are shown by clients with OpenSubsonic support: Symfonium, Feishin, Amperfy, the poisq app. How to fill your library with lyrics is covered in [Lyrics and timings](/en/guides/lyrics).

## Away from home

Port 4536 is not exposed to the internet. To listen away from home, there are two ways:

- **A VPN to home** (Tailscale, WireGuard): the player keeps using the home port; nothing else needs configuring.
- **Public port 4534** behind a reverse proxy with HTTPS. Works for any player, and with the poisq app the traffic is also encrypted all the way to the server. Setup is covered in [Access from the internet](/en/guides/internet).

## Done

The basic installation is complete: Navidrome streams the music, poisq fixes search, Studio opens. Next, by task:

- [Which keys to add and why](/en/guides/keys)
- [Fill the library with song lyrics](/en/guides/lyrics)
- [Tidy up tags, covers and folders](/en/guides/fixes)
- [Listen from the internet](/en/guides/internet)
- [Play music on speakers](/en/guides/speakers)
