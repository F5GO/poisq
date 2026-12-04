---
layout: home
title: Documentation

hero:
  name: poisq
  text: A smart proxy and media studio for Navidrome
  tagline: Search that forgives wrong keyboard layouts and typos, time-synced lyrics, tidy tags and covers, Russian artist biographies and secure access from the internet.
  actions:
    - theme: brand
      text: Install in 15 minutes
      link: /en/start/
    - theme: alt
      text: What is poisq
      link: /en/start/what-is
    - theme: alt
      text: GitHub
      link: https://github.com/F5GO/poisq

features:
  - title: "Search without mistakes"
    details: "“rbyj” finds Кино, “металика” finds Metallica, typos are fixed on the fly. Works in any Subsonic player."
    link: /en/start/players
  - title: "Lyrics and timings"
    details: "Four lyrics databases with cross-checking. If timings exist nowhere, poisq builds them from the audio."
    link: /en/guides/lyrics
  - title: "Tags, covers, folders"
    details: "Garbled Cyrillic, small covers, untagged tracks and misplaced files. Nothing changes without your decision, and everything can be undone."
    link: /en/guides/fixes
  - title: "Russian biographies"
    details: "Fact-checked artist descriptions right in your player. A manual edit always takes precedence over the automatic one."
    link: /en/guides/biographies
  - title: "Secure access"
    details: "The poisq app encrypts sign-in, requests and music all the way to your server, even through a CDN. Pairing by QR code."
    link: /en/guides/app
  - title: "Speakers"
    details: "Send the queue from the poisq app to speakers through Music Assistant: Sonos, AirPlay, Chromecast and more."
    link: /en/guides/speakers
---

<div class="poisq-ports-strip">
  <div class="poisq-ports-grid">
    <div class="poisq-port-card">
      <div class="poisq-port-head">
        <span class="poisq-port-num">:4534</span>
        <span class="poisq-port-tag">Public</span>
      </div>
      <p class="poisq-port-desc">Subsonic API with smart search and the poisq app's secure sign-in. The only port you may expose to the internet.</p>
    </div>
    <div class="poisq-port-card">
      <div class="poisq-port-head">
        <span class="poisq-port-num">:4536</span>
        <span class="poisq-port-tag">Home</span>
      </div>
      <p class="poisq-port-desc">Any Subsonic player and the Navidrome web UI, on your home network and over VPN.</p>
    </div>
    <div class="poisq-port-card">
      <div class="poisq-port-head">
        <span class="poisq-port-num">:4535</span>
        <span class="poisq-port-tag">Studio</span>
      </div>
      <p class="poisq-port-desc">The <strong>poisq Studio</strong> web panel: lyrics, fixes, biographies, keys and access. Home network or VPN only.</p>
    </div>
  </div>
</div>
