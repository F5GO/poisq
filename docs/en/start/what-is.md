# What is poisq, and do I need it?

**poisq** is a companion service for the [Navidrome](https://www.navidrome.org/) music server. Navidrome keeps the catalog and user accounts and streams the music. poisq sits in front of it and adds what Navidrome doesn't have.

## What you get

- **Search that forgives mistakes.** The query `Тшкмфтф` finds *Nirvana* (typed with the wrong keyboard layout), `rbyj` finds *Кино*, `офспринг` finds *The Offspring* (spelled by ear in Cyrillic), and typos are fixed on the fly. It works in any Subsonic client; nothing needs to be installed on your phone.
- **Song lyrics with timings.** poisq looks for lyrics in LRCLIB, Yandex Music, NetEase and Genius, cross-checks the versions and saves an `.lrc` file next to the track. If timings exist nowhere, they can be built from the audio.
- **Tidy tags and covers.** poisq finds garbled Cyrillic, missing and small covers, checks tags against MusicBrainz, identifies untagged tracks by their sound and suggests sorting files into `Artist/Album` folders. Files don't change until you click "Apply", and any change can be undone.
- **Artist biographies in Russian**, assembled from music catalogs and fact-checked. Clients show them on the artist page.
- **poisq Studio**, a web panel for all of the above.
- **A secure connection for the poisq app** over the internet: sign-in, requests and music are encrypted all the way to the server, even when traffic goes through a CDN.
- **Playback on speakers** through Music Assistant.

## What poisq doesn't do

- **It doesn't replace Navidrome.** poisq won't start without Navidrome: the catalog, users and streaming stay with Navidrome.
- **It doesn't download music.** It works only with the files already in your folder.
- **It doesn't change files silently.** Everything related to tags, covers and folders goes to «Исправления» (*Fixes*) first.

## How it fits together

```
 Players (Subsonic)        poisq app                 Your browser
        │                        │                       │
        ▼ :4536 at home          ▼ :4534 from internet   ▼ :4535 home only
 ┌──────────────────────────────────────────────────────────────┐
 │                            poisq                             │
 │     smart search · biographies · secure sign-in · Studio     │
 └──────────────┬───────────────────────────────┬───────────────┘
                ▼                               ▼
        Navidrome (:4533)                Music folder /music
       catalog, users,                  .lrc, cover.jpg, tags
          streaming
```

Navidrome and poisq run from one `docker-compose.yml`, share a data folder (poisq reads the Navidrome database) and use the same music folder. Navidrome reads the music; poisq can write to it.

A detailed diagram for developers is in the [Architecture](/en/architecture/overview) section.

## Is it right for me?

poisq suits you if you already have, or are ready to set up, a home server (NAS, mini PC, VPS) with Docker and your own music collection. If Navidrome is already running, installation takes about fifteen minutes.

**Next:** [what you need →](./requirements)
