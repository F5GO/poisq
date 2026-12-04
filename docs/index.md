---
layout: home
title: Документация

hero:
  name: poisq
  text: Умный прокси и медиастудия для Navidrome
  tagline: Поиск, который прощает раскладку и опечатки, тексты песен с таймингами, порядок в тегах и обложках, биографии на русском и защищённый доступ из интернета.
  actions:
    - theme: brand
      text: Установить за 15 минут
      link: /start/
    - theme: alt
      text: Что такое poisq
      link: /start/what-is
    - theme: alt
      text: GitHub
      link: https://github.com/F5GO/poisq

features:
  - title: "Поиск без ошибок"
    details: "«rbyj» найдёт Кино, «металика» — Metallica, опечатки исправляются на лету. Работает в любом Subsonic-плеере."
    link: /start/players
  - title: "Тексты и тайминги"
    details: "Четыре базы текстов со сверкой вариантов. Если таймингов нет нигде, poisq построит их по звуку."
    link: /guides/lyrics
  - title: "Теги, обложки, папки"
    details: "Битая кириллица, мелкие обложки, треки без тегов и неразложенные файлы. Ничего не меняется без вашего решения, всё отменяется."
    link: /guides/fixes
  - title: "Биографии на русском"
    details: "Проверенные по фактам описания исполнителей прямо в плеере. Ручная правка всегда главнее автоматической."
    link: /guides/biographies
  - title: "Защищённый доступ"
    details: "Приложение poisq шифрует логины, запросы и музыку до сервера, даже через CDN. Подключение по QR."
    link: /guides/app
  - title: "Колонки"
    details: "Очередь из приложения poisq на колонки через Music Assistant: Sonos, AirPlay, Chromecast и другие."
    link: /guides/speakers
---

<div class="poisq-ports-strip">
  <div class="poisq-ports-grid">
    <div class="poisq-port-card">
      <div class="poisq-port-head">
        <span class="poisq-port-num">:4534</span>
        <span class="poisq-port-tag">Публичный</span>
      </div>
      <p class="poisq-port-desc">Subsonic API с умным поиском и защищённый вход приложения poisq. Единственный порт, который можно открыть в интернет.</p>
    </div>
    <div class="poisq-port-card">
      <div class="poisq-port-head">
        <span class="poisq-port-num">:4536</span>
        <span class="poisq-port-tag">Домашний</span>
      </div>
      <p class="poisq-port-desc">Любые Subsonic-плееры и веб-интерфейс Navidrome в домашней сети и через VPN.</p>
    </div>
    <div class="poisq-port-card">
      <div class="poisq-port-head">
        <span class="poisq-port-num">:4535</span>
        <span class="poisq-port-tag">Studio</span>
      </div>
      <p class="poisq-port-desc">Веб-панель <strong>poisq Studio</strong>: тексты, исправления, биографии, ключи и доступ. Только дома или через VPN.</p>
    </div>
  </div>
</div>
