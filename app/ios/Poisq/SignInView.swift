import SwiftUI
import PoisqCore

struct SignInView: View {
    /// Показан поверх приложения («Add Server») — тогда есть кнопка закрытия.
    let isSheet: Bool
    /// Сразу открыть сканер QR.
    var startsWithScanner = false
    @Environment(AppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    @State private var serverName = ""
    @State private var address = ""
    @State private var username = ""
    @State private var password = ""
    @State private var alternates: [String] = []
    @State private var headers: [HeaderRow] = []
    @State private var showAdvanced = false
    @State private var isWorking = false
    @State private var errorText: String?
    @FocusState private var focus: Field?
    private enum Field { case name, address, username, password }

    // Защищённый режим: включается сканированием QR poisq, вход разрешён только по подтверждённому каналу.
    @State private var secure: SecureSetup?
    @State private var showScanner = false
    @State private var keyChangeCode: String?
    /// Хосты, чей QR сканировали в этой форме: обычный вход на них не отправляется даже после правки адреса.
    @State private var scannedHosts: Set<String> = []
    /// Сервер наш, с Secure Transport: предлагаем QR до отправки пароля. Относится к введённому адресу.
    @State private var qrOffer: SignInError?
    /// Идёт вопрос серверу, нужен ли ключ.
    @State private var probe: Task<Void, Never>?
    /// Адрес, о котором сервер уже спрашивали.
    @State private var probed = ""
    /// Карточка с ключом: пока он не отсканирован.
    private var offer: SignInError? { secure == nil ? qrOffer : nil }
    /// Обычный вход сервер не примет: пароль до ключа не спрашиваем.
    private var needsKey: Bool { offer?.needsKey ?? false }
    private struct SecureSetup {
        let profileID: UUID                    // под этим ID канал хранит токен устройства в Keychain
        let pairing: SecureServerPairing
        let channel: SecureChannel
        let address: String
        var state: State = .checking
        enum State: Equatable { case checking, verified, failed(String) }
    }

    private var canSubmit: Bool {
        guard !username.isEmpty, !password.isEmpty, !isWorking else { return false }
        if let secure { return secure.state == .verified }
        return !address.isEmpty
    }

    var body: some View {
        ScrollView {
            VStack(spacing: 28) {
                header
                // Два блока вплотную выглядят одним; карточка ключа раздвигает их, не пересоздавая поля: фокус и клавиатура остаются.
                VStack(spacing: 0) {
                    VStack(spacing: 0) {
                        field("Name", systemImage: "tag") {
                            TextField("Name (optional)", text: $serverName)
                                .focused($focus, equals: .name).submitLabel(.next)
                        }
                        Divider().padding(.leading, 52)
                        field("Server address", systemImage: "server.rack") {
                            TextField("Server address", text: $address, prompt: Text("music.example.com"))
                                .textContentType(.URL).keyboardType(.URL)
                                .focused($focus, equals: .address).submitLabel(.next)
                            if probe != nil { ProgressView() } else if offer != nil { Image(systemName: "lock.fill").foregroundStyle(.secondary).accessibilityHidden(true) }
                        }
                    }
                    .background(.background.secondary, in: .rect(cornerRadii: .init(topLeading: 20, bottomLeading: offer == nil ? 0 : 20, bottomTrailing: offer == nil ? 0 : 20, topTrailing: 20)))

                    if let offer { secureOffer(offer).padding(.vertical, 16) }

                    VStack(spacing: 0) {
                        // Уже введённое имя оставляем: ключ может требоваться только этому аккаунту.
                        if !needsKey || !username.isEmpty {
                            if offer == nil { Divider().padding(.leading, 52) }
                            field("Username", systemImage: "person") {
                                TextField("Username", text: $username)
                                    .textContentType(.username)
                                    .focused($focus, equals: .username).submitLabel(.next)
                            }
                        }
                        if !needsKey {
                            Divider().padding(.leading, 52)
                            field("Password", systemImage: "key") {
                                SecureField("Password", text: $password)
                                    .textContentType(.password)
                                    .focused($focus, equals: .password).submitLabel(.go)
                            }
                        }
                    }
                    .background(.background.secondary, in: .rect(cornerRadii: .init(topLeading: offer == nil ? 0 : 20, bottomLeading: 20, bottomTrailing: 20, topTrailing: offer == nil ? 0 : 20)))
                }
                .textInputAutocapitalization(.never).autocorrectionDisabled()

                // Свои HTTP-заголовки и запасные адреса — для серверов за Cloudflare Access, Authelia, VPN.
                Button { showAdvanced = true } label: {
                    let n = headers.dictionary.count + alternates.filter { !$0.isEmpty }.count
                    Label(n == 0 ? String(localized: "Advanced") : String(localized: "Advanced (\(n))"), systemImage: "slider.horizontal.3")
                        .frame(maxWidth: .infinity, minHeight: 24)
                }
                .buttonStyle(.glass)
                .controlSize(.large)

                if let secure { secureStatus(secure) }

                if let errorText {
                    Label(errorText, systemImage: "exclamationmark.triangle.fill")
                        .font(.footnote).foregroundStyle(.red)
                        .transition(.opacity.combined(with: .move(edge: .top)))
                }

                if offer == nil {
                    Button { submit() } label: { submitLabel("Sign In") }
                        .buttonStyle(.glassProminent).controlSize(.large).disabled(!canSubmit)
                } else if !needsKey {
                    Button(role: .destructive) { submit(allowPlain: true) } label: { submitLabel("Sign In Without Encryption") }
                        .buttonStyle(.glass).controlSize(.large).disabled(!canSubmit)
                }
            }
            .padding(.horizontal, 20)
            .padding(.top, 60)
            .frame(maxWidth: 520).frame(maxWidth: .infinity)      // на широком экране форма — колонкой по центру
        }
        .scrollDismissesKeyboard(.interactively)
        .sheet(isPresented: $showAdvanced) {
            NavigationStack {
                Form {
                    Section {
                        Button("Scan poisq QR", systemImage: "qrcode.viewfinder") {
                            showAdvanced = false
                            showScanner = true
                        }
                    } footer: {
                        Text("Encrypts everything between the app and poisq Studio. The QR code is shown in poisq Studio → Settings → Secure Transport.")
                    }
                    if secure == nil { ServerAdvancedFields(alternates: $alternates, headers: $headers) }
                }
                    .navigationTitle("Advanced")
                    .navigationBarTitleDisplayMode(.inline)
                    .toolbar { ToolbarItem(placement: .confirmationAction) { Button("Done", systemImage: "checkmark") { showAdvanced = false } } }
                    .textInputAutocapitalization(.never).autocorrectionDisabled()
            }
            .presentationDetents([.large])
        }
        .sheet(isPresented: $showScanner) { SecureQRScannerSheet(onCode: accept) }
        .confirmationDialog("The key of this server has changed", isPresented: Binding(get: { keyChangeCode != nil }, set: { if !$0 { keyChangeCode = nil } }),
                            titleVisibility: .visible) {
            Button("Use the New Key", role: .destructive) {
                if let code = keyChangeCode, let pairing = SecureServerPairing(code: code) { startSecure(pairing) }
                keyChangeCode = nil
            }
            Button("Cancel", role: .cancel) { keyChangeCode = nil }
        } message: {
            Text("The QR code has a different key than the saved server. This may mean someone is impersonating it. Continue only if you reset Secure Transport in poisq Studio yourself.")
        }
        .onAppear { if startsWithScanner { showScanner = true } }
        .background { PaletteBackdrop() }
        .overlay(alignment: .topTrailing) {
            if isSheet {
                Button("Close", systemImage: "xmark") { dismiss() }
                    .labelStyle(.iconOnly).buttonStyle(.glass).buttonBorderShape(.circle).padding()
            }
        }
        .onSubmit {
            switch focus {
            case .name: focus = .address
            case .address: focus = .username
            case .username: focus = .password
            default: submit()
            }
        }
        .animation(.smooth, value: errorText)
        .sensoryFeedback(.error, trigger: errorText) { _, new in new != nil }
        .animation(.smooth, value: offer?.errorDescription)
        // Спрашиваем сервер, когда человек закончил с полем: по недописанному адресу запрос ушёл бы на чужой сервер.
        .onChange(of: focus) { old, _ in
            if old == .address { askServer() }
            // Ответ нашего сервера может зависеть от аккаунта.
            if old == .username, !username.isEmpty, offer != nil { askServer(again: true) }
        }
        .onChange(of: showAdvanced) { if !showAdvanced { askServer(again: true) } }
        .onDisappear { probe?.cancel() }
        .onChange(of: address) {
            errorText = nil
            probe?.cancel(); probe = nil; qrOffer = nil; probed = ""
            // Ручная правка адреса выводит форму из защищённого режима: новый адрес не закреплён QR.
            if let s = secure, address != s.address { secure = nil }
        }
        .onChange(of: username) {
            errorText = nil
            // Имя стёрли: отказ этому аккаунту больше не в счёт, иначе поле исчезло бы насовсем.
            if username.isEmpty, needsKey { askServer(again: true) }
        }
        .onChange(of: password) { errorText = nil }
    }

    private func submitLabel(_ title: LocalizedStringKey) -> some View {
        Group {
            if isWorking { ProgressView() } else { Text(title).fontWeight(.semibold) }
        }
        .frame(maxWidth: .infinity, minHeight: 28)
    }

    /// Ключ сервера: появляется под адресом, как только сервер ответил, что умеет или требует защищённый вход.
    private func secureOffer(_ offer: SignInError) -> some View {
        VStack(alignment: .leading, spacing: 12) {
            Label(offer.needsKey ? "Server key required" : "Encrypted sign-in is available", systemImage: "lock.fill").font(.headline)
            Text(offer.localizedDescription).font(.subheadline).foregroundStyle(.secondary)
            if case .secureRequired = offer {} else {
                Text("The QR code is in poisq Studio → Settings → Secure Transport.").font(.subheadline).foregroundStyle(.secondary)
            }
            Button { focus = nil; showScanner = true } label: {
                Label("Scan poisq QR", systemImage: "qrcode.viewfinder").fontWeight(.semibold).frame(maxWidth: .infinity, minHeight: 28)
            }
            .buttonStyle(.glassProminent).controlSize(.large)
            // Системная кнопка вставки: читает буфер без отдельного вопроса, подпись у неё своя.
            PasteButton(payloadType: String.self) { strings in
                guard let code = strings.first else { return }
                Task { @MainActor in accept(code) }
            }
            .buttonBorderShape(.capsule).frame(maxWidth: .infinity)
        }
        .padding(16)
        .background(.tint.opacity(0.12), in: .rect(cornerRadius: 20))
        .transition(.opacity)
    }

    private var header: some View {
        VStack(spacing: 12) {
            Image(systemName: "music.note.house.fill")
                .font(.system(size: 56)).foregroundStyle(.tint).symbolRenderingMode(.hierarchical)
            Text("poisq").font(.largeTitle.bold())
        }
    }

    @ViewBuilder private func secureStatus(_ s: SecureSetup) -> some View {
        switch s.state {
        case .checking:
            HStack(spacing: 8) {
                ProgressView()
                Text("Checking the secure connection…").font(.footnote).foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity)
        case .verified:
            SecureKeyBadge(pairing: s.pairing, verified: true)
                .transition(.opacity.combined(with: .scale(scale: 0.96)))
        case .failed(let message):
            VStack(spacing: 8) {
                Label(message, systemImage: "lock.trianglebadge.exclamationmark.fill")
                    .font(.footnote)
                    .foregroundStyle(.red)
                    .multilineTextAlignment(.center)
                Button("Try Again") { verify() }.font(.footnote.weight(.semibold))
            }
            .frame(maxWidth: .infinity)
        }
    }

    /// Текст из сканера или буфера. Некорректный или чужой код оставляет форму без изменений.
    private func accept(_ code: String) {
        guard let pairing = SecureServerPairing(code: code) else {
            errorText = String(localized: "This is not a poisq QR code")
            return
        }
        if let known = model.secureProfile(forHost: pairing.origin.host()), known.secure?.pairing?.rootPublicKey != pairing.rootPublicKey {
            keyChangeCode = code                 // ключ известного сервера сменился — только после явного подтверждения
            return
        }
        startSecure(pairing)
    }

    /// Спрашивает сервер, нужен ли ключ. `again` — адрес тот же, но изменилось то, от чего зависит ответ (имя, заголовки).
    private func askServer(again: Bool = false) {
        let asked = address.trimmingCharacters(in: .whitespaces)
        guard !asked.isEmpty, secure == nil, !isWorking, again || asked != probed else { return }
        probe?.cancel()
        probed = asked
        probe = Task {
            let found = await model.secureOffer(address: asked, username: username, headers: headers.dictionary)
            guard !Task.isCancelled else { return }
            probe = nil
            // Карточка раздвинула форму, а с обязательным ключом поля входа и вовсе уйдут: убираем клавиатуру, если имя ещё не набирают.
            if let found, found.needsKey || username.isEmpty, qrOffer == nil { focus = nil }
            qrOffer = found
        }
    }

    private func startSecure(_ pairing: SecureServerPairing) {
        let id = UUID()
        let channel = SecureChannel(pairing: pairing, credentials: SecureCredentialKeychain(profileID: id))
        var host = pairing.origin.host() ?? ""
        scannedHosts.insert(ServerURL.canonicalHost(host))
        if let port = pairing.origin.port { host += ":\(port)" }
        secure = SecureSetup(profileID: id, pairing: pairing, channel: channel, address: host)
        address = host
        errorText = nil
        verify()
    }

    /// Контрольный обмен без учётных данных: подтверждает ключ установки и канал именно этого профиля.
    private func verify() {
        guard let s = secure else { return }
        secure?.state = .checking
        Task {
            do {
                try await s.channel.verify()
                if secure?.channel === s.channel { secure?.state = .verified }
            } catch {
                if secure?.channel === s.channel {
                    secure?.state = .failed(SignInError.describe(error, host: s.pairing.origin.host() ?? ""))
                }
            }
        }
    }

    private func field<C: View>(_ title: LocalizedStringKey, systemImage: String, @ViewBuilder content: () -> C) -> some View {
        HStack(spacing: 12) {
            Image(systemName: systemImage).foregroundStyle(.secondary).frame(width: 28)
            content()
        }
        .padding(.horizontal, 16).frame(minHeight: 52)
        .accessibilityElement(children: .contain).accessibilityLabel(title)
    }

    private func submit(allowPlain: Bool = false) {
        // Обработчик сам проверяет условия: отправка с клавиатуры идёт мимо disabled-кнопки.
        guard canSubmit else { return }
        focus = nil
        // Сервер предложил ключ: без шифрования — только отдельной кнопкой.
        if offer != nil, !allowPlain { return }
        probe?.cancel(); probe = nil
        isWorking = true
        if let s = secure {
            Task {
                defer { isWorking = false }
                do {
                    try await model.signInSecure(profileID: s.profileID, name: serverName, channel: s.channel, username: username, password: password)
                    if isSheet { dismiss() }
                } catch SignInError.secure(.handshakeFailed, _) {
                    verify()                     // сессия истекла или потерялась — сначала снова подтверждаем канал
                } catch {
                    errorText = error.localizedDescription
                }
            }
            return
        }
        Task {
            defer { isWorking = false }
            do {
                guard !ServerURL.candidates(from: address).contains(where: { scannedHosts.contains(ServerURL.canonicalHost($0.host() ?? "")) })
                else { throw SignInError.secureAddress }
                try await model.signIn(name: serverName, address: address, username: username, password: password,
                                       headers: headers.dictionary, alternates: alternates, allowPlain: allowPlain); if isSheet { dismiss() } }
            catch {
                if let e = error as? SignInError, e.offersQR { qrOffer = e } else { errorText = error.localizedDescription }
            }
        }
    }
}
