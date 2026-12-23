import CoreImage.CIFilterBuiltins
import SwiftUI
import PoisqCore

/// Чем собираются поделиться.
struct SendTarget: Identifiable {
    let id = UUID()
    let kind: ShareKind
    let itemID: String
    let title: String
    let subtitle: String?
    let coverID: String?
    private(set) var song: Song?

    init(_ song: Song) { self.song = song; kind = .track; itemID = song.id; title = song.title; subtitle = song.displayArtist; coverID = song.coverArt }
    init(_ album: Album) { kind = .album; itemID = album.id; title = album.name; subtitle = album.artist; coverID = album.coverArt }
    init(_ playlist: Playlist) { kind = .playlist; itemID = playlist.id; title = playlist.name; subtitle = nil; coverID = playlist.coverArt }
}

/// Пункт «Поделиться…», один на все случаи: где администратор разрешил обмен, открывает лист с приглашением,
/// иначе у песни остаётся системное окно, а у альбома и плейлиста пункта нет.
struct ShareMenuItem: View {
    let target: () -> SendTarget
    @Environment(AppModel.self) private var model

    var body: some View {
        if model.canSendMusic {
            Button("Share…", systemImage: "square.and.arrow.up") { model.sendTarget = target() }
        } else if let song = target().song {
            Button("Share…", systemImage: "square.and.arrow.up") { Task { await model.share(song) } }
        }
    }
}

enum SharingText {
    static func describe(_ error: any Error, host: String) -> String {
        guard let error = error as? SharingError else { return SignInError.describe(error, host: host) }
        return switch error {
        case .disabled: String(localized: "Sending music is turned off for you on this server")
        case .noAddress: String(localized: "The server has no external address. The administrator sets it in poisq Studio → Settings")
        case .unreachable: String(localized: "The server doesn't answer at its external address, so the recipient couldn't download anything. The administrator can check it in poisq Studio")
        case .downloadsForbidden: String(localized: "Navidrome doesn't allow you to download music, so you can't send it either")
        case .notFound: String(localized: "This music is no longer available")
        case .tooLarge: String(localized: "Too much for one time: up to 500 songs and 50 GB")
        case .tooMany: String(localized: "Too many open shares. Close the ones you no longer need")
        case .taken: String(localized: "This has already been decided")
        case .rateLimited: String(localized: "Too many attempts. Try again later")
        case .receiveDisabled: String(localized: "Receiving music is turned off on this server. The administrator turns it on in poisq Studio")
        case .invite: String(localized: "This isn't a poisq invitation, or it was copied only in part")
        case .own: String(localized: "This invitation was created on your own server")
        case .peer: String(localized: "The sender's server isn't answering. Try again later")
        case .changed: String(localized: "The list has changed. Open the invitation again")
        case .noSpace: String(localized: "There isn't enough free space on the server")
        case .notAdmin: String(localized: "Only an administrator can do this")
        case .unavailable, .badRequest, .unsupported: String(localized: "The server couldn't do this. Try again later")
        }
    }

    static func size(_ bytes: Int64) -> String { ByteCountFormatter.string(fromByteCount: bytes, countStyle: .file) }

    static func summary(count: Int, size: Int64) -> String { [String(localized: "\(count) songs"), self.size(size)].joined(separator: " · ") }
}

/// Приглашение: QR, если получатель рядом, или сообщение. Раздача создаётся только по нажатию, `share` возвращает её номер.
private struct InvitationSection: View {
    let title: String
    let share: () async throws -> String
    @Environment(AppModel.self) private var model
    @AppStorage("shareInvitationHours") private var hours = 24
    @State private var shown: Shown?
    @State private var busy = false
    @State private var error: String?

    private enum Shown: Identifiable {
        case qr(share: String, ShareInvitation)
        case message(ShareItems)
        var id: String {
            switch self {
            case .qr(_, let invitation): invitation.invite
            case .message(let items): items.id.uuidString
            }
        }
    }

    var body: some View {
        Section {
            Button("Show QR Code", systemImage: "qrcode") {
                run { channel in
                    let id = try await share()
                    shown = .qr(share: id, try await channel.shareQR(id))
                }
            }
            // Лист и вопрос — на самой кнопке: у секции они достались бы каждой её строке и не открылись бы.
            .sheet(item: $shown, onDismiss: { Task { await model.loadShares() } }) { shown in
                switch shown {
                case .qr(let share, let invitation): ShareQRView(share: share, invitation: invitation)
                case .message(let message): ActivityView(items: message.items).presentationDetents([.medium, .large])
                }
            }
            .alert("Couldn't complete the action", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } }), presenting: error) { _ in
                Button("OK", role: .cancel) {}
            } message: { Text($0) }
        } footer: {
            Text("If the recipient is nearby. The code works once, for 10 minutes, and whoever scans it gets access right away.")
        }
        .disabled(busy)
        Section {
            Picker("Valid For", selection: $hours) {
                Text("1 hour").tag(1)
                Text("24 hours").tag(24)
                Text("7 days").tag(168)
            }
            Button("Send Invitation…", systemImage: "message") {
                run { channel in
                    let invitation = try await channel.shareInvitation(try await share(), hours: hours)
                    shown = .message(ShareItems(items: [String(localized: "Music from poisq: “\(title)”. To get it, paste this invitation in the poisq app: \(invitation.invite)")]))
                }
            }
        } footer: {
            Text("The recipient asks for access, and you allow it in Settings → Music Sharing.")
        }
        .disabled(busy)
    }

    private func run(_ action: @escaping (SecureChannel) async throws -> Void) {
        guard let channel = model.client?.channel else { return }
        busy = true
        Task {
            do { try await action(channel) } catch { self.error = SharingText.describe(error, host: channel.pairing.origin.host() ?? "") }
            busy = false
        }
    }
}

/// «Поделиться»: что уйдёт и как пригласить получателя.
struct SendMusicSheet: View {
    let target: SendTarget
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var created: CreatedShare?
    @State private var link: ShareItems?

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    MediaRow(coverID: target.coverID, title: target.title, subtitle: created.map { SharingText.summary(count: $0.count, size: $0.size) } ?? target.subtitle)
                } footer: {
                    if let created, created.skipped > 0 { Text("Not included, because they are unavailable: \(created.skipped)") }
                }
                InvitationSection(title: target.title) {
                    guard let channel = model.client?.channel else { throw SharingError.unavailable }
                    // Раздача — на одного получателя: занятую или закрытую заменяет новая.
                    if let created, try await channel.shares().contains(where: { $0.id == created.share && $0.isOpen && $0.recipient == nil }) {
                        return created.share
                    }
                    _ = try await channel.sharingStatus()          // обновляет сессию: само создание после обрыва не повторяется
                    let share = try await channel.createShare(target.kind, id: target.itemID)
                    created = share
                    return share.share
                }
                if let song = target.song {
                    Section {
                        Button("Share Title or Link…", systemImage: "link") { Task { link = await model.shareText(for: song) } }
                            .sheet(item: $link) { ActivityView(items: $0.items).presentationDetents([.medium, .large]) }
                    } footer: { Text("Without the file, for any app.") }
                }
                Section {
                } footer: {
                    Text("The recipient will see your server's address. Music already copied can't be taken back.")
                }
            }
            .navigationTitle("Share")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Close", systemImage: "xmark") { dismiss() } } }
        }
        .presentationDetents([.large])
    }
}

/// QR на весь лист. Закрыли — код гаснет. Как только его отсканировали, показываем, кто подключился.
struct ShareQRView: View {
    let share: String
    let invitation: ShareInvitation
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var image: UIImage?

    private var recipient: MusicShare.Grant? { model.shares.first { $0.id == share }?.recipient }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 20) {
                    if let recipient {
                        Image(systemName: "checkmark.circle.fill").font(.system(size: 64)).foregroundStyle(.green)
                            .transition(.scale.combined(with: .opacity))
                        Text("Recipient connected").font(.title2.bold())
                        RecipientEmoji(grant: recipient)
                        Text("The recipient should see the same emoji. If they differ, someone else scanned the code: close the access.")
                            .font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center)
                        CloseShareButton(share: share) { dismiss() }.buttonStyle(.bordered)
                    } else {
                        if let image {
                            Image(uiImage: image).interpolation(.none).resizable().scaledToFit()
                                .frame(maxWidth: 300).padding(16)
                                .background(.white, in: .rect(cornerRadius: 24))       // белое поле и в тёмной теме: иначе камера не прочтёт код
                                .accessibilityLabel("QR code with the invitation")
                        }
                        Text("Scan this code in poisq on the recipient's phone").font(.title3.weight(.semibold)).multilineTextAlignment(.center)
                        Text("Valid until \(invitation.expiresAt, format: .dateTime.hour().minute()). Don't show it to anyone else.")
                            .font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center)
                    }
                }
                .padding()
                .frame(maxWidth: .infinity)
                .animation(.smooth, value: recipient?.id)
            }
            .scrollBounceBehavior(.basedOnSize)
            .navigationTitle("Invitation")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done", systemImage: "checkmark") { dismiss() } } }
        }
        .sensoryFeedback(.success, trigger: recipient?.id) { _, id in id != nil }
        .task { image = Self.render(invitation.invite) }
        .task {
            while !Task.isCancelled {
                if invitation.expiresAt <= .now, recipient == nil { return dismiss() }
                await model.loadShares()
                try? await Task.sleep(for: .seconds(recipient == nil ? 2 : 5))
            }
        }
        .onDisappear {
            guard let channel = model.client?.channel else { return }
            Task { try? await channel.hideShareQR(share) }
        }
    }

    private static func render(_ text: String) -> UIImage? {
        let filter = CIFilter.qrCodeGenerator()
        filter.message = Data(text.utf8)
        filter.correctionLevel = "M"
        guard let output = filter.outputImage, let image = CIContext().createCGImage(output, from: output.extent) else { return nil }
        return UIImage(cgImage: image)
    }
}

/// Эмодзи получателя и имя, которым он назвался.
private struct RecipientEmoji: View {
    let grant: MusicShare.Grant

    var body: some View {
        VStack(spacing: 6) {
            Text(verbatim: grant.emoji).font(.largeTitle)
            if !grant.peer.isEmpty { Text(verbatim: grant.peer).font(.subheadline).foregroundStyle(.secondary).lineLimit(1) }
        }
        .frame(maxWidth: .infinity)
        .accessibilityElement(children: .combine)
    }
}

private struct CloseShareButton: View {
    let share: String
    var onClosed: () -> Void = {}
    @Environment(AppModel.self) private var model
    @State private var confirm = false
    @State private var failed = false

    var body: some View {
        Button("Close Access", role: .destructive) { confirm = true }
            .confirmationDialog("Close access?", isPresented: $confirm, titleVisibility: .visible) {
                Button("Close Access", role: .destructive) {
                    Task {
                        do { try await model.client?.channel?.closeShare(share); await model.loadShares(); onClosed() } catch { failed = true }
                    }
                }
            } message: { Text("The transfer stops right away. Songs already copied stay with the recipient.") }
            .alert("Couldn't complete the action", isPresented: $failed) { Button("OK", role: .cancel) {} }
    }
}

/// «Обмен музыкой» в настройках: ждут решения, открытые и прошлые раздачи.
struct SharingView: View {
    @Environment(AppModel.self) private var model
    @State private var loaded = false
    @State private var failed = false

    var body: some View {
        let waiting = model.shares.filter { $0.mine && !$0.pending.isEmpty }
        let open = model.shares.filter { $0.isOpen && !($0.mine && !$0.pending.isEmpty) }
        let past = model.shares.filter { !$0.isOpen }
        let requests = model.imports.filter { $0.isPending && model.sharing?.admin == true }
        let receiving = model.imports.filter { $0.isActive && !requests.contains($0) }
        List {
            if model.sharing?.receive == true { ReceiveSection() }
            if let notice { Section { Label(notice, systemImage: "exclamationmark.triangle").foregroundStyle(.secondary) } }
            imports("Requests to Add Music", requests, badge: true)
            section("Waiting for You", waiting)
            imports("Receiving", receiving)
            section("Open", open)
            section("Sent Earlier", past)
            imports("Received Earlier", model.imports.filter { !$0.isActive })
        }
        .overlay {
            if !loaded { ProgressView() }
            else if failed && model.shares.isEmpty && model.imports.isEmpty { ContentUnavailableView("Couldn't load", systemImage: "wifi.exclamationmark") }
            else if model.shares.isEmpty && model.imports.isEmpty && notice == nil && model.sharing?.receive != true {
                ContentUnavailableView("Nothing Sent Yet", systemImage: "paperplane", description: Text("Touch and hold a song, album or playlist and choose “Share…”."))
            }
        }
        .navigationTitle("Music Sharing")
        .refreshable { await load() }
        .task {
            while !Task.isCancelled {                    // пока экран открыт, видно ход передачи и новые запросы
                await load()
                try? await Task.sleep(for: .seconds(5))
            }
        }
    }

    private var notice: String? {
        guard let status = model.sharing else { return nil }
        if !status.send { return status.receive ? nil : SharingText.describe(SharingError.disabled, host: "") }
        return switch status.address {
        case "none": SharingText.describe(SharingError.noAddress, host: "")
        case "unreachable": SharingText.describe(SharingError.unreachable, host: "")
        default: nil
        }
    }

    private func load() async {
        let shares = await model.loadShares(), imports = await model.loadImports()
        failed = !shares || !imports
        loaded = true
    }

    @ViewBuilder private func imports(_ title: LocalizedStringKey, _ items: [MusicImport], badge: Bool = false) -> some View {
        if !items.isEmpty {
            Section(title) {
                ForEach(items) { item in
                    NavigationLink { ImportDetailView(id: item.id) } label: { ImportRow(item: item) }
                        .badge(badge ? 1 : 0)
                }
            }
        }
    }

    @ViewBuilder private func section(_ title: LocalizedStringKey, _ shares: [MusicShare]) -> some View {
        if !shares.isEmpty {
            Section(title) {
                ForEach(shares) { share in
                    NavigationLink { ShareDetailView(id: share.id) } label: { ShareRow(share: share) }
                        .badge(share.pending.count)
                }
            }
        }
    }
}

private struct ShareRow: View {
    let share: MusicShare

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            Text(verbatim: share.title).lineLimit(1)
            Text(share.mine ? share.stateText : "\(share.owner) · \(share.stateText)").font(.caption).foregroundStyle(.secondary).lineLimit(1)
            if share.isOpen, share.recipient != nil { ProgressView(value: share.progress) }
        }
    }
}

private extension MusicShare {
    var stateText: String {
        switch state {
        case "done": return String(localized: "Sent")
        case "closed": return String(localized: "Access closed")
        case "expired": return String(localized: "Expired")
        default: break
        }
        if !mine { return String(localized: "Access is open") }       // получателей чужой раздачи сервер не показывает
        if !pending.isEmpty { return String(localized: "Access requested") }
        if recipient != nil { return progress > 0 ? String(localized: "Downloading, \(Int(progress * 100))%") : String(localized: "Allowed, not started yet") }
        if let until = invites?.filter({ $0.expiresAt > .now }).map(\.expiresAt).max() {
            return String(localized: "Invitation valid until \(until.formatted(date: .abbreviated, time: .shortened))")
        }
        return String(localized: "No active invitation")
    }
}

struct ShareDetailView: View {
    let id: String
    @Environment(AppModel.self) private var model
    @State private var deciding = false
    @State private var error: String?

    private var share: MusicShare? { model.shares.first { $0.id == id } }

    var body: some View {
        Form {
            if let share {
                Section {
                    LabeledContent("Contents", value: SharingText.summary(count: share.count, size: share.size))
                    if !share.mine { LabeledContent("User") { Text(verbatim: share.owner) } }
                    LabeledContent("Status", value: share.stateText)
                    if share.isOpen, share.recipient != nil { ProgressView(value: share.progress) }
                }
                if share.pending.count > 1 {
                    Section { Label("Several requests came in: someone else may have seen the invitation. Only one can be allowed.", systemImage: "exclamationmark.triangle") }
                }
                ForEach(share.pending) { request(share, $0) }
                if let recipient = share.recipient {
                    Section("Recipient") { RecipientEmoji(grant: recipient) }
                }
                if share.isOpen, share.mine, share.recipient == nil { InvitationSection(title: share.title) { share.id } }
                if share.isOpen { Section { CloseShareButton(share: share.id) } }
            }
        }
        .overlay { if share == nil { ContentUnavailableView("Not Available", systemImage: "paperplane") } }
        .navigationTitle(Text(verbatim: share?.title ?? ""))
        .navigationBarTitleDisplayMode(.inline)
        .refreshable { await model.loadShares() }
        .task {
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(3))
                await model.loadShares()
            }
        }
        .alert("Couldn't complete the action", isPresented: Binding(get: { error != nil }, set: { if !$0 { error = nil } }), presenting: error) { _ in
            Button("OK", role: .cancel) {}
        } message: { Text($0) }
    }

    private func request(_ share: MusicShare, _ grant: MusicShare.Grant) -> some View {
        Section {
            RecipientEmoji(grant: grant).padding(.vertical, 4).alignmentGuide(.listRowSeparatorLeading) { _ in 0 }
            Button("Allow", systemImage: "checkmark") { decide(share, grant, true) }
            Button("Decline", systemImage: "xmark", role: .destructive) { decide(share, grant, false) }
        } header: { Text("Request") } footer: {
            Text("Ask the recipient which emoji they see, by voice or in a chat you trust. Allow only if all four match.")
        }
        .disabled(deciding)
    }

    private func decide(_ share: MusicShare, _ grant: MusicShare.Grant, _ allow: Bool) {
        guard let channel = model.client?.channel else { return }
        deciding = true
        Task {
            do { try await channel.decideShare(share.id, grant: grant.id, allow: allow) }
            catch { self.error = SharingText.describe(error, host: channel.pairing.origin.host() ?? "") }
            await model.loadShares()
            await model.refreshSharing()
            deciding = false
        }
    }
}
