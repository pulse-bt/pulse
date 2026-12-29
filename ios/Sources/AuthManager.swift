import CryptoKit
import Foundation
import UIKit

struct SignedIn {
    let username: String
    let name: String
    let bio: String
    let avatar: String
}

@MainActor
final class AuthManager: ObservableObject {
    @Published var isAuthenticated = false
    @Published var email = ""
    @Published var statusMessage = ""
    @Published var isLoading = false
    /// Shows the ban window instead of the sign-in form
    @Published var isBanned = false
    /// Signed in, but another device of this account has not let us in yet
    @Published var waitsForLink = false
    @Published private(set) var isAdmin = false

    static var device: [String: Any] { ["name": UIDevice.current.model + ", iOS " + UIDevice.current.systemVersion, "platform": "ios"] }

    let slot: String
    private var own: UserDefaults { Slot.defaults(slot) }

    init(slot: String = "") {
        self.slot = slot
        guard let token = token, !token.isEmpty else { return }
        isAuthenticated = true
        email = load("pulse_email") ?? ""
        waitsForLink = own.bool(forKey: "pulse_waits_link")
    }

    var token: String? { Slot.token(slot) }

    private func load(_ name: String) -> String? { KeychainHelper.load(key: Slot.key(name, slot)) }
    private func keep(_ value: String, _ name: String) { KeychainHelper.save(value, key: Slot.key(name, slot)) }
    /// Always as this account, whichever is on the screen
    private func api(_ method: String, _ path: String, _ body: [String: Any]? = nil) async -> Answer { await API.call(method, path, body, token: token ?? "") }

    /// Erases the session on this phone. The key stays, so the next sign-in here needs no other device
    func logout() {
        for key in ["pulse_jwt", "pulse_email", "pulse_backup_secret"] { KeychainHelper.delete(key: Slot.key(key, slot)) }
        setWaiting(false)
        isAuthenticated = false
        isAdmin = false
        email = ""
    }

    /// Also tells the server, so that this phone leaves the list of devices
    func signOut() {
        PushManager.shared.forget(token ?? "")
        if let token = token, let sid = Self.session(of: token) {
            var req = URLRequest(url: URL(string: "\(OnlineRelayManager.httpBase)/api/sessions/\(sid)")!, timeoutInterval: 15)
            req.httpMethod = "DELETE"
            req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
            Net.shared.session.dataTask(with: req).resume()
        }
        logout()
    }

    static func session(of token: String) -> String? {
        let parts = token.split(separator: ".")
        guard parts.count == 3 else { return nil }
        var text = parts[1].replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while text.count % 4 != 0 { text += "=" }
        let json = Data(base64Encoded: text).flatMap { try? JSONSerialization.jsonObject(with: $0) as? [String: Any] }
        return json?["sid"] as? String
    }

    private func setWaiting(_ on: Bool) {
        waitsForLink = on
        own.set(on, forKey: "pulse_waits_link")
    }

    private func ask(_ method: String, _ path: String, _ body: [String: Any]) async -> Answer {
        isLoading = true
        statusMessage = ""
        let answer = await api(method, path, body)
        isLoading = false
        if answer.banned { isBanned = true } else { statusMessage = answer.error ?? "" }
        return answer
    }

    // MARK: Sign-in

    func sendVerificationCode(email: String, reset: Bool = false, onSent: (() -> Void)? = nil) {
        Task { if await ask("POST", reset ? "/api/reset-code" : "/api/send-code", ["email": email]).ok { onSent?() } }
    }

    func resetPassword(email: String, code: String, password: String, onDone: @escaping () -> Void) {
        Task { if await ask("POST", "/api/reset", ["email": email, "code": code, "password": password]).ok { onDone() } }
    }

    func register(email: String, password: String, code: String, username: String, displayName: String, crypto: CryptoHelper, onSuccess: @escaping (SignedIn) -> Void) {
        crypto.use(account: email)
        Task {
            let answer = await ask("POST", "/api/register", [
                "email": email, "password": password, "code": code, "username": username,
                "display_name": displayName, "public_key": crypto.publicKeyBase64, "device": Self.device
            ])
            finish(answer, email, password, crypto, onSuccess)
        }
    }

    func login(email: String, password: String, crypto: CryptoHelper, onSuccess: @escaping (SignedIn) -> Void) {
        crypto.use(account: email)
        Task {
            let answer = await ask("POST", "/api/login", ["email": email, "password": password, "public_key": crypto.publicKeyBase64, "device": Self.device])
            finish(answer, email, password, crypto, onSuccess)
        }
    }

    private func finish(_ answer: Answer, _ email: String, _ password: String, _ crypto: CryptoHelper, _ onSuccess: (SignedIn) -> Void) {
        guard answer.ok, let token = answer.dict["token"] as? String, let user = answer.dict["user"] as? [String: Any] else { return }
        keep(token, "pulse_jwt")
        keep(email, "pulse_email")
        keep(password, "pulse_backup_secret")
        crypto.remember(account: email)
        self.email = email
        Accounts.shared.remember(slot, email)
        setWaiting(answer.dict["linked"] as? Bool == false)
        isAuthenticated = true
        func text(_ key: String) -> String { user[key] as? String ?? "" }
        onSuccess(SignedIn(username: text("username"), name: text("display_name"), bio: text("bio"), avatar: text("avatar")))
    }

    // MARK: Devices

    /// Runs on every connection. Turns the sign-in of an older version into a device and learns our rights
    /// True when an old sign-in got a session of its own: the relay has to sign on again with it
    @discardableResult
    func refreshSession(_ crypto: CryptoHelper) async -> Bool {
        guard let old = token else { return false }
        var upgraded = false
        if Self.session(of: old) == nil {
            let answer = await api("POST", "/api/session", ["device": Self.device])
            guard answer.ok, let fresh = answer.dict["token"] as? String, token == old else { return false }
            keep(fresh, "pulse_jwt")
            crypto.remember(account: email)
            upgraded = true
        }
        let answer = await api("GET", "/api/session")
        guard answer.ok else { return upgraded }
        isAdmin = ["owner", "admin"].contains(answer.dict["role"] as? String ?? "")
        if waitsForLink, answer.dict["linked"] as? Bool == true { takeKey(answer, crypto) }
        return upgraded
    }

    /// The other device sealed the account key for this one
    private func takeKey(_ answer: Answer, _ crypto: CryptoHelper) {
        guard let box = answer.dict["box"] as? String, let key = answer.dict["key"] as? String, crypto.adopt(box: box, from: key) else {
            statusMessage = "Не удалось принять ключ. Подтверди вход ещё раз"
            return
        }
        crypto.remember(account: email)
        setWaiting(false)
    }

    /// Without the other device: a new key, everybody else is signed out
    func startFresh(password: String, crypto: CryptoHelper) async -> Bool {
        let answer = await ask("PUT", "/api/session", ["password": password, "public_key": crypto.publicKeyBase64])
        if answer.ok { setWaiting(false) }
        return answer.ok
    }

    // A new password or address. The copy of the chats is sealed with both, so it is sealed again

    func askAccountCode(newEmail: String?) async -> (to: String, error: String?) {
        let answer = await api("POST", "/api/account/code", newEmail.map { ["email": $0] } ?? [:])
        return (answer.dict["to"] as? String ?? "", answer.error)
    }

    private func openCopy() async -> Data? {
        let answer = await api("GET", "/api/backup")
        guard let key = backupKey, let sealed = (answer.dict["encrypted_blob"] as? String).flatMap({ Data(base64Encoded: $0) }), let box = try? AES.GCM.SealedBox(combined: sealed) else { return nil }
        return try? AES.GCM.open(box, using: key)
    }
    private func sealCopy(_ copy: Data?) async {
        guard let copy = copy, let key = backupKey, let sealed = try? AES.GCM.seal(copy, using: key).combined else { return }
        _ = await api("PUT", "/api/backup", ["encrypted_blob": sealed.base64EncodedString()])
    }

    func changePassword(code: String, password: String) async -> String? {
        let copy = await openCopy()
        let answer = await api("PUT", "/api/account/password", ["code": code, "password": password])
        guard answer.ok else { return answer.error }
        keep(password, "pulse_backup_secret")
        await sealCopy(copy)
        return nil
    }

    func changeEmail(code: String, fresh: String, newEmail: String, crypto: CryptoHelper) async -> String? {
        let copy = await openCopy()
        let answer = await api("PUT", "/api/account/email", ["code": code, "fresh": fresh, "email": newEmail])
        guard answer.ok else { return answer.error }
        email = answer.dict["email"] as? String ?? newEmail
        keep(email, "pulse_email")
        crypto.remember(account: email)
        Accounts.shared.remember(slot, email)
        await sealCopy(copy)
        return nil
    }

    func deleteAccount(password: String) async -> String? {
        let answer = await api("DELETE", "/api/account", ["password": password])
        return answer.error
    }

    // MARK: Profile

    func syncProfile(username: String, displayName: String, bio: String, avatar: String, avatarPhotoBase64: String? = nil, color: String, badge: String? = nil, completion: @escaping (String?) -> Void) {
        var body: [String: Any] = ["username": username, "display_name": displayName, "bio": bio, "avatar": avatar, "color": color]
        body["avatar_photo"] = avatarPhotoBase64
        body["badge"] = badge
        Task {
            let answer = await api("PUT", "/api/profile", body)
            if let token = answer.dict["token"] as? String { keep(token, "pulse_jwt") }
            completion(answer.error)
        }
    }

    // MARK: Backup

    /// Encrypted on the device with a key made from the password. The server sees the password at sign-in,
    /// so this protects against a database leak, not against the server itself.
    private var backupKey: SymmetricKey? {
        load("pulse_backup_secret").map { SymmetricKey(data: SHA256.hash(data: Data("PulseZKBackup:\(email):\($0)".utf8))) }
    }

    func uploadEncryptedBackup(historyData: Data) {
        guard let key = backupKey, let sealed = try? AES.GCM.seal(historyData, using: key).combined else {
            statusMessage = "Войди в аккаунт, чтобы сохранить копию"
            return
        }
        statusMessage = "Сохраняем…"
        Task {
            let answer = await api("PUT", "/api/backup", ["encrypted_blob": sealed.base64EncodedString()])
            statusMessage = answer.error ?? "Копия сохранена"
        }
    }

    func restoreEncryptedBackup(onRestored: @escaping (Data) -> Void) {
        guard let key = backupKey else {
            statusMessage = "Войди в аккаунт, чтобы восстановить чаты"
            return
        }
        statusMessage = "Загружаем…"
        Task {
            let answer = await api("GET", "/api/backup")
            guard let sealed = (answer.dict["encrypted_blob"] as? String).flatMap({ Data(base64Encoded: $0) }) else {
                statusMessage = answer.code == 0 ? answer.error ?? "" : "Копии на сервере нет"
                return
            }
            guard let box = try? AES.GCM.SealedBox(combined: sealed), let plain = try? AES.GCM.open(box, using: key) else {
                statusMessage = "Копия сделана с другим паролем, открыть её нельзя"
                return
            }
            onRestored(plain)
            statusMessage = "Чаты восстановлены"
        }
    }
}
