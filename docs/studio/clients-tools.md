# iOS-клиент

Помимо основного Go-сервиса и `poisq-aligner`, у проекта есть нативный iOS-клиент.

## Нативный iOS-клиент (`app/ios`)

Клиент **Poisq** написан на **Swift 6.0 / SwiftUI (`@Observable`)** под **iOS 26.1** (локализации `en` и `ru`) с единственной внешней зависимостью `AudioStreaming` (`>= 1.4.5`).

### Модули проекта

| Модуль / Таргет | Назначение |
|---|---|
| `PoisqKit/PoisqCore` | Модели (`Song`, `ReplayGain`, `Lyrics`, `Album`, `Artist`, `ArtistInfo`, `Playlist`, `Podcast*`, `RadioStation`), `SubsonicClient` (`v=1.16.1`, `c=poisq`, `f=json`, токен-авторизация и кастомные HTTP-заголовки), автодетектор `Capabilities`, клиентская раскладка `KeyboardLayout`. |
| `PoisqKit/PoisqPlayback` | Протокол `PlaybackEngine`, реализации `AudioStreamingEngine` и `CastEngine`, оркестратор очереди `Player`, `Equalizer`, `NowPlayingBridge` (`MPNowPlayingInfoCenter` / `MPRemoteCommandCenter`), `HomeMix` и `PlayHistoryLog` (до 500 записей). |
| `Poisq` (`app.poisq.ios`) | Интерфейс SwiftUI, настраиваемая главная (`HomeLayout`) и пины (`PinStore`), оффлайн-загрузки, кэши, профили серверов, `CarPlay/`, `Intents/`. |
| `PoisqWidgets` | Расширение WidgetKit без сетевого доступа — читает состояние и обложки из App Group. |
| `Shared` | Общий `SharedStore` в App Group `group.app.poisq.ios`, диплинки `poisq://album|artist|playlist/<id>` и `poisq://player`, базовые `AudioPlaybackIntent`. |

### Ключевые возможности в коде

- **Воспроизведение и DSP**: gapless-очередь, бесконечный shuffle, автоподборка похожих треков (`autoplay` с разведением повторов `Player.spread`), таймер сна с 8-секундным затуханием, `ReplayGain` (`off`/`track`/`album`), DSP-цепочка `gain → AVAudioUnitEQ(16 полос) → Apple PeakLimiter`.
- **Эквалайзер и AutoEq**: 10-полосный графический и до 16 полос параметрический (`peak`, `lowShelf`, `highShelf`), 27 встроенных пресетов, автопереключение по жанру, автоматический `headroom` и **импорт профилей коррекции наушников AutoEq (`ParametricEQ.txt`)**.
- **Синхронизированные тексты**: загрузка через OpenSubsonic `getLyricsBySongId` (fallback `getLyrics`), полноэкранный караоке-режим, перемотка по тапу на строку, перенос длинных слов через `Hyphenator` (`NLLanguageRecognizer` + `CFStringGetHyphenationLocationBeforeIndex`).
- **Оффлайн и кэширование**: фоновые загрузки (`URLSessionConfiguration.background`, лимит места, режим `downloadedOnly` и `autoOffline`), упреждающее кэширование текущего и 2 следующих треков (`StreamCache`, LRU, дефолт 1 ГБ), двухуровневый кэш обложек (`CoverCache`: 250 шт / 100 МБ в памяти + диск).
- **Cast / Music Assistant**: автообнаружение расширения `poisq` в `getOpenSubsonicExtensions` и бесшовное переключение движка между `AudioStreamingEngine` и `CastEngine` с сохранением очереди и позиции.
- **Мультисерверность и Failover**: пароли и кастомные HTTP-заголовки хранятся в **Keychain** (`kSecAttrAccessibleAfterFirstUnlock`); для каждого сервера задаются запасные URL (`alternateURLs`) с автоматическим переключением при обрыве и возвратом на основной адрес.
- **CarPlay, виджеты и Siri**: `CPTabBarTemplate` (5 вкладок) и `CPNowPlayingTemplate`, виджеты `NowPlayingWidget` и `RecentAlbumsWidget`, индексация каталога в Spotlight (`CSSearchableIndex`) и голосовые команды Siri (`PoisqShortcuts`).

