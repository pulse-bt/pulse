import LocalAuthentication
import SwiftUI

/// What stands between the person and the chats: a ban, a sign-in that waits for the other device, the app lock.
struct BannedView: View {
    @EnvironmentObject var auth: AuthManager

    var body: some View {
        VStack(spacing: 14) {
            Spacer()
            Image(systemName: "hand.raised.fill").font(.system(size: 44)).foregroundColor(.danger)
                .frame(width: 108, height: 108).background(Color.danger.opacity(0.13), in: Circle()).padding(.bottom, 10)
            Text("Аккаунт заблокирован").font(.title.weight(.semibold)).foregroundColor(.ink)
            Text("Войти в него больше нельзя, а новый аккаунт на эту почту создать не получится.").foregroundColor(.quiet)
            Spacer()
            WideButton(title: "Понятно", soft: true) { auth.isBanned = false }
        }
        .multilineTextAlignment(.center).padding(24)
        .frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.paper.ignoresSafeArea())
    }
}

struct LinkView: View {
    @EnvironmentObject var auth: AuthManager
    @EnvironmentObject var mesh: MeshManager
    @State private var accountKey: String?
    @State private var password = ""
    @State private var replacing = false

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text("Подтверди вход").font(.largeTitle.weight(.semibold)).foregroundColor(.ink)
                Text("Открой Pulse на другом своём устройстве и нажми «Впустить». Знаки там и здесь должны совпасть.").foregroundColor(.quiet)
                Text(accountKey.flatMap(mesh.crypto.linkCode) ?? "…").font(.system(size: 28)).lineLimit(2).minimumScaleFactor(0.6)
                    .frame(maxWidth: .infinity).padding(.vertical, 24)
                    .background(Color.card, in: RoundedRectangle(cornerRadius: 24, style: .continuous)).padding(.vertical, 8)
                HStack(spacing: 10) { ProgressView(); Text("Ждём подтверждения").foregroundColor(.quiet) }.frame(maxWidth: .infinity)
                if !auth.statusMessage.isEmpty { Text(auth.statusMessage).font(.footnote).foregroundColor(.danger) }
                if replacing {
                    Text("Остальные устройства выйдут из аккаунта. Сообщения, которые ещё не дошли, прочитать не получится, а собеседники увидят, что ключ сменился.")
                        .font(.footnote).foregroundColor(.quiet).padding(.top, 16)
                    SecureField("Пароль ещё раз", text: $password).textContentType(.password).modifier(FieldStyle())
                    WideButton(title: "Войти без другого устройства", danger: true, busy: auth.isLoading) {
                        Task { if await auth.startFresh(password: password, crypto: mesh.crypto) { mesh.linked() } }
                    }
                    .disabled(password.isEmpty)
                } else {
                    Button("Другого устройства нет") { withAnimation(.snappy) { replacing = true } }.foregroundColor(.brand).frame(minHeight: 44).padding(.top, 16)
                }
                Button("Выйти") { Accounts.shared.current.signOut() }.foregroundColor(.danger).frame(minHeight: 44)
            }
            .buttonStyle(.plain).padding(.horizontal, 24).padding(.top, 72)
        }
        .background(Color.paper.ignoresSafeArea())
        .task { accountKey = await API.call("GET", "/api/session").dict["key"] as? String }
    }
}

/// The first device sees this when somebody signs in with the right password
struct LetInSheet: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let request: LinkRequest
    @State private var busy = false
    @State private var error: String?

    var body: some View {
        VStack(spacing: 12) {
            Text("Новый вход в аккаунт").font(.title2.weight(.semibold)).foregroundColor(.ink).padding(.top, 34)
            Text(Slot.all.count > 1 ? "\(request.name), @\(mesh.myUsername)" : request.name).foregroundColor(.quiet)
            Text(mesh.crypto.linkCode(request.key) ?? "…").font(.system(size: 28)).lineLimit(2).minimumScaleFactor(0.6)
                .frame(maxWidth: .infinity).padding(.vertical, 20).background(Color.card, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
            Text("Впускай, только если это ты и на том экране такие же знаки. Если это не ты, отклони и смени пароль.").font(.footnote).foregroundColor(.quiet)
            if let error = error { Text(error).font(.footnote).foregroundColor(.danger) }
            HStack(spacing: 10) {
                WideButton(title: "Отклонить", soft: true, danger: true, busy: busy) { run("DELETE", "", nil) }
                WideButton(title: "Впустить", busy: busy) {
                    guard let box = mesh.crypto.sealKey(for: request.key) else { return error = "Не удалось передать ключ" }
                    run("POST", "/approve", ["box": box])
                }
            }
        }
        .multilineTextAlignment(.center).padding(.horizontal, 22).frame(maxHeight: .infinity, alignment: .top)
        .background(Color.paper.ignoresSafeArea()).presentationDetents([.height(430)])
    }

    private func run(_ method: String, _ action: String, _ body: [String: Any]?) {
        busy = true
        Task {
            let answer = await API.call(method, "/api/sessions/\(request.id)\(action)", body, token: mesh.token)
            busy = false
            if let problem = answer.error { error = problem } else { mesh.countDevices(); dismiss() }
        }
    }
}

final class AppLock: ObservableObject {
    @Published private(set) var isLocked: Bool
    private var asking = false
    private static var on: Bool { UserDefaults.standard.bool(forKey: "pulse_lock") }

    init() { isLocked = Self.on }

    private var left: Date?

    func hide() {
        guard Self.on, !asking else { return }
        left = Date()
        if Pref.lockMinutes == 0 { isLocked = true }
    }

    /// The app is on the screen again
    func back() {
        if let left = left, Self.on, abs(Date().timeIntervalSince(left)) >= Pref.lockMinutes * 60 { isLocked = true }
        left = nil
    }

    static func check(_ reason: String) async -> Bool {
        (try? await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: reason)) == true
    }

    @MainActor func unlock() async {
        guard isLocked, !asking else { return }
        asking = true // the Face ID window itself sends the app to the background for a moment
        if await Self.check("Чтобы открыть чаты") { isLocked = false }
        asking = false
    }
}

struct LockView: View {
    @ObservedObject var lock: AppLock

    var body: some View {
        VStack(spacing: 20) {
            Image(systemName: "lock.fill").font(.system(size: 40)).foregroundColor(.brand)
            WideButton(title: "Открыть Pulse", soft: true) { Task { await lock.unlock() } }.frame(width: 240)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity).background(Color.paper.ignoresSafeArea())
    }
}
