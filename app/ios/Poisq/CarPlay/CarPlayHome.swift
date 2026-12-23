import CarPlay
import SwiftUI
import PoisqCore
import PoisqPlayback

/// Блок «Главной» в CarPlay — те же подборки, что на главной телефона.
enum HomeBlock: Equatable {
    /// Первые треки строками: название и исполнителя видно с одного взгляда.
    case tracks(HomeItem, [Song])
    /// Обложки в ряд: нажатие сразу играет, нажатие на заголовок открывает список.
    case covers(HomeItem, [Song])
    case sources([HomeQuickAction])
    case stations([HomeStation])
    case upNext(Song)
    /// Без связи — загруженное на устройство.
    case downloaded([Song])
}

/// «Главная» в CarPlay: порядок и видимость блоков — из настройки главной на телефоне. Любое нажатие включает музыку;
/// альбомы сюда не попадают, они во вкладке «Медиатека».
extension CarPlayController {
    /// Перерисовывает «Главную», когда меняется то, из чего она собрана: подборки, история, текущий трек, связь.
    func trackHome() {
        guard observing else { return }
        withObservationTracking {
            showHome()
        } onChange: { [weak self] in
            Task { @MainActor in self?.trackHome() }
        }
    }

    func reloadHome() {
        Task { [model] in await model.reloadHome() }
    }

    private func showHome() {
        guard model.client != nil else {
            shownHome = nil
            home.updateSections([])
            home.emptyViewSubtitleVariants = [String(localized: "Sign in on iPhone")]
            return
        }
        let blocks = homeBlocks()
        guard blocks != shownHome else { return }
        shownHome = blocks
        home.updateSections(Array(blocks.map(section).prefix(CPListTemplate.maximumSectionCount)))
        home.emptyViewSubtitleVariants = [String(localized: "Nothing here yet")]
    }

    // MARK: Состав

    private func homeBlocks() -> [HomeBlock] {
        let known: [HomeItem] = [.quickPicks, .quickActions, .upNext, .stations, .recentSongs, .newSongs, .rediscover]
        let visible = model.homeLayout.visible.filter(known.contains)
        // На телефоне скрыто всё трековое — в машине остаётся чем включить музыку.
        var blocks = (visible.isEmpty ? [.quickPicks, .quickActions, .stations] : visible).compactMap(homeBlock)
        if model.offline, !model.downloadedSongs.isEmpty { blocks.append(.downloaded(Array(model.downloadedSongs.prefix(limit)))) }
        return blocks
    }

    private func homeBlock(_ item: HomeItem) -> HomeBlock? {
        switch item {
        case .quickActions:
            let actions = homeSources
            return actions.isEmpty ? nil : .sources(actions)
        case .upNext:
            return model.player?.current.map(HomeBlock.upNext)
        case .stations:
            guard !model.offline else { return nil }
            // «Поток» и «Новое» уже есть среди источников — второй раз в машине не повторяем.
            let sources = model.homeLayout.visible.contains(.quickActions) ? homeSources : []
            let list = model.homeStations.filter { station in
                switch station {
                case .myFlow: !sources.contains(.flow)
                case .newest: !sources.contains(.newest)
                default: true
                }
            }
            return list.isEmpty ? nil : .stations(list)
        case .quickPicks, .recentSongs, .newSongs, .rediscover:
            guard !model.offline else { return nil }
            let songs = model.homeSongs(for: item)
            guard !songs.isEmpty else { return nil }
            return item == .quickPicks ? .tracks(item, songs) : .covers(item, songs)
        default:
            return nil
        }
    }

    private var homeSources: [HomeQuickAction] {
        model.homeLayout.visibleQuickActions.filter {
            switch $0 {
            case .flow, .newest: !model.offline
            case .shuffleAll: !model.offline || !model.downloadedSongs.isEmpty
            case .favoriteSongs: !model.homeFavoriteSongs.isEmpty
            case .downloads: !model.downloadedSongs.isEmpty
            case .randomAlbum: false                    // открывает альбом, а не включает музыку
            }
        }
    }

    // MARK: Вид

    private func section(_ block: HomeBlock) -> CPListSection {
        switch block {
        case .tracks(let item, let songs):
            let all = CPButton(image: UIImage(systemName: "chevron.right") ?? UIImage()) { [weak self] _ in self?.openTracks(item, songs) }
            return CPListSection(items: songItems(Array(songs.prefix(3)), all: songs, endless: true), header: title(item),
                                 headerSubtitle: String(localized: "Similar to what you play"), headerImage: nil,
                                 headerButton: all, sectionIndexTitle: nil)
        case .covers(let item, let songs):
            let shown = Array(songs.prefix(CPMaximumNumberOfGridImages))
            let elements = shown.map { song in
                let element = CPListImageRowItemRowElement(image: Self.tile("music.note", .gray), title: song.title, subtitle: song.displayArtist)
                setHomeCover(song.coverArt, on: element)
                return element
            }
            let row = CPListImageRowItem(text: title(item), elements: elements, allowsMultipleLines: false)
            row.handler = { [weak self] _, done in self?.openTracks(item, songs); done() }
            row.listImageRowHandler = { [weak self] _, index, done in
                if songs.indices.contains(index) { self?.play(songs, at: index, endless: true) }
                done()
            }
            return CPListSection(items: [row])
        case .sources(let actions):
            return tiles(nil, compact: true, actions.map { (Self.title($0), Self.icon($0), Self.tint($0)) }) { [weak self] in await self?.start(actions[$0]) ?? true }
        case .stations(let stations):
            return tiles(String(localized: "Stations"), stations.map { ($0.title, $0.icon, $0.tint) }) { [weak self] in
                await self?.startStation(stations[$0]) ?? true
            }
        case .upNext(let song):
            let item = CPListItem(text: String(localized: "Continue"),
                                  detailText: [song.title, song.displayArtist].compactMap(\.self).joined(separator: " — "))
            setCover(song.coverArt, on: item)
            item.handler = { [weak self] _, done in
                if let player = self?.model.player, !player.isPlaying { player.resume() }
                self?.showNowPlaying()
                done()
            }
            return CPListSection(items: [item])
        case .downloaded(let songs):
            return CPListSection(items: songItems(songs, all: songs), header: String(localized: "Downloaded"), sectionIndexTitle: nil)
        }
    }

    /// Ряд плиток-кнопок. Пока музыка собирается, CarPlay сам показывает ожидание: `done` вызываем в конце.
    private func tiles(_ header: String?, compact: Bool = false, _ items: [(title: String, icon: String, tint: Color)],
                       run: @escaping @MainActor (Int) async -> Bool) -> CPListSection {
        let shown = items.prefix(CPMaximumNumberOfGridImages)
        // Название — заголовком раздела: у текста самого ряда CarPlay рисует стрелку, а открывать тут нечего.
        let row = if compact {
            // Низкие кнопки: значок и подпись рядом. Высоту задаёт CarPlay.
            CPListImageRowItem(text: nil, condensedElements: shown.map {
                CPListImageRowItemCondensedElement(image: Self.tile($0.icon, $0.tint, size: CPListImageRowItemCondensedElement.maximumImageSize),
                                                   imageShape: .roundedRectangle, title: $0.title, subtitle: nil, accessorySymbolName: nil)
            }, allowsMultipleLines: true)
        } else {
            CPListImageRowItem(text: nil, elements: shown.map {
                CPListImageRowItemRowElement(image: Self.tile($0.icon, $0.tint), title: $0.title, subtitle: nil)
            }, allowsMultipleLines: false)
        }
        row.listImageRowHandler = { [weak self] _, index, done in
            Task { @MainActor in
                if shown.indices.contains(index) {
                    if await run(index) { self?.showNowPlaying() } else { self?.showFailure() }
                }
                done()
            }
        }
        return CPListSection(items: [row], header: header, sectionIndexTitle: nil)
    }

    private func openTracks(_ item: HomeItem, _ songs: [Song]) {
        push(title: title(item)) { [weak self] _ in
            guard let self else { return [] }
            return songItems(Array(songs.prefix(limit)), all: songs, endless: true)
        }
    }

    private func showFailure() {
        let ok = CPAlertAction(title: String(localized: "OK"), style: .cancel) { [weak self] _ in
            self?.interface.dismissTemplate(animated: true, completion: Self.ignoreFailure)
        }
        interface.presentTemplate(CPAlertTemplate(titleVariants: [String(localized: "Couldn't load")], actions: [ok]),
                                  animated: true, completion: Self.ignoreFailure)
    }

    // MARK: Запуск

    private func start(_ action: HomeQuickAction) async -> Bool {
        switch action {
        case .flow: await startStation(.myFlow)
        case .newest: await startStation(.newest)
        case .shuffleAll: await model.shuffleLibrary()
        case .favoriteSongs: model.playFavorites()
        case .downloads: model.playDownloads()
        case .randomAlbum: false
        }
    }

    private func startStation(_ station: HomeStation) async -> Bool {
        let started = await HomeStarter.start(station, app: model, favorites: model.homeFavoriteSongs,
                                              prepared: model.home.stationLists[station.id])
        if started { model.home.consume(station) }
        return started
    }

    // MARK: Подписи и картинки

    /// Шаблоны CarPlay принимают строки, а у блоков главной — ключи для SwiftUI.
    private func title(_ item: HomeItem) -> String {
        switch item {
        case .recentSongs: String(localized: "Recent Tracks")
        case .newSongs: String(localized: "New in Library")
        case .rediscover: String(localized: "Haven't Heard in a While")
        default: String(localized: "Quick Picks")
        }
    }

    private static func title(_ action: HomeQuickAction) -> String {
        switch action {
        case .flow: String(localized: "Play")
        case .shuffleAll: String(localized: "Shuffle Library")
        case .favoriteSongs: String(localized: "Loved")
        case .downloads: String(localized: "Downloaded")
        case .newest: String(localized: "New")
        case .randomAlbum: String(localized: "Random Album")
        }
    }

    /// «Поток» в машине — просто «Слушать»: по знаку бесконечности не понять, что он включает музыку.
    private static func icon(_ action: HomeQuickAction) -> String {
        action == .flow ? "play.fill" : action.icon
    }

    private static func tint(_ action: HomeQuickAction) -> Color {
        switch action {
        case .flow: .indigo
        case .shuffleAll: .blue
        case .favoriteSongs: .red
        case .downloads: .green
        case .newest, .randomAlbum: .pink
        }
    }

    /// Плитка: белый значок на системном цвете.
    static func tile(_ icon: String, _ tint: Color, size: CGSize = CPListImageRowItemRowElement.maximumImageSize) -> UIImage {
        let color = UIColor(tint)
        return UIGraphicsImageRenderer(size: size).image { context in
            color.setFill()
            context.fill(CGRect(origin: .zero, size: size))
            let config = UIImage.SymbolConfiguration(pointSize: size.height * 0.38, weight: .semibold)
            guard let symbol = UIImage(systemName: icon, withConfiguration: config)?.withTintColor(.white, renderingMode: .alwaysOriginal) else { return }
            symbol.draw(at: CGPoint(x: (size.width - symbol.size.width) / 2, y: (size.height - symbol.size.height) / 2))
        }
    }

    private func setHomeCover(_ id: String?, on element: CPListImageRowItemRowElement) {
        guard let id else { return }
        if let image = homeCovers.object(forKey: id as NSString) { element.image = image; return }
        let size = CPListImageRowItemRowElement.maximumImageSize
        let pixels = Int(max(size.width, size.height) * 2)
        Task { [weak element, model, homeCovers] in
            guard let image = await model.coverImage(id, pixels: pixels) else { return }
            homeCovers.setObject(image, forKey: id as NSString)
            element?.image = image
        }
    }
}
