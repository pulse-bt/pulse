import Foundation
import SwiftUI
import Combine

final class MeshManager: NSObject, ObservableObject {
    @Published var myId: String
    @Published var myName: String {
        didSet { own.set(myName, forKey: "pulse_name") }
    }
    @Published var myUsername: String {
        didSet { own.set(myUsername, forKey: "pulse_username") }
    }
    @Published var extraUsernames: [String] {
        didSet { own.set(extraUsernames, forKey: "pulse_extra_usernames") }
    }
    @Published var myBio: String {
        didSet { own.set(myBio, forKey: "pulse_bio") }
    }
    @Published var myAvatar: String {
        didSet { own.set(myAvatar, forKey: "pulse_avatar") }
    }
    @Published var myAvatarPhotoData: Data? {
        didSet { own.set(myAvatarPhotoData, forKey: "pulse_avatar_photo") }
    }
    @Published var myColor: String {
        didSet { own.set(myColor, forKey: "pulse_color") }
    }
    @Published var defaultTTL: TTLOption = .off
    @Published var soundEnabled: Bool {
        didSet { UserDefaults.standard.set(soundEnabled, forKey: "pulse_sound") }
    }
    @Published var hapticsEnabled: Bool {
        didSet { UserDefaults.standard.set(hapticsEnabled, forKey: "pulse_haptics") }
    }
    @Published var photoQuality: Int { // 0 = Эконом, 1 = Стандарт, 2 = Высокое
        didSet { UserDefaults.standard.set(photoQuality, forKey: "pulse_photo_quality") }
    }
    @Published var rooms: [ChatRoom] = []
    @Published var messagesByChat: [String: [ChatMessage]] = [:]

    // Online chat state (see OnlineChat.swift)
    @Published var profiles: [String: RemoteUserProfile] = [:]
    @Published var typingUntil: [String: Date] = [:]
    @Published var transfers: [String: Double] = [:] // message id: 0...1
    @Published var notice: String?
    @Published var openRequest: String? // a chat to show, from a notification
    var jump: String? // a message found by the search, to be shown when its chat opens
    @Published var ownStickers: [URL] = [] // see StickerMaker.swift
    @Published var linkRequest: LinkRequest?
    @Published var deviceCount = 1 { didSet { own.set(deviceCount, forKey: "pulse_devices") } }
    var heldGroups: Set<String> = []
    @Published var myBadges: [Badge] = []
    @Published var myBadge: Badge?
    var onSignedOn: (() -> Void)?
    var transferTasks: [String: Task<Void, Never>] = [:]
    var activeChatId: String? { didSet { if activeChatId == nil { DispatchQueue.main.async { self.joinRenamed() } } } }
    var outbox: [OutboxItem] = []
    var profileLoadedAt: [String: Date] = [:]
    var keyWaiters: [String: [(Bool) -> Void]] = [:]
    var inFlight: Set<String> = []
    var processing: Set<String> = []
    var handledIds: Set<String> = []
    private var forwarding: Set<AnyCancellable> = []
    private var pendingSave: DispatchWorkItem?
    private let saveQueue = DispatchQueue(label: "pulse.history")

    let crypto: CryptoHelper
    let voiceAndNotify: VoiceAndNotifyManager
    let onlineRelay: OnlineRelayManager

    private struct PersistedStore: Codable {
        let rooms: [ChatRoom]
        let messages: [String: [ChatMessage]]
        var outbox: [OutboxItem]? = nil
        var profiles: [String: RemoteUserProfile]? = nil
    }

    private var storeURL: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
            .appendingPathComponent(myUsername.isEmpty ? "pulse_history.json" : "pulse_history_\(myUsername.lowercased()).json")
    }

    private var cleanupTimer: Timer?

    let slot: String
    /// Names, blocks, privacy and the profile of this account
    var own: UserDefaults { Slot.defaults(slot) }
    var token: String { Slot.token(slot) ?? "" }
    private var closed = false

    /// The account leaves the phone. The chats stay in their file
    func close() {
        saveHistory(now: true)
        saveQueue.sync {}
        closed = true
        onlineRelay.disconnect()
        transferTasks.values.forEach { $0.cancel() }
        cleanupTimer?.invalidate()
    }

    init(slot: String = "") {
        self.slot = slot
        crypto = CryptoHelper(slot: slot)
        onlineRelay = OnlineRelayManager(slot: slot)
        voiceAndNotify = VoiceAndNotifyManager()
        let own = Slot.defaults(slot)
        let savedId = UserDefaults.standard.string(forKey: "pulse_id") ?? UUID().uuidString.prefix(8).lowercased()
        UserDefaults.standard.set(savedId, forKey: "pulse_id")
        self.myId = String(savedId)
        self.myName = own.string(forKey: "pulse_name") ?? UIDevice.current.name
        self.myUsername = own.string(forKey: "pulse_username") ?? ""
        self.extraUsernames = own.stringArray(forKey: "pulse_extra_usernames") ?? []
        self.myBio = own.string(forKey: "pulse_bio") ?? ""
        self.myAvatar = own.string(forKey: "pulse_avatar") ?? "⚡️"
        self.myAvatarPhotoData = own.data(forKey: "pulse_avatar_photo")
        self.myColor = own.string(forKey: "pulse_color") ?? ""
        self.soundEnabled = UserDefaults.standard.object(forKey: "pulse_sound") as? Bool ?? true
        self.hapticsEnabled = UserDefaults.standard.object(forKey: "pulse_haptics") as? Bool ?? true
        self.photoQuality = UserDefaults.standard.object(forKey: "pulse_photo_quality") as? Int ?? 1

        self._deviceCount = Published(initialValue: max(1, own.integer(forKey: "pulse_devices")))
        super.init()
        voiceAndNotify.owner = { [weak self] in self.map { ($0.slot, $0.myUsername) } ?? ("", "") }

        // Screens watch this object, so pass on changes of the two objects inside it
        onlineRelay.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &forwarding)
        voiceAndNotify.objectWillChange.sink { [weak self] _ in self?.objectWillChange.send() }.store(in: &forwarding)

        loadHistory()
        setupOnlineRelay()
        startCleanupTimer()
    }

    func openOnlineChat(username: String) -> ChatRoom {
        let clean = username.trimmingCharacters(in: CharacterSet(charactersIn: "@ ")).lowercased()
        let chatId = "online_\(clean)"
        if let existing = rooms.first(where: { $0.id == chatId }) {
            return existing
        }
        let room = ChatRoom(
            id: chatId,
            title: "@\(clean)",
            avatar: "🌐",
            isGroup: false,
            memberIds: [chatId],
            lastMessageText: "Нет сообщений",
            lastMessageDate: Date(),
            supportsPhotos: true
        )
        rooms.insert(room, at: 0)
        saveHistory()
        return room
    }

    private func loadHistory() {
        // Before 6.0 every account shared one file; hand it to the account that is signed in now
        let shared = storeURL.deletingLastPathComponent().appendingPathComponent("pulse_history.json")
        if shared != storeURL, !FileManager.default.fileExists(atPath: storeURL.path) {
            try? FileManager.default.moveItem(at: shared, to: storeURL)
        }
        let store = (try? Data(contentsOf: storeURL)).flatMap { try? JSONDecoder().decode(PersistedStore.self, from: $0) }
        rooms = store?.rooms ?? []
        messagesByChat = store?.messages ?? [:]
        if store != nil, store?.outbox == nil {
            // History from before 6.0: "sending" there often meant delivered, so do not send weeks-old messages again
            for (chatId, list) in messagesByChat where peerUsername(chatId) != nil {
                messagesByChat[chatId] = list.map { msg in
                    var copy = msg
                    if copy.isFromMe && copy.status == .sending { copy.status = .sent }
                    return copy
                }
            }
        }
        outbox = store?.outbox ?? []
        profiles = store?.profiles ?? [:]
        handledIds = Set(messagesByChat.values.joined().map(\.id))
        ensureSaved()
        loadStickers()
    }

    /// Writes are batched. `now` skips the wait; `done` reports whether the file is on disk.
    func saveHistory(now: Bool = false, done: ((Bool) -> Void)? = nil) {
        guard !closed else { return }
        pendingSave?.cancel()
        let work = DispatchWorkItem { [weak self] in
            guard let self = self else { return }
            let store = PersistedStore(rooms: self.rooms, messages: self.messagesByChat, outbox: self.outbox, profiles: self.profiles)
            let url = self.storeURL
            self.saveQueue.async {
                var saved = false
                if let data = try? JSONEncoder().encode(store) {
                    saved = (try? data.write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])) != nil
                }
                if let done = done { DispatchQueue.main.async { done(saved) } }
            }
        }
        if now {
            pendingSave = nil
            work.perform()
        } else {
            pendingSave = work
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.4, execute: work)
        }
    }

    /// Called after sign-in or a username change.
    func switchAccount(username: String) {
        let clean = OnlineRelayManager.clean(username)
        if clean != myUsername.lowercased() {
            saveHistory(now: true)
            saveQueue.sync {}
            myUsername = clean
            loadHistory()
        }
        onlineRelay.connect(username: clean)
    }

    /// The server knows which extra names lead to this account
    func loadExtraNames() {
        let me = myUsername
        guard !me.isEmpty else { return }
        onlineRelay.fetchUserProfile(username: me) { [weak self] profile in
            guard let self = self, let profile = profile, self.myUsername == me else { return }
            self.extraUsernames = profile.extra_usernames ?? []
            self.myBadges = profile.allBadges
            self.myBadge = profile.shownBadge
            if let hides = profile.hide_seen { own.set(hides, forKey: Pref.unseen) }
        }
    }

    func showBadge(_ badge: Badge) {
        let old = myBadge
        myBadge = badge
        Task { @MainActor in
            if let error = await API.call("PUT", "/api/profile", ["badge": badge.rawValue], token: token).error { myBadge = old; notice = error }
        }
    }

    /// This device was let into the account
    func linked() { onlineRelay.reconnectIfNeeded(); onlineRelay.connect(username: myUsername) }

    func countDevices() {
        Task { @MainActor in
            if let list = await API.call("GET", "/api/sessions", token: token).json as? [[String: Any]] { deviceCount = list.filter { $0["linked"] as? Bool != false }.count }
        }
    }

    /// After the account is deleted nothing of it stays on this phone
    func eraseAccount() {
        clearAllHistory()
        let file = storeURL, stickers = stickerFolder
        signOut()
        saveQueue.sync {}
        try? FileManager.default.removeItem(at: file)
        try? FileManager.default.removeItem(at: stickers)
        Walls.of(slot).erase()
    }

    func renameAccount(to username: String) {
        let clean = OnlineRelayManager.clean(username)
        guard clean != myUsername.lowercased() else { return }
        saveHistory(now: true)
        saveQueue.sync {}
        let old = storeURL, oldStickers = stickerFolder, oldName = myUsername
        myUsername = clean
        try? FileManager.default.removeItem(at: storeURL)
        try? FileManager.default.moveItem(at: old, to: storeURL)
        try? FileManager.default.moveItem(at: oldStickers, to: stickerFolder)
        loadStickers()
        tellGroupsNewName(oldName)
        onlineRelay.connect(username: clean)
    }

    /// The history file stays on the phone and opens again only for the same account.
    func signOut() {
        onlineRelay.disconnect()
        saveHistory(now: true)
        saveQueue.sync {}
        myUsername = ""
        myBadges = []
        myBadge = nil
        deviceCount = 1
        linkRequest = nil
        extraUsernames = []
        transferTasks.values.forEach { $0.cancel() }
        myName = UIDevice.current.name
        myBio = ""
        myColor = ""
        myAvatarPhotoData = nil
        rooms = []
        ownStickers = []
        messagesByChat = [:]
        outbox = []
        inFlight = []
        processing = []
        handledIds = []
        profiles = [:]
        profileLoadedAt = [:]
        typingUntil = [:]
        activeChatId = nil
    }

    private func startCleanupTimer() {
        cleanupTimer = Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] _ in
            self?.purgeExpiredMessages()
        }
    }

    private func purgeExpiredMessages() {
        let now = Date()
        for (user, until) in typingUntil where until < now { typingUntil[user] = nil }
        for (chatId, list) in messagesByChat {
            let filtered = list.filter { msg in
                if let exp = msg.expiresAt {
                    return exp > now
                }
                return true
            }
            if filtered.count != list.count {
                let dusty = list.filter { !filtered.contains($0) }.map { Dust.crumble($0.id) }.contains(true)
                withAnimation(dusty ? .soft(0.42).delay(0.25) : nil) { messagesByChat[chatId] = filtered }
                forget(list.filter { !filtered.contains($0) })
                refreshPreview(chatId)
                saveHistory()
            }
        }
    }

    // MARK: - Rooms

    func letIn(_ chatId: String) {
        guard let i = rooms.firstIndex(where: { $0.id == chatId }) else { return }
        rooms[i].asks = nil
        saveHistory()
    }

    /// Also on the phone of the other person
    func clearForBoth(chatId: String) {
        clearChat(chatId: chatId)
        if let user = peerUsername(chatId), !Self.isGroupKey(user) { sendControl(Envelope(k: "clear"), to: user) }
    }

    /// What photos, voice messages and files of a chat take on this phone
    func size(of chatId: String) -> Int {
        (messagesByChat[chatId] ?? []).reduce(0) { sum, msg in
            let file = msg.localFile.flatMap { try? $0.resourceValues(forKeys: [.fileSizeKey]).fileSize } ?? 0
            return sum + file + (msg.imageData?.count ?? 0) + (msg.audioData?.count ?? 0) + (msg.preview?.count ?? 0)
        }
    }

    /// Videos, circles and files. They can be loaded again while the server keeps them
    func dropFiles(_ chatId: String) {
        for msg in messagesByChat[chatId] ?? [] where msg.file != nil && msg.ready == true && msg.status != .sending { dropFile(msg) }
        objectWillChange.send()
    }

    func hideSeen(_ on: Bool) {
        own.set(on, forKey: Pref.unseen)
        Task { @MainActor in
            if let error = await API.call("PUT", "/api/profile", ["hide_seen": on], token: token).error {
                own.set(!on, forKey: Pref.unseen)
                notice = error
            }
        }
    }

    func clearChat(chatId: String) {
        forget(messagesByChat[chatId] ?? [])
        messagesByChat[chatId] = []
        if let idx = rooms.firstIndex(where: { $0.id == chatId }) {
            rooms[idx].lastMessageText = "Чат очищен"
        }
        saveHistory()
    }

    func deleteRoom(chatId: String) {
        if let key = peerUsername(chatId), Self.isGroupKey(key) { leaveGroup(key) }
        forget(messagesByChat[chatId] ?? [])
        rooms.removeAll { $0.id == chatId }
        messagesByChat.removeValue(forKey: chatId)
        ensureSaved()
        saveHistory()
    }

    func sendVoice(_ clip: VoiceClip, in chatId: String, ttl: TTLOption? = nil, replyTo: ChatMessage? = nil) {
        let audioData = clip.data
        var msg = onlineMessage(chatId, text: "Голосовое сообщение", audio: audioData, ttl: ttl)
        msg.duration = clip.duration
        msg.waveform = clip.waveform
        msg.replyToId = replyTo?.id
        msg.replyText = replyTo?.text
        appendMessage(msg)
        transmit(msg)
    }

    // MARK: - Sending Messages

    func sendText(_ text: String, in chatId: String, ttl: TTLOption? = nil, replyTo: ChatMessage? = nil, hush: Bool = false) {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        var msg = onlineMessage(chatId, text: trimmed, ttl: ttl)
        msg.hush = hush ? true : nil
        msg.replyToId = replyTo?.id
        msg.replyText = replyTo.map { String(Marks.plain($0.text).prefix(120)) }
        appendMessage(msg)
        transmit(msg)
    }

    func exportHistoryData() -> Data? {
        let store = PersistedStore(rooms: rooms, messages: messagesByChat)
        return try? JSONEncoder().encode(store)
    }

    func importHistoryData(_ data: Data) {
        guard let store = try? JSONDecoder().decode(PersistedStore.self, from: data) else { return }
        self.rooms = store.rooms
        self.messagesByChat = store.messages
        ensureSaved()
        handledIds.formUnion(store.messages.values.joined().map(\.id))
        saveHistory(now: true)
    }

    func clearAllHistory() {
        forget(Array(messagesByChat.values.joined()))
        rooms.removeAll()
        messagesByChat.removeAll()
        saveHistory()
    }

    func compressImage(_ data: Data) -> Data {
        guard let img = UIImage(data: data) else { return data }
        let maxDim: CGFloat = photoQuality == 0 ? 480 : (photoQuality == 1 ? 800 : 1280)
        let quality: CGFloat = photoQuality == 0 ? 0.45 : (photoQuality == 1 ? 0.65 : 0.85)
        let scale = min(1.0, maxDim / max(img.size.width, img.size.height))
        let newSize = CGSize(width: img.size.width * scale, height: img.size.height * scale)
        UIGraphicsBeginImageContextWithOptions(newSize, true, 1.0)
        img.draw(in: CGRect(origin: .zero, size: newSize))
        let resized = UIGraphicsGetImageFromCurrentImageContext()
        UIGraphicsEndImageContext()
        return resized?.jpegData(compressionQuality: quality) ?? data
    }

    func sendPhoto(_ imageData: Data, in chatId: String, ttl: TTLOption? = nil, replyTo: ChatMessage? = nil, caption: String = "", hush: Bool = false, album: String? = nil) {
        let compressed = compressImage(imageData)
        var msg = onlineMessage(chatId, text: caption.isEmpty ? "Фото" : caption, image: compressed, ttl: ttl)
        msg.hush = hush ? true : nil
        msg.album = album
        msg.replyToId = replyTo?.id
        msg.replyText = replyTo.map { String(Marks.plain($0.text).prefix(120)) }
        appendMessage(msg)
        transmit(msg)
    }

    func refreshPreview(_ chatId: String) {
        guard let i = rooms.firstIndex(where: { $0.id == chatId }) else { return }
        rooms[i].lastMessageText = messagesByChat[chatId]?.last?.text ?? "Нет сообщений"
    }

    func appendMessage(_ msg: ChatMessage) {
        if msg.isFromMe, let i = rooms.firstIndex(where: { $0.id == msg.chatId }), rooms[i].asks == true { rooms[i].asks = nil } // an answer lets the person in
        var list = messagesByChat[msg.chatId] ?? []
        if !list.contains(where: { $0.id == msg.id }) {
            list.append(msg)
            messagesByChat[msg.chatId] = list
        }
        if let idx = rooms.firstIndex(where: { $0.id == msg.chatId }) {
            rooms[idx].lastMessageText = msg.text
            rooms[idx].lastMessageDate = msg.timestamp
        }
        saveHistory()
    }
}
