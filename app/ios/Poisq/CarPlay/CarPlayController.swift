import CarPlay
import UIKit
import PoisqCore
import PoisqPlayback

/// Дерево шаблонов CarPlay: «Главная» с подборками треков, избранное, плейлисты, медиатека + «Сейчас играет».
/// Очередь и воспроизведение — только через `Player`. Блоки «Главной» — в CarPlayHome.swift.
@MainActor
final class CarPlayController: NSObject, CPNowPlayingTemplateObserver {
    let model: AppModel
    let interface: CPInterfaceController
    private(set) var observing = true

    /// Вкладки каталога: шаблоны живут всё подключение, при смене сервера или медиатеки меняется только содержимое.
    /// Их четыре: больше в CarPlay для музыки гарантированно не помещается, лишняя вкладка роняет приложение.
    let home = CarPlayController.listTemplate(title: String(localized: "Home"), systemImage: "house")
    private let favorites = CarPlayController.listTemplate(title: String(localized: "Favorites"), systemImage: "heart")
    private let playlists = CarPlayController.listTemplate(title: String(localized: "Playlists"), systemImage: "music.note.list")
    private let library = CarPlayController.listTemplate(title: String(localized: "Library"), systemImage: "square.stack")
    /// Что сейчас на «Главной»: без изменений список не трогаем, иначе он дёргается под пальцем.
    var shownHome: [HomeBlock]?
    /// Обложки «Главной»: при обновлении списка они встают сразу, без мигания.
    let homeCovers = NSCache<NSString, UIImage>()
    /// Для какого подключения и какой медиатеки загружены вкладки.
    private var shownClient: SubsonicClient?
    private var shownKey = ""

    /// CarPlay ограничивает длину списков; запрашиваем не больше.
    var limit: Int { max(CPListTemplate.maximumItemCount, 1) }

    /// Без обработчика CarPlay на неудачный переход (возврат с корня, двойное нажатие) бросает исключение и роняет приложение.
    static let ignoreFailure: (Bool, (any Error)?) -> Void = { _, _ in }

    init(model: AppModel, interface: CPInterfaceController) {
        self.model = model
        self.interface = interface
    }

    // MARK: Жизненный цикл

    func start() {
        let tabs = CPTabBarTemplate(templates: [home, favorites, playlists, library])
        interface.setRootTemplate(tabs, animated: false, completion: Self.ignoreFailure)

        let nowPlaying = CPNowPlayingTemplate.shared
        nowPlaying.isUpNextButtonEnabled = true
        nowPlaying.isAlbumArtistButtonEnabled = false
        nowPlaying.add(self)
        refreshNowPlayingButtons()
        trackPlayer()
        loadCatalog()
        trackCatalog()
        trackHome()
    }

    /// Сервер или медиатеку сменили на телефоне — вкладки перечитываются. Сравниваем и сам клиент:
    /// после правки адреса или входа сервер в списке прежний, а подключение новое.
    private func trackCatalog() {
        guard observing else { return }
        withObservationTracking {
            _ = model.client
            _ = model.homeLoadKey          // сервер, медиатека, связь и состав главной
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, self.observing else { return }
                self.catalogChanged()
                self.reloadHome()
                self.trackCatalog()
            }
        }
    }

    private func catalogChanged() {
        let serverChanged = model.client !== shownClient
        guard serverChanged || model.contentKey != shownKey else { return }      // переименование сервера и т. п.
        // Открытые альбомы и очередь прежнего сервера на новом не сыграют. При смене одной медиатеки они остаются рабочими.
        if serverChanged { homeCovers.removeAllObjects() }
        if serverChanged, interface.templates.count > 1 { interface.popToRootTemplate(animated: false, completion: Self.ignoreFailure) }
        loadCatalog()
    }

    private func loadCatalog() {
        shownClient = model.client
        shownKey = model.contentKey
        reloadHome()
        load(favorites) { [self] c in
            let songs = try await c.starred(musicFolderId: model.selectedLibraryID).songs
            guard !songs.isEmpty else { return [] }
            let shuffle = CPListItem(text: String(localized: "Shuffle"), detailText: nil, image: Self.tile("shuffle", .blue, size: CPListItem.maximumImageSize))
            shuffle.handler = { [weak self] _, done in
                self?.model.player?.play(songs, startAt: songs.indices.randomElement() ?? 0, shuffled: true)
                self?.showNowPlaying()
                done()
            }
            return [shuffle] + songItems(Array(songs.prefix(limit - 1)), all: songs)
        }
        load(playlists) { [self] c in
            try await c.playlists().prefix(limit).map(playlistItem)
        }
        // Артисты — сразу на вкладке, а не за отдельной строкой: CarPlay пускает не глубже пяти экранов,
        // и артист → альбом → «Сейчас играет» → «Далее» иначе не поместились бы.
        load(library) { [self] c in
            let shelves = [albumList(String(localized: "Recently Played"), icon: "clock", type: "recent"),
                           albumList(String(localized: "Recently Added"), icon: "sparkles", type: "newest"),
                           albumList(String(localized: "Albums"), icon: "square.stack", type: "alphabeticalByName")]
            let artists = try await c.artists(musicFolderId: model.selectedLibraryID).prefix(max(limit - shelves.count, 0)).map(artistItem)
            return shelves + artists
        }
    }

    func stop() {
        observing = false
        CPNowPlayingTemplate.shared.remove(self)
    }

    // MARK: Шаблоны списков

    private static func listTemplate(title: String, systemImage: String) -> CPListTemplate {
        let t = CPListTemplate(title: title, sections: [])
        t.tabImage = UIImage(systemName: systemImage) ?? UIImage()
        t.emptyViewSubtitleVariants = [String(localized: "Loading…")]
        return t
    }

    /// Заполняет шаблон результатом запроса; ошибка и пустой ответ дают понятную подпись вместо пустого экрана.
    private func load(_ template: CPListTemplate, followsLibrary: Bool = true, items: @escaping (SubsonicClient) async throws -> [CPListItem]) {
        template.updateSections([])
        guard let client = model.client else {
            template.emptyViewSubtitleVariants = [String(localized: "Sign in on iPhone")]
            return
        }
        template.emptyViewSubtitleVariants = [String(localized: "Loading…")]
        let key = model.contentKey
        Task { [weak template, model] in
            // Пока шёл запрос, сервер или медиатеку могли сменить: опоздавший ответ не должен затереть новый список.
            var stale: Bool { model.client !== client || (followsLibrary && model.contentKey != key) }
            do {
                let result = try await items(client)
                guard !stale else { return }
                template?.updateSections([CPListSection(items: result)])
                if result.isEmpty { template?.emptyViewSubtitleVariants = [String(localized: "Nothing here yet")] }
            } catch {
                guard !stale else { return }
                template?.emptyViewSubtitleVariants = [String(localized: "Couldn't load")]
            }
        }
    }

    func push(title: String, items: @escaping (SubsonicClient) async throws -> [CPListItem]) {
        let t = CPListTemplate(title: title, sections: [])
        interface.pushTemplate(t, animated: true, completion: Self.ignoreFailure)
        load(t, followsLibrary: false, items: items)      // открытый альбом от выбора медиатеки не зависит
    }

    // MARK: Элементы

    /// Строка медиатеки, за которой список альбомов.
    private func albumList(_ title: String, icon: String, type: String) -> CPListItem {
        let item = CPListItem(text: title, detailText: nil, image: Self.tile(icon, .gray, size: CPListItem.maximumImageSize))
        item.accessoryType = .disclosureIndicator
        item.handler = { [weak self] _, done in
            guard let self else { return done() }
            push(title: title) { [self] c in
                try await c.albumList(type: type, size: limit, musicFolderId: model.selectedLibraryID).map(albumItem)
            }
            done()
        }
        return item
    }

    private func albumItem(_ a: Album) -> CPListItem {
        let item = CPListItem(text: a.name, detailText: a.artist)
        item.accessoryType = .disclosureIndicator
        setCover(a.coverArt, on: item)
        item.handler = { [weak self] _, done in
            self?.push(title: a.name) { c in
                let songs = try await c.album(id: a.id).songs
                return self?.songItems(Array(songs.prefix(CPListTemplate.maximumItemCount)), all: songs) ?? []
            }
            done()
        }
        return item
    }

    private func playlistItem(_ p: Playlist) -> CPListItem {
        let item = CPListItem(text: p.name, detailText: p.songCount.map { String(localized: "\($0) songs") })
        item.accessoryType = .disclosureIndicator
        setCover(p.coverArt, on: item)
        item.handler = { [weak self] _, done in
            self?.push(title: p.name) { c in
                let songs = try await c.playlist(id: p.id).songs
                return self?.songItems(Array(songs.prefix(CPListTemplate.maximumItemCount)), all: songs) ?? []
            }
            done()
        }
        return item
    }

    private func artistItem(_ a: Artist) -> CPListItem {
        let item = CPListItem(text: a.name, detailText: a.albumCount.map { String(localized: "\($0) albums") })
        item.accessoryType = .disclosureIndicator
        setCover(a.coverArt, on: item)
        item.handler = { [weak self] _, done in
            self?.push(title: a.name) { c in
                try await c.artist(id: a.id).albums.map { self?.albumItem($0) }.compactMap { $0 }
            }
            done()
        }
        return item
    }

    /// Песни: нажатие запускает список как очередь-поток — `all` целиком, начиная с нажатой.
    /// `endless` — подборка главной: когда она кончится, музыка продолжится автоподборкой, как на телефоне.
    func songItems(_ shown: [Song], all: [Song], endless: Bool = false) -> [CPListItem] {
        shown.enumerated().map { index, song in
            let item = CPListItem(text: song.title, detailText: song.displayArtist)
            item.isExplicitContent = false
            setCover(song.coverArt, on: item)
            item.handler = { [weak self] _, done in
                self?.play(all, at: index, endless: endless)
                done()
            }
            return item
        }
    }

    func play(_ songs: [Song], at index: Int, endless: Bool) {
        if endless { model.player?.play(songs, startAt: index, continuation: { [] }) } else { model.player?.play(songs, startAt: index) }
        showNowPlaying()
    }

    func setCover(_ id: String?, on item: CPListItem) {
        guard let id else { return }
        let size = CPListItem.maximumImageSize
        let pixels = Int(max(size.width, size.height) * 2)
        Task { [weak item, model] in
            guard let image = await model.coverImage(id, pixels: pixels) else { return }
            item?.setImage(image)
        }
    }

    // MARK: Сейчас играет

    func showNowPlaying() {
        let now = CPNowPlayingTemplate.shared
        if interface.topTemplate !== now { interface.pushTemplate(now, animated: true, completion: Self.ignoreFailure) }
    }

    /// Следим за плеером (`@Observable`) и обновляем кнопки «Сейчас играет» при смене трека, повтора, перемешивания и избранного.
    private func trackPlayer() {
        guard observing else { return }
        withObservationTracking {
            _ = model.player?.current
            _ = model.player?.shuffleOn
            _ = model.player?.repeatMode
            _ = model.player?.favoriteIDs
        } onChange: { [weak self] in
            Task { @MainActor in
                guard let self, self.observing else { return }
                self.refreshNowPlayingButtons()
                self.trackPlayer()
            }
        }
    }

    private func refreshNowPlayingButtons() {
        let player = model.player
        let shuffle = CPNowPlayingShuffleButton { [weak player] _ in player?.toggleShuffle() }
        let repeatButton = CPNowPlayingRepeatButton { [weak player] _ in player?.cycleRepeat() }
        let isFav = player?.current.map { player?.isFavorite($0) ?? false } ?? false
        let heart = UIImage(systemName: isFav ? "heart.fill" : "heart") ?? UIImage()
        let favorite = CPNowPlayingImageButton(image: heart) { [weak player] _ in
            guard let player, let song = player.current else { return }
            Task { await player.toggleFavorite(song) }
        }
        CPNowPlayingTemplate.shared.updateNowPlayingButtons([shuffle, repeatButton, favorite])
    }

    // MARK: CPNowPlayingTemplateObserver

    /// Кнопка «Далее» (очередь): текущий трек всегда первый, затем предстоящие.
    nonisolated func nowPlayingTemplateUpNextButtonTapped(_ nowPlayingTemplate: CPNowPlayingTemplate) {
        Task { @MainActor [weak self] in
            guard let self, let player = model.player else { return }
            let queue = Array(player.queue.prefix(CPListTemplate.maximumItemCount))
            let items = queue.enumerated().map { index, song -> CPListItem in
                let item = CPListItem(text: song.title, detailText: song.displayArtist)
                item.isPlaying = index == 0
                setCover(song.coverArt, on: item)
                item.handler = { [weak self] _, done in
                    if index > 0 { player.jump(toUpcoming: index - 1) }
                    self?.interface.popTemplate(animated: true, completion: Self.ignoreFailure)
                    done()
                }
                return item
            }
            let t = CPListTemplate(title: String(localized: "Up Next"), sections: [CPListSection(items: items)])
            t.emptyViewSubtitleVariants = [String(localized: "Nothing here yet")]
            interface.pushTemplate(t, animated: true, completion: Self.ignoreFailure)
        }
    }
}
