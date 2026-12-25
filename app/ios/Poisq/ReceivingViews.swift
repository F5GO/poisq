import LocalAuthentication
import SwiftUI
import PoisqCore

/// Приглашение, с которым открыли лист.
struct ReceivedInvitation: Identifiable {
    let id = UUID()
    let text: String
}

/// Ссылки приложения и листы обмена. Лист и полный экран плеера одновременно система не покажет, поэтому плеер закрываем.
struct MusicSharingPresenter: ViewModifier {
    @Binding var showPlayer: Bool
    @Environment(AppModel.self) private var model

    func body(content: Content) -> some View {
        content
            .onOpenURL { url in         // poisq://share#… — приглашение, остальное (poisq://album/…) — виджеты
                if let invitation = MusicInvitation.find(in: url.absoluteString) {
                    model.receivedInvitation = ReceivedInvitation(text: invitation)
                } else {
                    SystemIntegration.shared.open(url)
                }
            }
            .onChange(of: model.sendTarget?.id) { _, id in if id != nil { showPlayer = false } }
            .onChange(of: model.receivedInvitation?.id) { _, id in if id != nil { showPlayer = false } }
            .sheet(item: item(\.sendTarget)) { SendMusicSheet(target: $0) }
            .sheet(item: item(\.receivedInvitation)) { ReceiveMusicSheet(invitation: $0) }
    }

    private func item<T>(_ path: ReferenceWritableKeyPath<AppModel, T?>) -> Binding<T?> {
        Binding(get: { showPlayer ? nil : model[keyPath: path] }, set: { if !showPlayer { model[keyPath: path] = $0 } })
    }
}

/// «Получить музыку»: вставить приглашение или отсканировать QR.
struct ReceiveSection: View {
    @Environment(AppModel.self) private var model
    @State private var scanning = false
    @State private var wrong = false

    var body: some View {
        Section {
            Button("Scan QR Code", systemImage: "qrcode.viewfinder") { scanning = true }
                .sheet(isPresented: $scanning) {
                    SecureQRScannerSheet(title: "Scan Invitation", pasteHint: "Copy the invitation and paste it here.", prefix: MusicInvitation.prefix, onCode: open)
                }
            HStack {
                Label("Paste Invitation", systemImage: "doc.on.clipboard")
                Spacer()
                PasteButton(payloadType: String.self) { values in open(values.first ?? "") }.labelStyle(.titleOnly).buttonBorderShape(.capsule)
            }
            .alert("Couldn't open the invitation", isPresented: $wrong) { Button("OK", role: .cancel) {} } message: { Text(SharingText.describe(SharingError.invite, host: "")) }
        } header: { Text("Get Music") } footer: {
            Text("Copy the whole message with the invitation, then tap Paste.")
        }
    }

    private func open(_ text: String) {
        guard let invitation = MusicInvitation.find(in: text) else { wrong = true; return }
        Task {
            try? await Task.sleep(for: .milliseconds(scanning ? 600 : 0))          // сканер должен закрыться: два листа сразу система не покажет
            model.receivedInvitation = ReceivedInvitation(text: invitation)
        }
    }
}

/// Чужую просьбу разрешает владелец телефона, а не тот, кто взял его в руки. Свой приём администратор не подтверждает. Без кода на телефоне проверять нечем.
@MainActor private func confirmOwner() async -> Bool {
    let context = LAContext()
    guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else { return true }
    return (try? await context.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: String(localized: "Confirm adding music from another server"))) ?? false
}

/// Чужая раздача: что внутри, от кого, и согласие.
struct ReceiveMusicSheet: View {
    let invitation: ReceivedInvitation
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var offer: MusicOffer?
    @State private var library: Int64?
    @State private var failure: String?
    @State private var error: String?
    @State private var busy = false
    @State private var created: String?

    var body: some View {
        NavigationStack {
            Group {
                if let created {
                    ImportDetailView(id: created)
                } else if let offer {
                    form(offer)
                } else if let failure {
                    ContentUnavailableView {
                        Label("Couldn't open the invitation", systemImage: "envelope.badge.shield.half.filled")
                    } description: { Text(failure) } actions: {
                        Button("Try Again") { self.failure = nil; Task { await load() } }
                    }
                } else {
                    ProgressView("Contacting the sender's server…")
                }
            }
            .navigationTitle("Get Music")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close", systemImage: "xmark") { dismiss() } } }
        }
        .presentationDetents([.large])
        .task { await load() }
        .alert("Couldn't complete the action", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } }), presenting: error) { _ in
            Button("OK", role: .cancel) {}
        } message: { Text($0) }
    }

    private func form(_ offer: MusicOffer) -> some View {
        Form {
            Section {
                VStack(alignment: .leading, spacing: 4) {
                    Text(verbatim: offer.title).font(.title3.weight(.semibold)).lineLimit(3)
                    Text(verbatim: SharingText.summary(count: offer.count, size: offer.size)).font(.subheadline).foregroundStyle(.secondary)
                }
                LabeledContent("From") { Text(verbatim: offer.owner) }
                if offer.have > 0 { LabeledContent("Already in your library", value: "\(offer.have)") }
            } footer: { ServerHistory(known: offer.known, changed: offer.changed) }
            if let libraries = offer.libraries, !libraries.isEmpty {
                ImportLibraryPicker(libraries: libraries, selection: $library, visible: nil)
            }
            Section {
                Button(offer.admin ? "Add to Library" : "Ask to Add", systemImage: "square.and.arrow.down") { request(offer) }
                    .disabled(busy || offer.admin && library == nil)
            } footer: {
                if offer.admin {
                    Text("The files come from another server. poisq checks them, but add music only from people you trust. The sender will see your server's IP address.")
                } else {
                    Text("An administrator of your server decides whether to add this music.")
                }
            }
            SongList(songs: offer.items)
        }
    }

    private func load() async {
        guard offer == nil, created == nil else { return }
        guard let channel = model.client?.channel else {
            failure = String(localized: "Music is received only over a secure connection. Connect to your server with the QR code from poisq Studio")
            return
        }
        do {
            let offer = try await channel.previewMusic(invitation.text)
            if let libraries = offer.libraries, libraries.count == 1 { library = libraries[0].id }
            self.offer = offer
        } catch is CancellationError {
        } catch SharingError.notFound {
            failure = String(localized: "The invitation has expired, was already used, or the sender closed the access")
        } catch { failure = SharingText.describe(error, host: channel.pairing.origin.host() ?? "") }
    }

    private func request(_ offer: MusicOffer) {
        guard let channel = model.client?.channel else { return }
        busy = true
        Task {
            defer { busy = false }
            do {
                let id = try await channel.requestMusic(invitation.text, digest: offer.digest, library: offer.admin ? library : nil)
                await model.loadImports()
                created = id
            } catch SharingError.changed {
                self.offer = nil
                failure = SharingText.describe(SharingError.changed, host: "")
            } catch { self.error = SharingText.describe(error, host: channel.pairing.origin.host() ?? "") }
        }
    }
}

/// Знаком ли сервер отправителя.
private struct ServerHistory: View {
    let known: Int
    let changed: Bool

    var body: some View {
        if changed {
            Label("This server has a different key than last time. It may have been reinstalled, or someone is posing as it. Check with the sender.", systemImage: "exclamationmark.triangle.fill")
                .foregroundStyle(.red)
        } else if known > 0 {
            Text("You have received music from this server before: \(known)")
        } else {
            Text("First time receiving music from this server.")
        }
    }
}

private struct ImportLibraryPicker: View {
    let libraries: [MusicLibrary]
    @Binding var selection: Int64?
    /// Что видит просивший; nil — не проверяем.
    let visible: [Int64]?

    var body: some View {
        Section {
            if libraries.count > 1 {
                Picker("Add To", selection: $selection) {
                    Text("Choose").tag(Int64?.none)
                    ForEach(libraries) { Text(verbatim: $0.name).tag(Optional($0.id)) }
                }
            }
            if let library = libraries.first(where: { $0.id == selection }) {
                LabeledContent("Free Space", value: SharingText.size(library.free))
            }
        } footer: {
            if let selection, let visible, !visible.contains(selection) {
                Text("The user who asked can't see this library: they won't get this music.")
            } else {
                Text("Everyone with access to this library will see the music.")
            }
        }
    }
}

private struct SongList: View {
    let songs: [OfferedSong]
    /// Треки, которые уже есть в библиотеке, по номерам: такие строки запускают воспроизведение.
    var library: [String: Song] = [:]
    @Environment(AppModel.self) private var model

    var body: some View {
        Section("Songs") {
            ForEach(Array(songs.enumerated()), id: \.offset) { index, song in
                if let own = own(song) {
                    Button { play(from: index) } label: {
                        MediaRow(coverID: own.coverArt, title: own.title, subtitle: own.displayArtist, highlighted: model.player?.current?.id == own.id)
                    }
                    .buttonStyle(.plain)
                } else {
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(verbatim: song.title).lineLimit(1)
                            Text(verbatim: song.artist).font(.caption).foregroundStyle(.secondary).lineLimit(1)
                        }
                        Spacer()
                        if song.have == true {
                            Image(systemName: "checkmark.circle").foregroundStyle(.secondary).accessibilityLabel("Already in your library")
                        }
                    }
                }
            }
        }
    }

    private func own(_ song: OfferedSong) -> Song? { song.id.flatMap { library[$0] } }

    /// В очередь идёт весь список: после выбранного трека играют следующие.
    private func play(from index: Int) {
        model.player?.play(songs.compactMap(own), startAt: songs[..<index].compactMap(own).count)
    }
}

struct ImportRow: View {
    let item: MusicImport

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(verbatim: item.title).lineLimit(1)
            Text(item.mine ? item.stateText : "\(item.user) · \(item.stateText)").font(.caption).foregroundStyle(.secondary).lineLimit(1)
            if item.isDownloading { ProgressView(value: item.progress) }
        }
    }
}

private extension MusicImport {
    var stateText: String {
        switch state {
        case "pending": return String(localized: "Waiting for the administrator")
        case "accepted":
            switch note {
            case "space": return String(localized: "Paused: not enough free space on the server")
            case "offline", "identity": return String(localized: "Paused: the sender's server isn't answering")
            case "write": return String(localized: "Paused: poisq can't write to the music folder")
            case "retry": return String(localized: "Paused, will try again")
            default: break
            }
            return isDownloading ? String(localized: "Downloading, \(Int(progress * 100))%") : String(localized: "Contacting the sender's server…")
        case "publishing": return note.isEmpty ? String(localized: "Adding to the library") : String(localized: "Paused: poisq can't write to the music folder")
        case "indexing": return String(localized: "Waiting for Navidrome to find the songs")
        case "done": return String(localized: "Added")
        case "declined": return String(localized: "The administrator declined")
        case "cancelled": return String(localized: "Stopped")
        default:
            return switch note {
            case "closed": String(localized: "The sender closed the access, or it expired")
            case "files": String(localized: "None of the songs could be received")
            case "approver": String(localized: "Stopped: whoever allowed it is no longer an administrator")
            case "identity": String(localized: "Stopped: another server is answering at the sender's address")
            default: String(localized: "Expired")
            }
        }
    }

    var resultText: String? {
        guard state == "done" else { return nil }
        let notes = [
            skipped > 0 ? String(localized: "Couldn't be received: \(skipped)") : nil,
            note == "scan" ? String(localized: "Navidrome hasn't found all the songs yet. They will appear after its next scan.") : nil,
            note == "playlist" ? String(localized: "The songs were added, but the playlist wasn't created.") : nil
        ].compactMap { $0 }
        return notes.isEmpty ? nil : notes.joined(separator: "\n")
    }
}

/// Один приём: ход, эмодзи для отправителя и решение администратора.
struct ImportDetailView: View {
    let id: String
    @Environment(AppModel.self) private var model
    @State private var songs: [OfferedSong] = []
    @State private var added: [String: Song] = [:]
    @State private var library: Int64?
    @State private var busy = false
    @State private var stopping = false
    @State private var error: String?

    private var item: MusicImport? { model.imports.first { $0.id == id } }
    private var libraries: [MusicLibrary] { model.importLibraries }

    var body: some View {
        Form {
            if let item {
                Section {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(verbatim: item.title).font(.title3.weight(.semibold)).lineLimit(3)
                        Text(verbatim: SharingText.summary(count: item.count, size: item.size)).font(.subheadline).foregroundStyle(.secondary)
                    }
                    LabeledContent("Status") { Text(item.stateText).multilineTextAlignment(.trailing) }
                    if item.isDownloading { ProgressView(value: item.progress) }
                    LabeledContent("From") { Text(verbatim: item.owner) }
                    if !item.mine { LabeledContent("Asked by") { Text(verbatim: item.user) } }
                    if item.have > 0 { LabeledContent("Already in your library", value: "\(item.have)") }
                } footer: { if let text = item.resultText { Text(text) } }
                if item.canCancel, item.mine {          // разрешения отправителя нет, но сверить эмодзи можно: ему показаны такие же
                    Section {
                        Text(verbatim: item.emoji).font(.largeTitle).frame(maxWidth: .infinity)
                    } header: { Text("Your Emoji") } footer: {
                        Text("The sender should see the same emoji.")
                    }
                }
                if item.isPending, model.sharing?.admin == true { decision(item) }
                if item.isActive, item.state == "accepted" || item.isPending {
                    Section { Text("You can close the app: the server continues on its own.").foregroundStyle(.secondary) }
                }
                if item.canCancel, item.mine || !item.isPending { stop(item) }
                if !songs.isEmpty { SongList(songs: songs, library: added) }
            }
        }
        .overlay { if item == nil { ContentUnavailableView("Not Available", systemImage: "square.and.arrow.down") } }
        .navigationTitle("Get Music")
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await model.loadImports(); await loadSongs() }
        .sensoryFeedback(.success, trigger: item?.state) { _, state in state == "done" }
        .task(id: item?.state == "done") { await loadSongs() }          // номера треков появляются, когда их нашёл Navidrome
        .task {
            while !Task.isCancelled {
                await model.loadImports()
                if libraries.count == 1 { library = libraries[0].id }
                if let item, !item.isActive { return }
                try? await Task.sleep(for: .seconds(3))
            }
        }
        .alert("Couldn't complete the action", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } }), presenting: error) { _ in
            Button("OK", role: .cancel) {}
        } message: { Text($0) }
    }

    private func loadSongs() async {
        guard let client = model.client, let channel = client.channel, let list = try? await channel.musicImportSongs(id) else { return }
        songs = list
        added = await client.songs(ids: list.compactMap(\.id))
    }

    @ViewBuilder private func decision(_ item: MusicImport) -> some View {
        ImportLibraryPicker(libraries: libraries, selection: $library, visible: item.visible)
        Section {
            Button("Add to Library", systemImage: "checkmark") {
                run { channel in
                    guard await confirmOwner() else { return }
                    try await channel.decideMusicImport(item, allow: true, library: library)
                }
            }
            .disabled(library == nil)
            Button("Decline", systemImage: "xmark", role: .destructive) { run { try await $0.decideMusicImport(item, allow: false) } }
        } header: { Text("Your Decision") } footer: { ServerHistory(known: item.known, changed: item.changed) }
        .disabled(busy)
    }

    private func stop(_ item: MusicImport) -> some View {
        Section {
            Button("Stop Receiving", role: .destructive) { stopping = true }
                .confirmationDialog("Stop receiving?", isPresented: $stopping, titleVisibility: .visible) {
                    Button("Stop Receiving", role: .destructive) { run { try await $0.cancelMusicImport(item.id) } }
                } message: { Text("What has been downloaded will be deleted. To get the music again, you will need a new invitation.") }
        }
        .disabled(busy)
    }

    private func run(_ action: @escaping (SecureChannel) async throws -> Void) {
        guard let channel = model.client?.channel else { return }
        busy = true
        Task {
            do { try await action(channel) } catch { self.error = SharingText.describe(error, host: channel.pairing.origin.host() ?? "") }
            await model.loadImports()
            await model.refreshSharing()
            busy = false
        }
    }
}
