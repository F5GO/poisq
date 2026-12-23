import SwiftUI
import PoisqCore
import PoisqPlayback

/// Переходы на экраны альбома, исполнителя и плейлиста — одинаковые во всех вкладках.
struct MusicDestinations: ViewModifier {
    func body(content: Content) -> some View {
        content
            .navigationDestination(for: Album.self) { AlbumView(album: $0) }
            .navigationDestination(for: Artist.self) { ArtistView(artist: $0) }
            .navigationDestination(for: Playlist.self) { PlaylistView(playlist: $0) }
    }
}
extension View { func musicDestinations() -> some View { modifier(MusicDestinations()) } }

private enum LibrarySection: Hashable, CaseIterable {
    case downloads, artists, albums, songs, favorites, podcasts, radio
    var title: LocalizedStringKey {
        switch self { case .downloads: "Downloaded"; case .artists: "Artists"; case .albums: "Albums"; case .songs: "Songs"; case .favorites: "Favorites"; case .podcasts: "Podcasts"; case .radio: "Radio" }
    }
    var icon: String {
        switch self { case .downloads: "arrow.down.circle"; case .artists: "music.mic"; case .albums: "square.stack"; case .songs: "music.note"; case .favorites: "heart"; case .podcasts: "mic"; case .radio: "dot.radiowaves.left.and.right" }
    }
}

/// Медиатека: артисты, альбомы, песни, избранное.
struct LibraryView: View {
    @Environment(AppModel.self) private var model
    @Binding var path: NavigationPath
    var body: some View {
        NavigationStack(path: $path) {
            List(LibrarySection.allCases.filter { section in
                if model.offline { return section == .downloads }
                // подкасты и радио — только если сервер их поддерживает
                return section == .podcasts ? model.capabilities.hasPodcasts : section == .radio ? model.capabilities.hasRadio : true
            }, id: \.self) { section in
                NavigationLink(value: section) {
                    Label(section.title, systemImage: section.icon).foregroundStyle(.primary)
                }
            }
            .listStyle(.plain)
            .navigationTitle("Library")
            .navigationDestination(for: LibrarySection.self) { section in
                switch section {
                case .downloads: DownloadedView()
                case .artists: ArtistsListView()
                case .albums: AlbumsListView()
                case .songs: SongsListView()
                case .favorites: FavoritesView()
                case .podcasts: PodcastsView()
                case .radio: RadioView()
                }
            }
            .musicDestinations()
        }
    }
}

/// Список не загрузился: повтор по кнопке.
struct LoadFailedView: View {
    let retry: () -> Void
    var body: some View {
        ContentUnavailableView {
            Label("Couldn't load", systemImage: "wifi.exclamationmark")
        } description: {
            Text("Check the connection to the server.")
        } actions: {
            Button("Try Again", action: retry)
        }
    }
}

private enum ArtistSort: String, CaseIterable, Identifiable {
    case name, albums
    var id: String { rawValue }
    var title: LocalizedStringKey { self == .name ? "Name" : "Most Albums" }
}

private struct ArtistsListView: View {
    @Environment(AppModel.self) private var model
    @AppStorage("artistsSort") private var sortRaw = ArtistSort.name.rawValue
    @State private var artists: [Artist] = []
    @State private var loaded = false
    @State private var failed = false
    private var sort: ArtistSort { ArtistSort(rawValue: sortRaw) ?? .name }

    var body: some View {
        List {
            if sort == .albums {
                ForEach(byAlbums) { artist in
                    NavigationLink(value: artist) { ArtistRow(artist: artist) }
                }
            } else {
                ForEach(grouped, id: \.letter) { group in
                    Section(group.letter) {
                        ForEach(group.artists) { artist in
                            NavigationLink(value: artist) { ArtistRow(artist: artist) }
                        }
                    }
                }
            }
        }
        .listStyle(.plain)
        .overlay {
            if !loaded { ProgressView() }
            else if failed && artists.isEmpty { LoadFailedView { loaded = false; Task { await load() } } }
        }
        .navigationTitle("Artists")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    Picker("Sort By", selection: $sortRaw) { ForEach(ArtistSort.allCases) { Text($0.title).tag($0.rawValue) } }
                } label: { Label("Sort", systemImage: "arrow.up.arrow.down") }
            }
        }
        .loadOnce(id: model.contentKey) { await load() }
    }

    private func load() async {
        let key = model.contentKey
        do {
            let fresh = try await model.client?.artists(musicFolderId: model.selectedLibraryID) ?? []
            guard key == model.contentKey else { return }
            artists = fresh
            failed = false
        } catch {
            guard key == model.contentKey, !Task.isCancelled else { return }
            artists = []
            failed = true
        }
        loaded = true
    }

    private var byAlbums: [Artist] {
        artists.sorted { ($0.albumCount ?? 0, $1.name) > ($1.albumCount ?? 0, $0.name) }
    }

    /// Группы по первой букве; цифры и знаки — в «#».
    private var grouped: [(letter: String, artists: [Artist])] {
        let dict = Dictionary(grouping: artists) { a -> String in
            guard let first = a.name.first(where: { $0.isLetter || $0.isNumber }) else { return "#" }
            return first.isLetter ? String(first).uppercased() : "#"
        }
        return dict.keys.sorted { $0 == "#" ? false : $1 == "#" ? true : $0.localizedCompare($1) == .orderedAscending }
            .map { ($0, dict[$0] ?? []) }
    }
}

/// Порядок альбомов — типы `getAlbumList2` стандартного Subsonic API (сортирует сервер).
private enum AlbumSort: String, CaseIterable, Identifiable {
    case name = "alphabeticalByName", artist = "alphabeticalByArtist", newest, recent, frequent, highest, starred, random
    var id: String { rawValue }
    var title: LocalizedStringKey {
        switch self {
        case .name: "Title"; case .artist: "Artist"; case .newest: "Recently Added"; case .recent: "Recently Played"
        case .frequent: "Most Played"; case .highest: "Top Rated"; case .starred: "Favorites"; case .random: "Random"
        }
    }
}

private struct AlbumsListView: View {
    @AppStorage("albumsSort") private var sortRaw = AlbumSort.name.rawValue
    private var sort: AlbumSort { AlbumSort(rawValue: sortRaw) ?? .name }
    @Environment(AppModel.self) private var model
    @State private var albums: [Album] = []
    @State private var finished = false
    @State private var loading = false
    @State private var failed = false
    /// Номер загрузки: страница прежней сортировки или медиатеки в новый список не попадает.
    @State private var generation = 0
    private let pageSize = 60
    private let columns = [GridItem(.adaptive(minimum: 160), spacing: 14)]

    var body: some View {
        ScrollView {
            LazyVGrid(columns: columns, spacing: 18) {
                ForEach(albums) { album in
                    NavigationLink(value: album) { AlbumCard(album: album).frame(maxWidth: .infinity, alignment: .leading) }.albumMenu(album)
                        .buttonStyle(.plain)
                        .onAppear { if album.id == albums.last?.id { Task { await loadMore() } } }
                }
            }
            .padding(20)
        }
        .overlay {
            if albums.isEmpty && failed { LoadFailedView { Task { await loadMore() } } }
            else if albums.isEmpty && !finished { ProgressView() }
        }
        .navigationTitle("Albums")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    Picker("Sort By", selection: $sortRaw) { ForEach(AlbumSort.allCases) { Text($0.title).tag($0.rawValue) } }
                } label: { Label("Sort", systemImage: "arrow.up.arrow.down") }
            }
        }
        .loadOnce(id: model.contentKey + "|" + sortRaw) {
            albums = []; finished = false; loading = false; generation += 1
            await loadMore()
        }
    }

    private func loadMore() async {
        guard !loading, !finished, let client = model.client else { return }
        loading = true
        failed = false
        let current = generation
        defer { if current == generation { loading = false } }
        do {
            let page = try await client.albumList(type: sort.rawValue, size: pageSize, offset: albums.count,
                                                  musicFolderId: model.selectedLibraryID)
            guard current == generation else { return }
            // В случайном порядке страницы повторяются: один альбом дважды не показываем.
            let known = Set(albums.map(\.id))
            let fresh = page.filter { !known.contains($0.id) }
            albums += fresh
            finished = page.count < pageSize || fresh.isEmpty
        } catch {
            if current == generation, !Task.isCancelled { failed = true }      // сбой сети — не конец списка
        }
    }
}

/// Порядок песен. Сервер отдаёт их постранично без сортировки, поэтому остальные порядки считаем на устройстве по всей медиатеке.
private enum SongSort: String, CaseIterable, Identifiable {
    case server, title, artist, album, year, rating, duration
    var id: String { rawValue }
    var title: LocalizedStringKey {
        switch self {
        case .server: "As on Server"; case .title: "Title"; case .artist: "Artist"; case .album: "Album"
        case .year: "Year"; case .rating: "Rating"; case .duration: "Duration"
        }
    }
    func sorted(_ list: [Song], rating: (Song) -> Int) -> [Song] {
        func cmp(_ a: String?, _ b: String?) -> Bool { (a ?? "").localizedStandardCompare(b ?? "") == .orderedAscending }
        switch self {
        case .server: return list
        case .title: return list.sorted { cmp($0.title, $1.title) }
        case .artist: return list.sorted { $0.artist == $1.artist ? cmp($0.title, $1.title) : cmp($0.artist, $1.artist) }
        case .album: return list.sorted { $0.album == $1.album ? ($0.track ?? 0) < ($1.track ?? 0) : cmp($0.album, $1.album) }
        case .year: return list.sorted { ($0.year ?? 0) > ($1.year ?? 0) }
        case .rating: return list.sorted { rating($0) > rating($1) }
        case .duration: return list.sorted { ($0.duration ?? 0) > ($1.duration ?? 0) }
        }
    }
}

private enum SongFilter: String, CaseIterable, Identifiable {
    case all, favorites, downloaded
    var id: String { rawValue }
    var title: LocalizedStringKey { switch self { case .all: "All Songs"; case .favorites: "Favorites"; case .downloaded: "Downloaded" } }
}

private struct SongsListView: View {
    @Environment(AppModel.self) private var model
    @AppStorage("songsSort") private var sortRaw = SongSort.server.rawValue
    @State private var filter: SongFilter = .all
    @State private var genre: String?
    @State private var songs: [Song] = []
    @State private var finished = false
    @State private var loading = false
    @State private var failed = false
    @State private var generation = 0
    private var sort: SongSort { SongSort(rawValue: sortRaw) ?? .server }
    /// Для сортировки и фильтров нужна вся медиатека — подгружаем её целиком крупными страницами.
    private var needsAll: Bool { sort != .server || filter != .all || genre != nil }
    private var pageSize: Int { needsAll ? 500 : 100 }

    private var shown: [Song] {
        var list = songs
        if let genre { list = list.filter { $0.genre == genre } }
        switch filter {
        case .all: break
        case .favorites: list = list.filter { model.player?.isFavorite($0) ?? ($0.starred != nil) }
        case .downloaded: list = list.filter { model.isDownloaded($0) }
        }
        return sort.sorted(list) { model.player?.rating(of: $0) ?? $0.userRating ?? 0 }
    }

    private var genres: [String] { Array(Set(songs.compactMap(\.genre).filter { !$0.isEmpty })).sorted { $0.localizedStandardCompare($1) == .orderedAscending } }

    var body: some View {
        let list = shown
        List {
            ForEach(Array(list.enumerated()), id: \.element.id) { index, song in
                PlayableSongRow(song: song) { model.player?.play(list, startAt: index) }
                .songMenu(song)
                .onAppear { if !needsAll, index >= list.count - 10 { Task { await loadMore() } } }
            }
            if !songs.isEmpty && failed { Button("Try Again") { Task { await retry() } }.frame(maxWidth: .infinity).listRowSeparator(.hidden) }
            else if needsAll && !finished { ProgressView().frame(maxWidth: .infinity).listRowSeparator(.hidden) }
        }
        .listStyle(.plain)
        .overlay {
            if songs.isEmpty && failed { LoadFailedView { Task { await retry() } } }
            else if songs.isEmpty && !finished { ProgressView() }
            else if list.isEmpty && finished { ContentUnavailableView("No Songs", systemImage: "music.note") }
        }
        .navigationTitle("Songs")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .primaryAction) {
                Menu {
                    Picker("Sort By", selection: $sortRaw) { ForEach(SongSort.allCases) { Text($0.title).tag($0.rawValue) } }
                    Picker("Show", selection: $filter) { ForEach(SongFilter.allCases) { Text($0.title).tag($0) } }
                    if !genres.isEmpty {
                        Picker("Genre", selection: $genre) {
                            Text("All Genres").tag(String?.none)
                            ForEach(genres, id: \.self) { Text($0).tag(String?.some($0)) }
                        }
                    }
                } label: {
                    Label("Sort", systemImage: needsAll ? "line.3.horizontal.decrease.circle.fill" : "line.3.horizontal.decrease.circle")
                }
            }
        }
        .loadOnce(id: model.contentKey) {
            songs = []; finished = false; loading = false; generation += 1
            await loadMore()
        }
        .task(id: "\(needsAll)|\(model.contentKey)") { await loadAll() }
    }

    /// Догружает всю медиатеку, пока это нужно выбранному порядку или фильтру. Сбой сети останавливает: повтор — по кнопке.
    private func loadAll() async {
        while needsAll, !finished, !failed, !Task.isCancelled {
            await loadMore()
            if loading { try? await Task.sleep(for: .milliseconds(100)) }
        }
    }

    private func retry() async {
        await loadMore()
        await loadAll()
    }

    private func loadMore() async {
        guard !loading, !finished, let client = model.client else { return }
        loading = true
        failed = false
        let current = generation
        let count = pageSize
        defer { if current == generation { loading = false } }
        do {
            let page = try await client.allSongs(offset: songs.count, count: count, musicFolderId: model.selectedLibraryID)
            guard current == generation else { return }
            songs += page
            finished = page.count < count
        } catch {
            if current == generation, !Task.isCancelled { failed = true }
        }
    }
}

private struct FavoritesView: View {
    @Environment(AppModel.self) private var model
    @State private var results = SearchResults()
    @State private var loaded = false
    @State private var failed = false

    private var favoriteSongs: [Song] {
        guard let player = model.player else { return results.songs }
        return results.songs.filter(player.isFavorite)
    }

    private var isEmpty: Bool { results.artists.isEmpty && results.albums.isEmpty && favoriteSongs.isEmpty }

    var body: some View {
        List {
            if !results.artists.isEmpty {
                Section("Artists") { ForEach(results.artists) { a in NavigationLink(value: a) { ArtistRow(artist: a) } } }
            }
            if !results.albums.isEmpty {
                Section("Albums") {
                    ForEach(results.albums) { a in NavigationLink(value: a) { MediaRow(coverID: a.coverArt, title: a.name, subtitle: a.artist) }.albumMenu(a) }
                }
            }
            if !favoriteSongs.isEmpty {
                Section("Songs") {
                    ForEach(Array(favoriteSongs.enumerated()), id: \.element.id) { i, s in
                        PlayableSongRow(song: s) { model.player?.play(favoriteSongs, startAt: i) }
                            .songMenu(s)
                    }
                }
            }
        }
        .listStyle(.plain)
        .overlay {
            if !loaded { ProgressView() }
            else if failed && isEmpty { LoadFailedView { loaded = false; Task { await load() } } }
            else if isEmpty { ContentUnavailableView("No Favorites", systemImage: "heart", description: Text("Tap the heart in the player to add songs here.")) }
        }
        .navigationTitle("Favorites")
        .navigationBarTitleDisplayMode(.inline)
        .task(id: model.contentKey) { results = SearchResults(); await load() }
    }

    private func load() async {
        do {
            guard let fresh = try await model.client?.starred(musicFolderId: model.selectedLibraryID) else { return }
            guard !Task.isCancelled else { return }
            results = fresh
            failed = false
            // Только после удачного ответа: пустой список при ошибке погасил бы все сердечки.
            model.player?.synchronizeFavorites(fresh.songs)
        } catch {
            guard !Task.isCancelled else { return }
            failed = true
        }
        loaded = true
    }
}
