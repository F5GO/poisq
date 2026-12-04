# iOS client

Besides the main Go service and `poisq-aligner`, the project has a native iOS client.

## Native iOS client (`app/ios`)

The **Poisq** client is written in **Swift 6.0 / SwiftUI (`@Observable`)** for **iOS 26.1** (`en` and `ru` localizations) with a single external dependency, `AudioStreaming` (`>= 1.4.5`).

### Project modules

| Module / target | Purpose |
|---|---|
| `PoisqKit/PoisqCore` | Models (`Song`, `ReplayGain`, `Lyrics`, `Album`, `Artist`, `ArtistInfo`, `Playlist`, `Podcast*`, `RadioStation`), `SubsonicClient` (`v=1.16.1`, `c=poisq`, `f=json`, token authentication and custom HTTP headers), the `Capabilities` auto-detector, the client-side `KeyboardLayout`. |
| `PoisqKit/PoisqPlayback` | The `PlaybackEngine` protocol, the `AudioStreamingEngine` and `CastEngine` implementations, the `Player` queue orchestrator, `Equalizer`, `NowPlayingBridge` (`MPNowPlayingInfoCenter` / `MPRemoteCommandCenter`), `HomeMix` and `PlayHistoryLog` (up to 500 entries). |
| `Poisq` (`app.poisq.ios`) | The SwiftUI interface, a customizable home screen (`HomeLayout`) and pins (`PinStore`), offline downloads, caches, server profiles, `CarPlay/`, `Intents/`. |
| `PoisqWidgets` | A WidgetKit extension without network access: it reads state and covers from the App Group. |
| `Shared` | The shared `SharedStore` in the `group.app.poisq.ios` App Group, deep links `poisq://album|artist|playlist/<id>` and `poisq://player`, basic `AudioPlaybackIntent`s. |

### Key capabilities in the code

- **Playback and DSP**: a gapless queue, endless shuffle, automatic similar-track mixes (`autoplay` with repeat spreading via `Player.spread`), a sleep timer with an 8-second fade-out, `ReplayGain` (`off`/`track`/`album`), and the DSP chain `gain → AVAudioUnitEQ (16 bands) → Apple PeakLimiter`.
- **Equalizer and AutoEq**: a 10-band graphic EQ and a parametric EQ with up to 16 bands (`peak`, `lowShelf`, `highShelf`), 27 built-in presets, automatic switching by genre, automatic `headroom` and **import of AutoEq headphone correction profiles (`ParametricEQ.txt`)**.
- **Synced lyrics**: loaded via OpenSubsonic `getLyricsBySongId` (falling back to `getLyrics`), a full-screen karaoke mode, seeking by tapping a line, hyphenation of long words via `Hyphenator` (`NLLanguageRecognizer` + `CFStringGetHyphenationLocationBeforeIndex`).
- **Offline and caching**: background downloads (`URLSessionConfiguration.background`, a storage limit, `downloadedOnly` and `autoOffline` modes), read-ahead caching of the current and next 2 tracks (`StreamCache`, LRU, 1 GB by default), a two-level cover cache (`CoverCache`: 250 items / 100 MB in memory plus disk).
- **Cast / Music Assistant**: auto-detection of the `poisq` extension in `getOpenSubsonicExtensions` and seamless engine switching between `AudioStreamingEngine` and `CastEngine` while keeping the queue and position.
- **Multiple servers and failover**: passwords and custom HTTP headers are stored in the **Keychain** (`kSecAttrAccessibleAfterFirstUnlock`); each server can have fallback URLs (`alternateURLs`) with automatic switching on connection loss and a return to the primary address.
- **CarPlay, widgets and Siri**: `CPTabBarTemplate` (5 tabs) and `CPNowPlayingTemplate`, the `NowPlayingWidget` and `RecentAlbumsWidget` widgets, catalog indexing in Spotlight (`CSSearchableIndex`) and Siri voice commands (`PoisqShortcuts`).
