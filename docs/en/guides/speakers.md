# How do I play music on speakers?

poisq can send the queue from the poisq app to speakers through [Music Assistant](https://www.music-assistant.io/), a server that controls Sonos, AirPlay, Chromecast, Home Assistant speakers and many others.

Music Assistant itself streams the music to the speakers from the same folder Navidrome uses. poisq tells it what to play and in what order, and loads long playlists in the background.

## What you need

- A running Music Assistant (usually on port 8095).
- A "Filesystem" provider in Music Assistant pointing at **the same music folder** as Navidrome.
- The poisq app: speaker playback works through the poisq extension, which third-party players don't know about.

## Setup

1. In Music Assistant, create a long-lived access token (in your user profile).
2. Studio: «Настройки → Колонки» (*Settings → Speakers*).
3. «Адрес Music Assistant» (*Music Assistant address*), for example `http://192.168.1.10:8095`.
4. «Токен доступа» (*Access token*): paste the token. It is stored encrypted; leaving the field empty keeps the current token.
5. «Источник музыки в Music Assistant» (*Music source in Music Assistant*): pick the provider with your files.
6. «Колонки, которые видны в приложении» (*Speakers visible in the app*): tick the ones you want.
7. «Проверить и сохранить» (*Check and save*).

::: tip Music Assistant in a different docker-compose
If Music Assistant runs separately, enter its address on the home network rather than a container name: poisq and Music Assistant must be able to reach each other over the network.
:::

## In the app

After saving, speakers appear in the poisq app. When you switch to a speaker, the queue and position move over with playback.

## If it doesn't work

| Symptom | What to check |
|---|---|
| «Сохранено, но Music Assistant не ответил» (*Saved, but Music Assistant did not respond*) | The address and port; whether Music Assistant is reachable from the poisq container |
| No speakers in the list | The speakers are visible in Music Assistant itself and ticked in Studio |
| A speaker stays silent | The Music Assistant provider points at the same folder and has finished scanning |
