import Network
import SwiftUI

enum Pref {
    static let calls = "pulse_calls_on", background = "pulse_calls_bg", lowBattery = "pulse_calls_low"
    static let hideIP = "pulse_hide_ip", who = "pulse_calls_who", calm = "pulse_calm", lock = "pulse_lock"
    static let letters = "pulse_letters", preview = "pulse_note_text"
    static let tap = "pulse_tap", loads = "pulse_loads", lockAfter = "pulse_lock_after"
    static let unseen = "pulse_hide_seen", cover = "pulse_cover", dense = "pulse_dense", corners = "pulse_corners"
    static let strangers = "pulse_strangers", adds = "pulse_adds", thrift = "pulse_thrift"

    static func register() {
        // Waiting for calls in the background costs battery, so only the person can switch it on
        UserDefaults.standard.register(defaults: usual)
        monitor.start(queue: .global(qos: .utility))
    }
    static let usual: [String: Any] = [calls: true, background: false, lowBattery: true, hideIP: false, who: "chats", calm: false, lock: false, letters: "16", preview: true, tap: "❤️", loads: "always", lockAfter: "0", corners: "20", strangers: "chats", adds: "all"]
    /// These belong to an account, the rest to the phone
    private static let personal: Set<String> = [calls, who, unseen, strangers, adds]
    static var own: UserDefaults { Slot.defaults(Slot.current) }
    private static let monitor = NWPathMonitor()
    /// When files load by themselves: always, wifi, never
    static var loadsNow: Bool {
        switch UserDefaults.standard.string(forKey: loads) {
        case "never": return false
        case "wifi": return !monitor.currentPath.isExpensive
        default: return true
        }
    }
    static var lockMinutes: Double { Double(UserDefaults.standard.string(forKey: lockAfter) ?? "") ?? 0 }
    static func on(_ key: String, _ slot: String = Slot.current) -> Bool { (personal.contains(key) ? Slot.defaults(slot) : .standard).bool(forKey: key) }
    static var isCalm: Bool { on(calm) || UIAccessibility.isReduceMotionEnabled }
}

struct SettingsView: View {
    @EnvironmentObject var mesh: MeshManager
    @EnvironmentObject var auth: AuthManager
    @ObservedObject private var net = Net.shared
    @AppStorage(Pref.calls, store: Pref.own) private var calls = true
    @AppStorage(Pref.background) private var background = false
    @AppStorage(Pref.lowBattery) private var lowBattery = true
    @AppStorage(Pref.hideIP) private var hideIP = false
    @AppStorage(Pref.thrift) private var thrift = false
    @State private var changing: AccountSheet.What?
    @AppStorage(Pref.who, store: Pref.own) private var who = "chats"
    @AppStorage(Pref.calm) private var calm = false
    @AppStorage(Pref.lock) private var lock = false
    @AppStorage("pulse_theme") private var theme = "system"
    @AppStorage(Pref.letters) private var letters = "16"
    @AppStorage(Pref.preview) private var preview = true
    @AppStorage(Pref.strangers, store: Pref.own) private var strangers = "chats"
    @AppStorage(Pref.adds, store: Pref.own) private var adds = "all"
    @AppStorage(Pref.unseen, store: Pref.own) private var unseen = false
    @AppStorage(Pref.cover) private var cover = false
    @AppStorage(Pref.dense) private var dense = false
    @AppStorage(Pref.corners) private var corners = "20"
    @AppStorage(Pref.tap) private var tap = "❤️"
    @AppStorage(Pref.loads) private var loads = "always"
    @AppStorage(Pref.lockAfter) private var lockAfter = "0"
    @State private var confirmExit = false
    @State private var confirmRestore = false
    @State private var warnBackground = false
    @State private var deleting = false
    @State private var walls = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                Text("Настройки").font(.largeTitle.weight(.semibold)).foregroundColor(.ink).padding(.leading, 6)
                if auth.isAuthenticated {
                    section("Звонки")
                    CardGroup {
                        NavigationLink { CallsPage() } label: { LinkRow("Список звонков", "clock.arrow.circlepath") }
                        SwitchRow("Принимать звонки", "phone", $calls, film: "call")
                        if calls {
                            SwitchRow("Ждать звонки в фоне", "moon.zzz", Binding(get: { background }, set: { if $0 { warnBackground = true } else { background = false; CallKeeper.shared.refresh() } }), background ? "Включено. Тратит батарею" : "Выключено")
                            if background { SwitchRow("Выключать при низком заряде", "battery.25", $lowBattery, "Когда останется меньше 20%") }
                            SwitchRow("Скрывать мой IP", "eye.slash", $hideIP, "Звонок пойдёт через сервер Pulse", film: "eye", struck: true)
                            SwitchRow("Экономить трафик", "antenna.radiowaves.left.and.right", $thrift, "Видео в групповом звонке меньше и проще")
                            ChoiceRow("Кто может звонить", "person.2", $who, [("all", "Все"), ("chats", "Мои чаты"), ("nobody", "Никто")])
                        }
                    }
                    section("Сеть")
                    CardGroup {
                        NavigationLink { ProxyView() } label: { LinkRow("Прокси", "shield", net.active.map { "\($0.kind.title), \($0.host)" } ?? "Выключен") }
                    }
                }
                section("Вид")
                CardGroup {
                    ChoiceRow("Тема", "circle.lefthalf.filled", $theme, [("system", "Системная"), ("light", "Светлая"), ("dark", "Тёмная")])
                    ChoiceRow("Размер текста", "textformat.size", $letters, [("14", "Мелкий"), ("16", "Обычный"), ("18", "Крупный"), ("21", "Очень крупный")])
                    ChoiceRow("Углы сообщений", "app", $corners, [("12", "Прямее"), ("16", "Мягкие"), ("20", "Круглые")])
                    Button { walls = true } label: { LinkRow("Фон чатов", "photo.on.rectangle") }
                    SwitchRow("Плотный список чатов", "list.dash", $dense)
                    SwitchRow("Меньше движения", "wind", $calm, "Анимации почти выключатся")
                }
                section("Уведомления")
                CardGroup {
                    SwitchRow("Звук", "bell", $mesh.soundEnabled, film: "bell")
                    SwitchRow("Текст в уведомлениях", "eye", $preview, "Без него видно только имя")
                    SwitchRow("Вибрация", "iphone.radiowaves.left.and.right", $mesh.hapticsEnabled)
                }
                section("Безопасность")
                CardGroup {
                    SwitchRow("Вход по Face ID", "faceid", Binding(get: { lock }, set: { value in
                        Task { if await AppLock.check(value ? "Чтобы включить защиту" : "Чтобы выключить защиту") { lock = value } }
                    }), "Или по коду телефона")
                    if lock { ChoiceRow("Блокировать", "lock", $lockAfter, [("0", "Сразу"), ("1", "Через минуту"), ("5", "Через 5 минут"), ("60", "Через час")]) }
                    SwitchRow("Скрывать чаты", "rectangle.on.rectangle.slash", $cover, "В списке открытых приложений")
                    if auth.isAuthenticated {
                        ChoiceRow("Незнакомые", "person.badge.plus", $strangers, [("chats", "Сразу в чаты"), ("ask", "В запросы")])
                        ChoiceRow("Добавлять в группы", "person.3", $adds, [("all", "Все"), ("chats", "Мои чаты")])
                        SwitchRow("Скрывать время входа", "clock", Binding(get: { unseen }, set: { mesh.hideSeen($0) }), "Все увидят «был(а) недавно»")
                        NavigationLink { DevicesView() } label: { LinkRow("Устройства", "laptopcomputer.and.iphone", mesh.deviceCount > 1 ? "\(mesh.deviceCount)" : nil) }
                        NavigationLink { BlockedView() } label: { LinkRow("Заблокированные", "hand.raised") }
                    }
                }
                if auth.isAdmin {
                    section("Админ")
                    CardGroup { NavigationLink { BansView() } label: { LinkRow("Заблокированные аккаунты", "person.crop.circle.badge.xmark") } }
                }
                if auth.isAuthenticated {
                    section("Чаты")
                    CardGroup {
                        ChoiceRow("Двойное нажатие", "hand.tap", $tap, ["❤️", "👍", "😂", "😮", "😢", "🔥"].map { ($0, $0) } + [("", "Ничего")])
                        ChoiceRow("Загружать файлы", "arrow.down.circle", $loads, [("always", "Всегда"), ("wifi", "Только по Wi-Fi"), ("never", "По нажатию")])
                        NavigationLink { SizesPage() } label: { LinkRow("Память", "internaldrive") }
                        Button { mesh.exportHistoryData().map { auth.uploadEncryptedBackup(historyData: $0) } } label: { CardRow(title: "Сохранить копию чатов", icon: "icloud.and.arrow.up") }
                        Button { confirmRestore = true } label: { CardRow(title: "Восстановить чаты", icon: "icloud.and.arrow.down") }
                    }
                    if !auth.statusMessage.isEmpty { Text(auth.statusMessage).font(.footnote).foregroundColor(.quiet).padding(.horizontal, 18) }
                }
                if auth.isAuthenticated {
                    CardGroup {
                        Button { changing = .password } label: { CardRow(title: "Сменить пароль", icon: "key") }
                        Button { changing = .email } label: { CardRow(title: "Сменить почту", icon: "envelope") }
                    }
                    .padding(.top, 22)
                }
                CardGroup {
                    Button { confirmExit = true } label: {
                        CardRow(title: auth.isAuthenticated ? "Выйти" : "Войти в аккаунт", icon: "rectangle.portrait.and.arrow.right", color: auth.isAuthenticated ? .danger : .ink)
                    }
                    if auth.isAuthenticated { Button { deleting = true } label: { CardRow(title: "Удалить аккаунт", icon: "trash", color: .danger) } }
                }
                .padding(.top, 22)
                Text("Pulse \((Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "")").font(.footnote).foregroundColor(.quiet)
                    .frame(maxWidth: .infinity).padding(.top, 10)
            }
            .buttonStyle(.plain).padding(.horizontal, 18).padding(.top, 20).padding(.bottom, 100)
        }
        .background(Color.paper.ignoresSafeArea())
        .toolbar(.hidden, for: .navigationBar)
        .sheet(isPresented: $warnBackground) { BackgroundCallsSheet { background = true; CallKeeper.shared.refresh() } }
        .sheet(isPresented: $deleting) { DeleteAccountSheet() }
        .sheet(item: $changing) { AccountSheet(what: $0) }
        .sheet(isPresented: $walls) { WallSheet(chat: nil, tone: mesh.myTone) }
        .confirmationDialog(auth.isAuthenticated ? "Выйти из аккаунта? Чаты останутся на телефоне и откроются, когда ты войдёшь снова." : "Перейти ко входу?", isPresented: $confirmExit, titleVisibility: .visible) {
            Button(auth.isAuthenticated ? "Выйти" : "Продолжить", role: auth.isAuthenticated ? .destructive : nil) {
                Accounts.shared.current.signOut()
            }
        }
        .confirmationDialog("Чаты на телефоне заменятся сохранённой копией.", isPresented: $confirmRestore, titleVisibility: .visible) {
            Button("Восстановить", role: .destructive) { auth.restoreEncryptedBackup { mesh.importHistoryData($0) } }
        }
    }

    private func section(_ title: String) -> some View {
        Text(title).font(.subheadline.weight(.semibold)).foregroundColor(.quiet).padding(.leading, 6).padding(.top, 14)
    }
}

// MARK: - Rows

struct SwitchRow: View {
    let title: String, icon: String, note: String?
    @Binding var value: Bool
    let film: String?, struck: Bool // the icon is crossed out when the switch is on, or when it is off
    init(_ title: String, _ icon: String, _ value: Binding<Bool>, _ note: String? = nil, film: String? = nil, struck: Bool = false) {
        self.title = title; self.icon = icon; self.note = note; self.film = film; self.struck = struck; _value = value
    }
    var body: some View {
        Toggle(isOn: $value) { RowText(title, icon, note, film: film, on: value == struck) }.tint(Color.brandFill).padding(.horizontal, 18).padding(.vertical, 6).frame(minHeight: 52)
    }
}

struct LinkRow: View {
    let title: String, icon: String, note: String?
    init(_ title: String, _ icon: String, _ note: String? = nil) { self.title = title; self.icon = icon; self.note = note }
    var body: some View {
        HStack {
            RowText(title, icon, note)
            Spacer()
            Image(systemName: "chevron.right").font(.footnote.weight(.semibold)).foregroundColor(.quiet)
        }
        .padding(.horizontal, 18).padding(.vertical, 6).frame(minHeight: 52).contentShape(Rectangle())
    }
}

struct ChoiceRow: View {
    let title: String, icon: String, options: [(String, String)]
    @Binding var value: String
    init(_ title: String, _ icon: String, _ value: Binding<String>, _ options: [(String, String)]) {
        self.title = title; self.icon = icon; self.options = options; _value = value
    }
    var body: some View {
        HStack {
            RowText(title, icon, nil)
            Spacer()
            Picker(title, selection: $value) { ForEach(options, id: \.0) { Text($0.1).tag($0.0) } }.tint(.brand).labelsHidden()
        }
        .padding(.leading, 18).padding(.trailing, 6).frame(minHeight: 52)
    }
}

private struct RowText: View {
    let title: String, icon: String, note: String?
    var film: String? = nil, on = false
    init(_ title: String, _ icon: String, _ note: String?, film: String? = nil, on: Bool = false) { self.title = title; self.icon = icon; self.note = note; self.film = film; self.on = on }
    var body: some View {
        HStack(spacing: 14) {
            Group { if let film = film { MotionIcon(name: film, play: .turn(on), tint: .ink) } else { Image(systemName: icon) } }.frame(width: 24)
            VStack(alignment: .leading, spacing: 1) {
                Text(title)
                if let note = note { Text(note).font(.footnote).foregroundColor(.quiet) }
            }
        }
        .foregroundColor(.ink)
    }
}

/// A settings page under the tab: title, content, the back button of the app
struct Page<Content: View>: View {
    @Environment(\.dismiss) private var dismiss
    let title: String
    @ViewBuilder let content: Content
    var body: some View {
        ScrollView { VStack(alignment: .leading, spacing: 14) { content }.buttonStyle(.plain).padding(.horizontal, 18).padding(.top, 12).padding(.bottom, 100) }
            .background(Color.paper.ignoresSafeArea())
            .safeAreaInset(edge: .top, spacing: 0) {
                HStack(spacing: 8) {
                    Button { dismiss() } label: { GlassIcon(system: "chevron.left") }.accessibilityLabel("Назад")
                    Text(title).font(.system(size: 18, weight: .semibold)).foregroundColor(.ink).padding(.horizontal, 18).frame(height: 44).glass(Capsule())
                    Spacer()
                }
                .buttonStyle(.plain).padding(.horizontal, 14).padding(.top, 4)
            }
            .toolbar(.hidden, for: .navigationBar)
    }
}

// MARK: - Sheets

struct BackgroundCallsSheet: View {
    @Environment(\.dismiss) private var dismiss
    let onAccept: () -> Void
    var body: some View {
        VStack(spacing: 12) {
            Image(systemName: "moon.zzz.fill").font(.system(size: 36)).foregroundColor(.brand).padding(.top, 34)
            Text("Ждать звонки в фоне").font(.title2.weight(.semibold)).foregroundColor(.ink)
            Text("Pulse останется работать, когда ты свернёшь его, и будет тратить батарею. iPhone всё равно может закрыть его сам, тогда звонок не пройдёт. Если смахнуть Pulse из списка приложений, звонки тоже не придут.")
                .foregroundColor(.quiet)
            WideButton(title: "Включить") { onAccept(); dismiss() }.padding(.top, 8)
            WideButton(title: "Не сейчас", soft: true) { dismiss() }
        }
        .multilineTextAlignment(.center).padding(.horizontal, 22).frame(maxHeight: .infinity, alignment: .top)
        .background(Color.paper.ignoresSafeArea()).presentationDetents([.height(440)])
    }
}

/// A new password by a code from the mail, or a new address by two codes
struct AccountSheet: View {
    enum What: String, Identifiable { case password, email; var id: String { rawValue } }
    @EnvironmentObject var mesh: MeshManager
    @EnvironmentObject var auth: AuthManager
    @Environment(\.dismiss) private var dismiss
    let what: What
    @State private var step = 0
    @State private var to = ""
    @State private var mail = ""
    @State private var code = ""
    @State private var fresh = ""
    @State private var password = ""
    @State private var again = ""
    @State private var busy = false
    @State private var error: String?

    private var address: Bool { what == .email }
    private var title: String {
        if step == 2 { return address ? "Почта изменена" : "Пароль изменён" }
        return address ? "Сменить почту" : "Сменить пароль"
    }
    private var ready: Bool {
        if step == 0 { return !address || mail.contains("@") }
        return code.count == 6 && (address ? fresh.count == 6 : password.count >= 6 && password == again)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(title).font(.title2.weight(.semibold)).foregroundColor(.ink).padding(.top, 34)
                if step == 0 {
                    Text(address ? "Отправим код на старую и на новую почту" : "Отправим код на почту аккаунта").foregroundColor(.quiet)
                    if address { TextField("Новая почта", text: $mail).keyboardType(.emailAddress).textInputAutocapitalization(.never).autocorrectionDisabled().modifier(FieldStyle()) }
                } else if step == 1 {
                    Text(address ? "Код действует 10 минут" : "Код отправлен на \(to) и действует 10 минут").foregroundColor(.quiet)
                    TextField(address ? "Код с \(to)" : "Код из письма", text: $code).keyboardType(.numberPad).modifier(FieldStyle())
                    if address { TextField("Код с новой почты", text: $fresh).keyboardType(.numberPad).modifier(FieldStyle()) } else {
                        SecureField("Новый пароль, от 6 символов", text: $password).textContentType(.newPassword).modifier(FieldStyle())
                        SecureField("Ещё раз", text: $again).textContentType(.newPassword).modifier(FieldStyle())
                        if !again.isEmpty, again != password { Text("Пароли не совпадают").font(.footnote).foregroundColor(.danger) }
                    }
                    Text("На других устройствах нужно будет войти заново").font(.footnote).foregroundColor(.quiet)
                } else { Text("Этот телефон остался в аккаунте, остальные вышли").foregroundColor(.quiet) }
                if let error = error { Text(error).font(.footnote).foregroundColor(.danger) }
                WideButton(title: step == 0 ? "Отправить код" : step == 1 ? "Сменить" : "Готово", busy: busy, action: run).disabled(step < 2 && !ready).opacity(step < 2 && !ready ? 0.5 : 1)
            }
            .padding(.horizontal, 22).padding(.bottom, 24)
        }
        .background(Color.paper.ignoresSafeArea()).presentationDetents([.medium, .large])
    }

    private func run() {
        if step == 2 { return dismiss() }
        busy = true
        Task {
            let clean = mail.trimmingCharacters(in: .whitespaces)
            if step == 0 {
                let sent = await auth.askAccountCode(newEmail: address ? clean : nil)
                to = sent.to
                error = sent.error
            } else if address {
                error = await auth.changeEmail(code: code, fresh: fresh, newEmail: clean, crypto: mesh.crypto)
            } else {
                error = await auth.changePassword(code: code, password: password)
            }
            busy = false
            if error == nil { step += 1 }
        }
    }
}

struct DeleteAccountSheet: View {
    @EnvironmentObject var mesh: MeshManager
    @EnvironmentObject var auth: AuthManager
    @Environment(\.dismiss) private var dismiss
    @State private var password = ""
    @State private var busy = false
    @State private var error: String?
    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Удалить аккаунт?").font(.title2.weight(.semibold)).foregroundColor(.ink).padding(.top, 34)
            Text("Профиль, копия чатов и все файлы на сервере исчезнут навсегда. Переписка на этом телефоне тоже удалится. Вернуть ничего не получится.").foregroundColor(.quiet)
            SecureField("Пароль", text: $password).textContentType(.password).modifier(FieldStyle())
            if let error = error { Text(error).font(.footnote).foregroundColor(.danger) }
            WideButton(title: "Удалить навсегда", danger: true, busy: busy) {
                busy = true
                Task {
                    error = await auth.deleteAccount(password: password)
                    busy = false
                    guard error == nil else { return }
                    dismiss()
                    mesh.eraseAccount()
                    auth.logout()
                    Accounts.shared.leave(Accounts.shared.current)
                }
            }
            .disabled(password.isEmpty)
            WideButton(title: "Отмена", soft: true) { dismiss() }
        }
        .padding(.horizontal, 22).frame(maxHeight: .infinity, alignment: .top)
        .background(Color.paper.ignoresSafeArea()).presentationDetents([.height(430)])
    }
}

// MARK: - Proxy

struct ProxyView: View {
    @EnvironmentObject var mesh: MeshManager
    @ObservedObject private var net = Net.shared
    @State private var editing: ProxyServer?

    private var status: String {
        guard Net.canProxy else { return "Нужна iOS 17 или новее" }
        guard net.active != nil else { return net.settings.list.isEmpty ? "Сначала добавь прокси" : "Выключен" }
        switch mesh.onlineRelay.link {
        case .ready: return "Подключён"
        case .failed: return "Не отвечает"
        default: return "Подключаемся…"
        }
    }

    var body: some View {
        Page(title: "Прокси") {
            CardGroup {
                SwitchRow("Использовать прокси", "shield", Binding(get: { net.active != nil }, set: { value in net.update { $0.on = value } }), status)
                    .disabled(!Net.canProxy || net.settings.list.isEmpty)
            }
            if net.active != nil, mesh.onlineRelay.link == .failed {
                Text("Напрямую Pulse не подключится, пока прокси включён. Выбери другой или выключи.").font(.footnote).foregroundColor(.danger).padding(.horizontal, 18)
            }
            if !net.settings.list.isEmpty {
                CardGroup {
                    ForEach(net.settings.list) { proxy in
                        HStack(spacing: 14) {
                            Button { net.update { $0.chosen = proxy.id } } label: {
                                HStack(spacing: 14) {
                                    Image(systemName: net.settings.chosen == proxy.id ? "largecircle.fill.circle" : "circle").foregroundColor(.brand).frame(width: 24)
                                    VStack(alignment: .leading, spacing: 1) {
                                        Text(proxy.host).foregroundColor(.ink).lineLimit(1).truncationMode(.middle)
                                        Text("\(proxy.kind.title), порт \(String(proxy.port))").font(.footnote).foregroundColor(.quiet)
                                    }
                                    Spacer()
                                }
                                .contentShape(Rectangle())
                            }
                            .accessibilityAddTraits(net.settings.chosen == proxy.id ? .isSelected : [])
                            Button { editing = proxy } label: { Image(systemName: "pencil").foregroundColor(.quiet).frame(width: 44, height: 44) }.accessibilityLabel("Изменить")
                        }
                        .padding(.leading, 18).padding(.trailing, 6).frame(minHeight: 56)
                    }
                }
            }
            if Net.canProxy { CardGroup { Button { editing = ProxyServer() } label: { CardRow(title: "Добавить прокси", icon: "plus", color: .brand) } } }
            Text("Через прокси идут чаты и файлы. Звонки его не поддерживают: они пойдут через сервер Pulse, а собеседник не увидит твой IP.").font(.footnote).foregroundColor(.quiet).padding(.horizontal, 18)
        }
        .sheet(item: $editing) { ProxySheet(proxy: $0) }
    }
}

struct ProxySheet: View {
    @Environment(\.dismiss) private var dismiss
    @State var proxy: ProxyServer
    @State private var port = ""
    @State private var result: String?
    @State private var good = false
    @State private var busy = false
    private var isNew: Bool { !Net.shared.settings.list.contains { $0.id == proxy.id } }

    private var ready: ProxyServer? {
        var copy = proxy
        copy.host = proxy.host.trimmingCharacters(in: .whitespaces)
        copy.port = Int(port) ?? 0
        return copy.isValid ? copy : nil
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                Text(isNew ? "Новый прокси" : "Прокси").font(.title2.weight(.semibold)).foregroundColor(.ink)
                Picker("Протокол", selection: $proxy.kind) { ForEach(ProxyServer.Kind.allCases, id: \.self) { Text($0.title).tag($0) } }.pickerStyle(.segmented)
                HStack(spacing: 8) {
                    TextField("Адрес", text: $proxy.host).keyboardType(.URL).modifier(FieldStyle())
                    TextField("Порт", text: $port).keyboardType(.numberPad).modifier(FieldStyle()).frame(width: 108)
                }
                TextField("Логин, если нужен", text: $proxy.user).modifier(FieldStyle())
                SecureField("Пароль, если нужен", text: $proxy.password).modifier(FieldStyle())
                if let result = result { Text(result).font(.footnote).foregroundColor(good ? .online : .danger) }
                WideButton(title: "Проверить", soft: true, busy: busy) {
                    guard let proxy = ready else { good = false; return result = problem }
                    busy = true
                    Task {
                        let ms = await Net.check(proxy)
                        good = ms != nil
                        result = ms.map { "Работает, ответ за \($0) мс" } ?? "Не отвечает. Проверь адрес, порт и протокол"
                        busy = false
                    }
                }
                WideButton(title: isNew ? "Добавить и подключить" : "Сохранить") {
                    guard let proxy = ready else { good = false; return result = problem }
                    let new = isNew
                    Net.shared.update { s in
                        if let i = s.list.firstIndex(where: { $0.id == proxy.id }) { s.list[i] = proxy } else { s.list.append(proxy) }
                        if new { s.chosen = proxy.id; s.on = true }
                    }
                    dismiss()
                }
                if !isNew {
                    WideButton(title: "Удалить", soft: true, danger: true) {
                        Net.shared.update { s in
                            if s.chosen == proxy.id { s.on = false } // never jump to another proxy or go direct unasked
                            s.list.removeAll { $0.id == proxy.id }
                        }
                        dismiss()
                    }
                }
            }
            .textInputAutocapitalization(.never).autocorrectionDisabled().padding(22).padding(.top, 12)
        }
        .background(Color.paper.ignoresSafeArea())
        .onAppear { if !isNew { port = String(proxy.port) } }
    }

    private var problem: String { (1...65535).contains(Int(port) ?? 0) ? "Проверь адрес" : "Порт от 1 до 65535" }
}

/// Bottom right of the chat list: blue while connecting, a green check for a moment, red until the proxy answers
struct ProxyCircle: View {
    @EnvironmentObject var mesh: MeshManager
    @ObservedObject private var net = Net.shared
    @State private var welcomed = false
    let onTap: () -> Void

    var body: some View {
        let link = mesh.onlineRelay.link
        ZStack {
            if net.active != nil, link != .idle, !(link == .ready && welcomed) {
                Button(action: onTap) {
                    ZStack {
                        Circle().fill(link == .ready ? Color(UIColor(hex: 0x2F7D50)) : link == .failed ? Color(UIColor(hex: 0xB3382F)) : Color.brandFill)
                        Image(systemName: link == .ready ? "checkmark.shield" : link == .failed ? "exclamationmark.shield" : "shield")
                            .font(.system(size: 23, weight: .medium)).foregroundColor(.white)
                        if link == .connecting { RunningArc() }
                    }
                    .frame(width: 56, height: 56).shadow(color: .black.opacity(0.08), radius: 12, y: 4)
                }
                .buttonStyle(.plain)
                .transition(Pref.isCalm ? .opacity : .scale.combined(with: .opacity))
                .accessibilityLabel(link == .ready ? "Прокси подключён" : link == .failed ? "Прокси не отвечает" : "Подключаемся к прокси")
            }
        }
        .animation(.soft(0.35), value: link)
        .animation(.easeIn(duration: 0.24), value: welcomed)
        .task(id: link) {
            guard link == .ready else { return welcomed = false }
            try? await Task.sleep(nanoseconds: 1_600_000_000)
            if !Task.isCancelled { welcomed = true }
        }
    }
}

private struct RunningArc: View {
    @State private var turning = false
    var body: some View {
        Circle().trim(from: 0, to: 0.25).stroke(.white, style: StrokeStyle(lineWidth: 2.5, lineCap: .round)).padding(4)
            .rotationEffect(.degrees(turning ? 360 : 0))
            .onAppear { if !Pref.isCalm { withAnimation(.linear(duration: 1.1).repeatForever(autoreverses: false)) { turning = true } } }
    }
}

// MARK: - Devices

struct DevicesView: View {
    @EnvironmentObject var mesh: MeshManager
    @State private var list: [[String: Any]]?
    @State private var error: String?
    @State private var ending: String?
    @State private var request: LinkRequest?

    var body: some View {
        Page(title: "Устройства") {
            if let list = list {
                CardGroup {
                    ForEach(list.indices, id: \.self) { i in row(list[i]) }
                }
                if list.count > 1 { WideButton(title: "Выйти на всех остальных", soft: true, danger: true) { ending = "" } }
            } else if error == nil { ProgressView().frame(maxWidth: .infinity).padding(.top, 60) }
            if let error = error { Text(error).foregroundColor(.danger).padding(.horizontal, 18) }
        }
        .task { await load() }
        .sheet(item: $request, onDismiss: { Task { await load() } }) { LetInSheet(request: $0) }
        .confirmationDialog(ending == "" ? "Выйти на всех устройствах, кроме этого?" : "Выйти на этом устройстве?", isPresented: Binding(get: { ending != nil }, set: { if !$0 { ending = nil } }), titleVisibility: .visible) {
            Button("Выйти", role: .destructive) {
                let path = ending.map { $0.isEmpty ? "/api/sessions" : "/api/sessions/\($0)" } ?? ""
                Task {
                    let answer = await API.call("DELETE", path)
                    await load()
                    if let problem = answer.error { error = problem }
                }
            }
        }
    }

    private func row(_ item: [String: Any]) -> some View {
        let id = item["id"] as? String ?? "", current = item["current"] as? Bool == true, linked = item["linked"] as? Bool != false
        let seen = Date(timeIntervalSince1970: (item["seen"] as? Double ?? 0) / 1000)
        return HStack(spacing: 14) {
            Image(systemName: item["platform"] as? String == "desktop" ? "laptopcomputer" : "iphone").frame(width: 24).foregroundColor(.ink)
            VStack(alignment: .leading, spacing: 1) {
                Text(item["name"] as? String ?? "Устройство").foregroundColor(.ink)
                Text(current ? "Это устройство" : !linked ? "Ждёт подтверждения" : item["online"] as? Bool == true ? "В сети" : "\(When.day(seen)), \(When.time(seen))")
                    .font(.footnote).foregroundColor(current ? .online : linked ? .quiet : .brand)
            }
            Spacer()
            if !linked, let key = item["key"] as? String, !key.isEmpty {
                Button("Открыть") { request = LinkRequest(id: id, name: item["name"] as? String ?? "", key: key) }.foregroundColor(.brand).frame(minHeight: 44)
            } else if !current {
                Button { ending = id } label: { Image(systemName: "xmark").foregroundColor(.quiet).frame(width: 44, height: 44) }.accessibilityLabel("Выйти на этом устройстве")
            }
        }
        .padding(.leading, 18).padding(.trailing, 8).frame(minHeight: 58)
    }

    private func load() async {
        let answer = await API.call("GET", "/api/sessions")
        error = answer.error
        if let items = answer.json as? [[String: Any]] { list = items; mesh.countDevices() }
    }
}

struct BlockedView: View {
    @EnvironmentObject var mesh: MeshManager
    var body: some View {
        let names = mesh.blockedNames
        Page(title: "Заблокированные") {
            if names.isEmpty { Text("Здесь пусто. Заблокировать человека можно в его профиле.").foregroundColor(.quiet).padding(.horizontal, 6) } else {
                CardGroup {
                    ForEach(names, id: \.self) { name in
                        HStack(spacing: 12) {
                            Avatar(name: mesh.profiles[name]?.shownName ?? name, tone: mesh.tone(name), photo: mesh.profiles[name]?.avatarImageData, size: 38)
                            Text("@\(name)").foregroundColor(.ink)
                            Spacer()
                            Button("Вернуть") { mesh.setBlocked(false, name) }.foregroundColor(.brand).frame(minHeight: 44)
                        }
                        .padding(.horizontal, 18).frame(minHeight: 56)
                    }
                }
            }
        }
    }
}

// MARK: - Calls and storage

struct CallsPage: View {
    @EnvironmentObject var mesh: MeshManager
    var body: some View {
        let list = mesh.messagesByChat.values.joined().filter { $0.kind == "call" }.sorted { $0.timestamp > $1.timestamp }.prefix(100)
        Page(title: "Звонки") {
            if list.isEmpty { Text("Здесь появятся звонки").foregroundColor(.quiet).padding(.horizontal, 6) } else {
                CardGroup { ForEach(Array(list)) { row($0) } }
            }
        }
    }

    private func row(_ msg: ChatMessage) -> some View {
        let user = mesh.peerUsername(msg.chatId) ?? ""
        let missed = (msg.duration ?? 0) <= 0 && !msg.isFromMe
        let when = Calendar.current.isDateInToday(msg.timestamp) ? When.short(msg.timestamp) : "\(When.short(msg.timestamp)) в \(msg.timestamp.formatted(date: .omitted, time: .shortened))"
        return Button { CallCenter.shared.start(user) } label: {
            HStack(spacing: 14) {
                Avatar(name: mesh.displayName(user), tone: mesh.tone(user), photo: mesh.profiles[user]?.avatarImageData, size: 42)
                VStack(alignment: .leading, spacing: 2) {
                    Text(mesh.displayName(user)).foregroundColor(.ink).lineLimit(1)
                    Text((missed ? "Пропущенный" : msg.isFromMe ? "Исходящий" : "Входящий") + ", " + when).font(.footnote).foregroundColor(missed ? .danger : .quiet)
                }
                Spacer()
                Image(systemName: "phone").foregroundColor(.brand)
            }
            .padding(.horizontal, 18).padding(.vertical, 8).contentShape(Rectangle())
        }
        .accessibilityHint("Позвонить")
    }
}

struct SizesPage: View {
    @EnvironmentObject var mesh: MeshManager
    @State private var dropping: String?

    private func text(_ size: Int) -> String { ByteCountFormatter.string(fromByteCount: Int64(size), countStyle: .file) }

    var body: some View {
        let list = mesh.rooms.map { (room: $0, size: mesh.size(of: $0.id)) }.filter { $0.size > 0 }.sorted { $0.size > $1.size }
        Page(title: "Память") {
            if list.isEmpty { Text("Файлов на телефоне нет").foregroundColor(.quiet).padding(.horizontal, 6) } else {
                Text(text(list.reduce(0) { $0 + $1.size })).font(.largeTitle.weight(.semibold)).foregroundColor(.ink).padding(.leading, 6)
                CardGroup { ForEach(list, id: \.room.id) { row($0.room, $0.size) } }
            }
        }
        .confirmationDialog("Удалить видео и файлы?", isPresented: Binding(get: { dropping != nil }, set: { if !$0 { dropping = nil } }), titleVisibility: .visible) {
            Button("Удалить", role: .destructive) { dropping.map(mesh.dropFiles) }
        } message: { Text("Сообщения и фото останутся. Файлы, которых уже нет на сервере, вернуть не получится.") }
    }

    private func row(_ room: ChatRoom, _ size: Int) -> some View {
        let user = mesh.peerUsername(room.id) ?? ""
        let name = mesh.profiles[user]?.shownName ?? room.title
        return HStack(spacing: 14) {
            if room.id == MeshManager.savedId { SavedAvatar(size: 38) } else { Avatar(name: name, tone: mesh.tone(user), photo: mesh.profiles[user]?.avatarImageData, size: 38) }
            VStack(alignment: .leading, spacing: 2) {
                Text(name).foregroundColor(.ink).lineLimit(1)
                Text(text(size)).font(.footnote).foregroundColor(.quiet)
            }
            Spacer()
            // Files in "Saved" exist only here
            if room.id != MeshManager.savedId { Button("Очистить") { dropping = room.id }.foregroundColor(.brand).frame(minHeight: 44) }
        }
        .padding(.horizontal, 18).frame(minHeight: 56)
    }
}
