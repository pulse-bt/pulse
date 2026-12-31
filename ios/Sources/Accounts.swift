import Combine
import CryptoKit
import SwiftUI

/// Where the things of an account are kept. The first one has an empty slot and the same names as before 7.1.
enum Slot {
    private static let listKey = "pulse_slots", shownKey = "pulse_slot"
    static var all: [String] {
        get { UserDefaults.standard.stringArray(forKey: listKey) ?? [""] }
        set { UserDefaults.standard.set(newValue, forKey: listKey) }
    }
    /// The account on the screen
    static var current: String = UserDefaults.standard.string(forKey: shownKey) ?? "" {
        didSet { UserDefaults.standard.set(current, forKey: shownKey) }
    }
    /// Every account that is open now, to ask before a shared file is removed
    static var meshes: [MeshManager] = []

    private static var stores: [String: UserDefaults] = [:]
    static func defaults(_ slot: String) -> UserDefaults {
        if slot.isEmpty { return .standard }
        if let old = stores[slot] { return old }
        let store = UserDefaults(suiteName: "pulse.\(slot)") ?? .standard
        store.register(defaults: Pref.usual)
        stores[slot] = store
        return store
    }
    static func key(_ name: String, _ slot: String) -> String { slot.isEmpty ? name : "\(slot)/\(name)" }
    static func token(_ slot: String) -> String? { KeychainHelper.load(key: key("pulse_jwt", slot)).flatMap { $0.isEmpty ? nil : $0 } }
}

/// One account with everything of its own: key, sign-in, connection, chats, names, blocks, backgrounds and privacy
@MainActor
final class Account: Identifiable {
    let slot: String
    let mesh: MeshManager
    let auth: AuthManager
    nonisolated var id: String { slot }

    init(_ slot: String) {
        self.slot = slot
        mesh = MeshManager(slot: slot)
        auth = AuthManager(slot: slot)
        mesh.onlineRelay.onSessionEnded = { [weak self] banned in
            guard let self = self else { return }
            if CallCenter.shared.mesh === self.mesh { CallCenter.shared.hangUp() }
            if Accounts.shared.current === self { GroupCall.shared.leave() }
            self.mesh.signOut()
            self.auth.logout()
            self.auth.isBanned = banned
            self.auth.statusMessage = banned ? "" : "Сессия закончилась, войди снова"
            if Accounts.shared.current !== self {
                Accounts.shared.current.mesh.notice = "Сессия одного из аккаунтов закончилась"
                Accounts.shared.leave(self)
            }
        }
        mesh.onlineRelay.onLinked = { [weak self] in
            Task { guard let self = self else { return }; await self.auth.refreshSession(self.mesh.crypto); if !self.auth.waitsForLink { self.mesh.linked() } }
        }
        mesh.onSignedOn = { [weak self] in
            Task { guard let self = self else { return }; if await self.auth.refreshSession(self.mesh.crypto) { self.mesh.onlineRelay.reopen() } }
        }
        if mesh.onlineRelay.isConnected { mesh.onSignedOn?() }
        CallCenter.shared.listen(mesh)
    }

    /// After a sign-in or a registration
    func entered(_ me: SignedIn) {
        let user = me.username, mesh = mesh
        mesh.switchAccount(username: user)
        mesh.myName = me.name.isEmpty ? user : me.name
        mesh.myBio = me.bio
        mesh.myAvatar = me.avatar
        mesh.onlineRelay.fetchUserProfile(username: user) { profile in
            guard let profile = profile, mesh.myUsername == user else { return }
            mesh.myColor = profile.color ?? ""
            mesh.myAvatarPhotoData = profile.avatarImageData
        }
    }

    func signOut() {
        mesh.signOut()
        auth.signOut()
        Accounts.shared.leave(self)
    }
}

/// All of them stay connected at the same time, `current` is the one on the screen
@MainActor
final class Accounts: ObservableObject {
    static let shared = Accounts()
    static let limit = 3
    @Published private(set) var list: [Account]
    @Published private(set) var current: Account
    /// The account whose other device asks to be let in
    @Published var asked: Account?
    private var watching: [String: AnyCancellable] = [:]

    private init() {
        var slots: [String] = []
        for slot in Slot.all.prefix(Self.limit) where !slots.contains(slot) { slots.append(slot) }
        let all = (slots.isEmpty ? [""] : slots).map { Account($0) }
        list = all
        current = all.first { $0.slot == Slot.current } ?? all[0]
        Slot.current = current.slot
        Slot.meshes = all.map { $0.mesh }
        CallCenter.shared.shown = current.mesh
        for account in all where account.auth.isAuthenticated { remember(account.slot, account.auth.email) }
        all.forEach(watch)
    }

    private func watch(_ account: Account) {
        watching[account.slot] = account.mesh.$linkRequest.sink { [weak self, weak account] request in
            guard let self = self, let account = account else { return }
            if request != nil { self.asked = account } else if self.asked === account { self.asked = nil }
        }
    }

    private func keep(_ next: [Account], _ shown: Account) {
        let gone = list.filter { old in !next.contains { $0 === old } }
        Slot.all = next.map { $0.slot }
        Slot.current = shown.slot
        Slot.meshes = next.map { $0.mesh }
        for account in next where watching[account.slot] == nil || !list.contains(where: { $0 === account }) { watch(account) }
        list = next
        current = shown
        CallCenter.shared.shown = shown.mesh
        for old in gone {
            if !next.contains(where: { $0.slot == old.slot }) { watching[old.slot] = nil }
            if asked === old { asked = nil }
            old.mesh.close()
        }
    }

    func select(_ account: Account) {
        guard account !== current, list.contains(where: { $0 === account }) else { return }
        guard !CallCenter.shared.isBusy, !GroupCall.shared.isBusy else { return current.mesh.notice = "Сначала заверши звонок" }
        current.mesh.voiceAndNotify.stopPlaying()
        current.mesh.activeChatId = nil
        GroupCall.shared.forget() // the other account may be in the same groups
        // An account that was never signed in is not worth keeping
        keep(list.filter { $0.auth.isAuthenticated || $0 === account }, account)
    }

    func add() {
        guard list.count < Self.limit else { return }
        guard !CallCenter.shared.isBusy, !GroupCall.shared.isBusy else { return current.mesh.notice = "Сначала заверши звонок" }
        let next = Account(fresh())
        list.append(next)
        watch(next)
        select(next)
    }

    /// After signing out: the next account, or the sign-in form when this was the only one
    func leave(_ account: Account) {
        let rest = list.filter { $0 !== account }
        guard !rest.isEmpty, rest.count < list.count else { return }
        keep(rest, current === account ? rest[0] : current)
    }

    func of(_ slot: String?) -> Account? { list.first { $0.slot == slot ?? "" } }

    // MARK: Where the things of an account are, also after it signed out. Only a fingerprint of the address is written down

    private static let homesKey = "pulse_homes"
    private var homes: [String: String] {
        get { UserDefaults.standard.dictionary(forKey: Self.homesKey) as? [String: String] ?? [:] }
        set { UserDefaults.standard.set(newValue, forKey: Self.homesKey) }
    }
    private func fresh() -> String { String(UUID().uuidString.prefix(8)).lowercased() }
    private func home(_ mail: String) -> String {
        SHA256.hash(data: Data(mail.trimmingCharacters(in: .whitespaces).lowercased().utf8)).map { String(format: "%02x", $0) }.joined()
    }

    func remember(_ slot: String, _ mail: String) {
        guard !mail.isEmpty else { return }
        var next = homes.filter { $0.value != slot }
        next[home(mail)] = slot
        homes = next
    }

    /// The account that will sign in with `mail`. Nil when it is open already, then it is shown
    func homeFor(_ mail: String) -> Account? {
        if let open = list.first(where: { $0.auth.isAuthenticated && $0.auth.email.lowercased() == mail.lowercased() }) {
            select(open)
            current.mesh.notice = "Этот аккаунт уже добавлен"
            return nil
        }
        let here = current
        let slot = homes[home(mail)] ?? (homes.values.contains(here.slot) ? fresh() : here.slot)
        if slot == here.slot { return here }
        let next = of(slot) ?? Account(slot)
        var all: [Account] = []
        for account in list.map({ $0 === here ? next : $0 }) where !all.contains(where: { $0 === account }) { all.append(account) }
        keep(all, next)
        return next
    }
}

/// Every account of this phone. All of them get messages, a tap shows another one
struct AccountList: View {
    @ObservedObject private var accounts = Accounts.shared

    var body: some View {
        CardGroup {
            if accounts.list.count > 1 { ForEach(accounts.list.filter { $0.auth.isAuthenticated }) { AccountRow(account: $0, mesh: $0.mesh) } }
            if accounts.list.count < Accounts.limit { Button { accounts.add() } label: { CardRow(title: "Добавить аккаунт", icon: "person.badge.plus") } }
        }
    }
}

private struct AccountRow: View {
    let account: Account
    @ObservedObject var mesh: MeshManager

    var body: some View {
        let here = Accounts.shared.current === account
        let unread = mesh.rooms.filter { room in mesh.peerUsername(room.id).map { !mesh.isMuted($0) } ?? false }.reduce(0) { $0 + ($1.unread ?? 0) }
        Button { Accounts.shared.select(account) } label: {
            HStack(spacing: 12) {
                Avatar(name: mesh.myName, tone: mesh.myTone, photo: mesh.myAvatarPhotoData, size: 40)
                VStack(alignment: .leading, spacing: 2) {
                    Text(mesh.myName).foregroundColor(.ink).lineLimit(1)
                    Text("@\(mesh.myUsername)").font(.footnote).foregroundColor(.quiet).lineLimit(1)
                }
                Spacer()
                if here { Image(systemName: "checkmark").foregroundColor(.brand).accessibilityLabel("Открыт сейчас") }
                else if unread > 0 { Text(unread > 99 ? "99+" : "\(unread)").fontWeight(.semibold).foregroundColor(.brand) }
            }
            .padding(.horizontal, 18).frame(minHeight: 60).contentShape(Rectangle())
        }
        .buttonStyle(.plain).disabled(here)
    }
}
