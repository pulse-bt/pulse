import SwiftUI

@main
struct PulseApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var accounts: Accounts
    @StateObject private var updater = UpdateChecker()
    @StateObject private var lock = AppLock()

    init() {
        Pref.register()
        _accounts = StateObject(wrappedValue: Accounts.shared)
    }

    var body: some Scene {
        WindowGroup {
            AppView(accounts: accounts, account: accounts.current, mesh: accounts.current.mesh, auth: accounts.current.auth, updater: updater, lock: lock)
        }
    }
}

/// What is on the screen belongs to one account, a call may belong to another
struct AppView: View {
    @Environment(\.scenePhase) private var scenePhase
    @ObservedObject var accounts: Accounts
    let account: Account
    @ObservedObject var mesh: MeshManager
    @ObservedObject var auth: AuthManager
    @ObservedObject var updater: UpdateChecker
    @ObservedObject var lock: AppLock
    @ObservedObject private var calls = CallCenter.shared
    @ObservedObject private var group = GroupCall.shared
    @AppStorage("pulse_theme") private var theme = "system"
    @AppStorage(Pref.cover) private var cover = false

    var body: some View {
        Group {
            if auth.isBanned {
                BannedView()
            } else if auth.isAuthenticated && auth.waitsForLink {
                LinkView()
            } else if auth.isAuthenticated {
                MainView().id(account.slot)
            } else {
                AuthView()
            }
        }
        .overlay { if calls.stage != .idle, !calls.minimised, !(calls.stage == .incoming && calls.systemShowsIncoming) { CallView().environmentObject(calls.mesh ?? mesh).transition(.opacity) } }
        .overlay { if group.isBusy, !group.minimised, !group.systemShowsIncoming { GroupCallView().transition(.opacity) } }
        .animation(.easeOut(duration: 0.2), value: calls.stage == .idle || calls.minimised)
        .animation(.easeOut(duration: 0.2), value: !group.isBusy || group.minimised)
        .overlay { if cover, scenePhase != .active { Color.paper.ignoresSafeArea() } }
        .overlay { if lock.isLocked && !calls.isBusy && !group.isBusy { LockView(lock: lock) } }
        .sheet(item: $accounts.asked) { asked in if let request = asked.mesh.linkRequest { LetInSheet(request: request).environmentObject(asked.mesh) } }
        .environmentObject(mesh)
        .environmentObject(updater)
        .environmentObject(auth)
        .preferredColorScheme(theme == "light" ? .light : theme == "dark" ? .dark : nil)
        .onAppear {
            updater.checkSilently()
            PushManager.shared.onWake = { accounts.list.forEach { $0.mesh.onlineRelay.reconnectIfNeeded() } }
            PushManager.shared.onChoice = { slot, choice in
                guard let account = accounts.of(slot), account.auth.isAuthenticated else { return }
                let mesh = account.mesh
                switch choice {
                case .open(let chat):
                    accounts.select(account)
                    if accounts.current === account { mesh.openRequest = chat }
                case .read(let chat): mesh.markRead(chat)
                case .reply(let chat, let text):
                    mesh.markRead(chat)
                    mesh.sendText(text, in: chat, ttl: TTLOption(rawValue: mesh.own.integer(forKey: "pulse_timer_\(chat)")) ?? .off)
                }
            }
            CallCenter.shared.setup(mesh)
            CallKeeper.shared.refresh()
            Task { await lock.unlock() }
        }
        .onChange(of: scenePhase) { phase in
            if phase == .active {
                lock.back()
                Task { await lock.unlock() }
                accounts.list.forEach { $0.mesh.onlineRelay.reconnectIfNeeded() }
                PushManager.clearPlaceholders()
                if let chat = mesh.activeChatId { mesh.markRead(chat) }
            } else if phase == .background {
                lock.hide()
                accounts.list.forEach { $0.mesh.saveHistory(now: true) }
            }
        }
        .alert(
            "Доступно обновление \(updater.availableVersion ?? "")",
            isPresented: Binding(
                get: { updater.availableVersion != nil },
                set: { if !$0 { updater.availableVersion = nil } }
            )
        ) {
            if let url = updater.releaseURL {
                Button("Скачать") {
                    UIApplication.shared.open(url)
                }
            }
            Button("Позже", role: .cancel) {}
        } message: {
            Text("Вышла новая версия Pulse на GitHub Releases.")
        }
    }
}
