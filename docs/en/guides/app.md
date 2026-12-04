# How do I connect the poisq app?

The poisq iPhone app is a Subsonic player that can do what other clients can't: a **secure connection** to your server and playback on speakers through poisq.

## What the secure connection gives you

The app encrypts everything all the way to the server: username, password, requests, covers, music and offline downloads. Even when traffic goes through a CDN or someone else's network, an intermediary sees only the IP address, time, traffic volume and domain.

- The server proves itself with the key from the QR code; it can't be swapped unnoticed.
- A secure profile has no unencrypted path to the server: if the channel is unavailable, the app won't send the request in the clear.
- Each phone gets its own device token, which you can revoke from Studio.

## What you need beforehand

- A public HTTPS address that leads to port 4534: [Access from the internet](/en/guides/internet).
- A Navidrome account for each person.

## 1. Enable the secure connection in Studio

1. Studio: «Настройки → Приложение и доступ → Подключение приложения» (*Settings → App and access → Connect the app*).
2. In the «Внешний адрес» (*External address*) field, enter the address where poisq is reachable from the internet, for example `https://music.example.com`. `https` only, no path.
3. Click «Включить» (*Enable*).

Studio shows a QR code and, next to it, four emoji: the fingerprint of the server key.

## 2. Scan the QR code in the app

1. Open the sign-in form in the poisq app.
2. **Advanced → Scan poisq QR.**
3. Compare the emoji in the app with the emoji in Studio. If they match, the server is genuine.
4. Enter your Navidrome username and password and tap **Sign In**.

The **Sign In** button is active only once the secure channel is confirmed.

::: tip The QR code can be shown
The QR code contains no secrets; it only carries the server address and key. But only your users should connect with it. The emoji protect against a substituted QR code.
:::

## Devices

«Приложение и доступ → Устройства» (*App and access → Devices*) lists the connected phones. Revoking a device ends its sessions immediately, and the phone has to sign in again. If a user's password was changed in Navidrome or the user was deleted, all of their devices are revoked at the next sign-in check.

## If the key may have leaked

«Ключ сервера → Сбросить ключ» (*Server key → Reset key*). The old key and QR code stop working immediately, all devices are disconnected and must be paired again with the new QR code. The app warns about the key change: confirm it after comparing the emoji. If passwords may have leaked too, change them in Navidrome.

## Change the external address

Enter the new address in the same place. Connected devices stay on the old address. If it stops working, pair them again with the new QR code.

## Turn it off

«Выключить защищённое подключение» (*Turn off secure connection*): QR pairings stop working; the key and devices are kept until you enable it again.

## At home

A secure profile encrypts traffic on any network, including at home; there's nothing to switch. Third-party players at home connect to home port 4536.
