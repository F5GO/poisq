import SwiftUI
import PoisqCore
import PoisqPlayback

struct PlaylistsView: View {
    @Environment(AppModel.self) private var model
    @State private var playlists: [Playlist] = []
    @State private var loaded = false
    @State private var failed = false
    @State private var creating = false
    @State private var newName = ""
    @State private var actionFailed = false
    @Binding var path: NavigationPath

    var body: some View {
        NavigationStack(path: $path) {
            List {
                ForEach(playlists) { playlist in
                    NavigationLink(value: playlist) {
                        MediaRow(coverID: playlist.coverArt, title: playlist.name, subtitle: subtitle(playlist))
                    }
                    .swipeActions { Button("Delete", systemImage: "trash", role: .destructive) { delete(playlist) } }
                    .contextMenu {
                        let pinned = model.pins.isPinned(playlist: playlist)
                        Button(pinned ? "Unpin from Home" : "Pin to Home", systemImage: pinned ? "pin.slash" : "pin") { model.pins.toggle(playlist: playlist) }
                        Button("Delete Playlist", systemImage: "trash", role: .destructive) { delete(playlist) }
                    }
                }
            }
            .listStyle(.plain)
            .overlay {
                if !loaded { ProgressView() }
                else if failed { LoadFailedView { loaded = false; Task { await load() } } }
                else if playlists.isEmpty { ContentUnavailableView("No Playlists", systemImage: "music.note.list", description: Text("Playlists from your server will appear here.")) }
            }
            .refreshable { await load() }
            .navigationTitle("Playlists")
            .toolbar {
                if !model.offline {
                    ToolbarItem(placement: .topBarTrailing) { Button("New Playlist", systemImage: "plus") { creating = true } }
                }
            }
            .alert("New Playlist", isPresented: $creating) {
                TextField("Name", text: $newName)
                Button("Cancel", role: .cancel) { newName = "" }
                Button("Create") { create() }
            }
            .alert("Couldn't complete the action", isPresented: $actionFailed) { Button("OK", role: .cancel) {} }
            .loadOnce(id: model.contentKey + "|\(model.playlistsVersion)") { await load() }
            .musicDestinations()
        }
    }

    private func subtitle(_ p: Playlist) -> String? {
        p.songCount.map { String(localized: "\($0) songs") }
    }

    private func create() {
        let name = newName.trimmingCharacters(in: .whitespaces)
        newName = ""
        guard !name.isEmpty else { return }
        Task {
            do { _ = try await model.client?.createPlaylist(name: name) } catch { actionFailed = true }
            await load()
        }
    }

    private func delete(_ playlist: Playlist) {
        playlists.removeAll { $0.id == playlist.id }
        Task {
            do { try await model.client?.deletePlaylist(id: playlist.id) } catch { actionFailed = true }
            await load()
        }
    }

    private func load() async {
        do { playlists = try await model.client?.playlists() ?? []; failed = false }
        catch { failed = playlists.isEmpty }
        loaded = true
    }
}

struct PlaylistView: View {
    let playlist: Playlist
    @Environment(AppModel.self) private var model
    @State private var songs: [Song] = []
    @State private var loaded = false
    @State private var name = ""
    @State private var newName = ""
    @State private var renaming = false
    @State private var confirmDelete = false
    @State private var failed = false
    @State private var actionFailed = false
    /// Правки состава уходят на сервер строго по очереди: удаление идёт по номерам строк, и обогнавшая правка убрала бы не те песни.
    @State private var lastEdit: Task<Void, Never>?
    @State private var editGeneration = 0
    @Environment(\.horizontalSizeClass) private var sizeClass
    /// Состав, подтверждённый сервером: к нему возвращаемся, если правка не удалась и перечитать список тоже нельзя.
    @State private var confirmed: [Song] = []
    @Environment(\.dismiss) private var dismiss

    /// Чужие плейлисты сервер не даёт менять.
    private var canEdit: Bool { playlist.owner == nil || playlist.owner == model.activeServer?.username }

    var body: some View {
        List {
            CollectionHeader {
                CoverArtView(id: playlist.coverArt ?? songs.first?.coverArt, size: 220, radius: 16)
                    .shadow(color: .black.opacity(0.18), radius: 18, y: 8)
            } details: {
                Text(name.isEmpty ? playlist.name : name).font(.title2.bold())
                    .multilineTextAlignment(sizeClass == .regular ? .leading : .center)
                if let comment = playlist.comment, !comment.isEmpty { Text(comment).font(.footnote).foregroundStyle(.secondary) }
                HStack(spacing: 12) {
                    // Как на экране альбома. Не Label: в списке он красит значок акцентом, и на кнопке его не видно.
                    Button { model.player?.play(songs) } label: {
                        HStack(spacing: 8) {
                            Image(systemName: "play.fill")
                            Text("Play")
                        }
                        .font(.headline).lineLimit(1).minimumScaleFactor(0.8).frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.glassProminent)
                    Button { model.player?.play(songs, startAt: songs.indices.randomElement() ?? 0, shuffled: true) } label: {
                        Image(systemName: "shuffle").font(.headline)
                    }
                    .buttonStyle(.glass).buttonBorderShape(.circle)
                    .accessibilityLabel("Shuffle")
                    DownloadButton(songs: songs).buttonStyle(.glass).buttonBorderShape(.circle).labelStyle(.iconOnly)
                }
                .controlSize(.large).disabled(songs.isEmpty)
            }
            .listRowSeparator(.hidden).listRowBackground(Color.clear)

            ForEach(Array(songs.enumerated()), id: \.offset) { index, song in
                PlayableSongRow(song: song) { model.player?.play(songs, startAt: index) }
                .songMenu(song)
            }
            .onDelete(perform: canEdit ? { remove($0) } : nil)
            .onMove(perform: canEdit ? { move($0, $1) } : nil)
        }
        .listStyle(.plain)
        .overlay { if !loaded { ProgressView() } }
        .safeAreaInset(edge: .bottom) {
            if failed && songs.isEmpty { LoadFailedView { loaded = false; Task { await load() } }.fixedSize(horizontal: false, vertical: true) }
        }
        .alert("Couldn't complete the action", isPresented: $actionFailed) { Button("OK", role: .cancel) {} }
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            if !canEdit, model.canSendMusic {
                ToolbarItem(placement: .topBarTrailing) { ShareMenuItem { SendTarget(playlist) } }
            }
            if canEdit {
                ToolbarItem(placement: .topBarTrailing) {
                    Menu("More", systemImage: "ellipsis") {
                        ShareMenuItem { SendTarget(playlist) }
                        Button("Rename…", systemImage: "pencil") { newName = name.isEmpty ? playlist.name : name; renaming = true }
                        Button("Delete Playlist", systemImage: "trash", role: .destructive) { confirmDelete = true }
                    }
                }
                ToolbarItem(placement: .topBarTrailing) { EditButton() }
            }
        }
        .alert("Rename Playlist", isPresented: $renaming) {
            TextField("Name", text: $newName)
            Button("Cancel", role: .cancel) {}
            Button("Save") { rename() }
        }
        .confirmationDialog("Delete this playlist?", isPresented: $confirmDelete, titleVisibility: .visible) {
            Button("Delete Playlist", role: .destructive) { deletePlaylist() }
        }
        .task(id: playlist.id) { await load() }
    }

    private func load() async {
        do { songs = try await model.client?.playlist(id: playlist.id).songs ?? []; confirmed = songs; failed = false }
        catch { if Task.isCancelled { return }; failed = true }
        loaded = true
    }

    private func edit(_ change: @escaping () async throws -> Void) {
        let previous = lastEdit
        let generation = editGeneration
        let expected = songs
        lastEdit = Task {
            await previous?.value
            guard generation == editGeneration else { return }       // прошлая правка не удалась, номера строк уже другие
            do { try await change(); confirmed = expected; model.playlistsVersion += 1 }
            catch {
                editGeneration += 1
                actionFailed = true
                songs = confirmed
                await load()                                         // показываем то, что на самом деле на сервере
            }
        }
    }

    private func remove(_ offsets: IndexSet) {
        songs.remove(atOffsets: offsets)
        edit { try await model.client?.removeFromPlaylist(id: playlist.id, indexes: Array(offsets)) }
    }

    private func move(_ source: IndexSet, _ destination: Int) {
        songs.move(fromOffsets: source, toOffset: destination)
        let ids = songs.map(\.id)
        edit { try await model.client?.replacePlaylistSongs(id: playlist.id, songIDs: ids) }
    }

    private func rename() {
        let n = newName.trimmingCharacters(in: .whitespaces)
        guard !n.isEmpty else { return }
        Task {
            do { try await model.client?.renamePlaylist(id: playlist.id, name: n); name = n; model.playlistsVersion += 1 } catch { actionFailed = true }
        }
    }

    private func deletePlaylist() {
        Task {
            do { try await model.client?.deletePlaylist(id: playlist.id); model.playlistsVersion += 1; dismiss() } catch { actionFailed = true }
        }
    }
}
