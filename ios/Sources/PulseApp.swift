import SwiftUI

@main
struct PulseApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate
    @StateObject private var mesh = MeshManager()
    @StateObject private var updater = UpdateChecker()
    @StateObject private var auth = AuthManager()
    @StateObject private var lock = AppLock()
    @ObservedObject private var calls = CallCenter.shared
    @ObservedObject private var group = GroupCall.shared
    @AppStorage("pulse_theme") private var theme = "system"
    @AppStorage(Pref.cover) private var cover = false

    init() { Pref.register() }

    var body: some Scene {
        WindowGroup {
            Group {
                if auth.isBanned {
                    BannedView()
                } else if auth.isAuthenticated && auth.waitsForLink {
                    LinkView()
                } else if auth.isAuthenticated {
                    MainView()
                } else {
                    AuthView()
                }
            }
            .overlay { if calls.stage != .idle, !calls.minimised, !(calls.stage == .incoming && calls.systemShowsIncoming) { CallView().transition(.opacity) } }
            .overlay { if group.isBusy, !group.minimised, !group.systemShowsIncoming { GroupCallView().transition(.opacity) } }
            .animation(.easeOut(duration: 0.2), value: calls.stage == .idle || calls.minimised)
            .animation(.easeOut(duration: 0.2), value: !group.isBusy || group.minimised)
            .overlay { if cover, scenePhase != .active { Color.paper.ignoresSafeArea() } }
            .overlay { if lock.isLocked && !calls.isBusy && !group.isBusy { LockView(lock: lock) } }
            .sheet(item: $mesh.linkRequest) { LetInSheet(request: $0).environmentObject(mesh) }
            .environmentObject(mesh)
            .environmentObject(updater)
            .environmentObject(auth)
            .preferredColorScheme(theme == "light" ? .light : theme == "dark" ? .dark : nil)
            .onAppear {
                updater.checkSilently()
                PushManager.shared.onWake = { mesh.onlineRelay.reconnectIfNeeded() }
                PushManager.shared.onChoice = { choice in
                    switch choice {
                    case .open(let chat): mesh.openRequest = chat
                    case .read(let chat): mesh.markRead(chat)
                    case .reply(let chat, let text):
                        mesh.markRead(chat)
                        mesh.sendText(text, in: chat, ttl: TTLOption(rawValue: UserDefaults.standard.integer(forKey: "pulse_timer_\(chat)")) ?? .off)
                    }
                }
                mesh.onlineRelay.onSessionEnded = { banned in
                    CallCenter.shared.hangUp()
                    GroupCall.shared.leave()
                    mesh.signOut()
                    auth.logout()
                    auth.isBanned = banned
                    auth.statusMessage = banned ? "" : "Сессия закончилась, войди снова"
                }
                mesh.onlineRelay.onLinked = { Task { await auth.refreshSession(mesh.crypto); if !auth.waitsForLink { mesh.linked() } } }
                mesh.onSignedOn = { Task { if await auth.refreshSession(mesh.crypto) { mesh.onlineRelay.reopen() } } }
                if mesh.onlineRelay.isConnected { mesh.onSignedOn?() }
                CallCenter.shared.setup(mesh)
                CallKeeper.shared.refresh()
                Task { await lock.unlock() }
            }
            .onChange(of: scenePhase) { phase in
                if phase == .active {
                    lock.back()
                    Task { await lock.unlock() }
                    mesh.onlineRelay.reconnectIfNeeded()
                    PushManager.clearPlaceholders()
                    if let chat = mesh.activeChatId { mesh.markRead(chat) }
                } else if phase == .background {
                    lock.hide()
                    mesh.saveHistory(now: true)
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
}
