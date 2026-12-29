import Foundation
import SwiftUI
import UIKit

/// What travels inside an end-to-end encrypted "E2E2:" payload. Shared with Android.
struct Envelope: Codable {
    var k: String              // text, photo, voice, video, circle, file, sticker, call, poll, read, edit, del, react, vote, pin, group, leave, renamed
    var x: String? = nil       // text, or the emoji of a reaction
    var d: String? = nil       // base64 media
    var r: String? = nil       // id of the message this one refers to
    var rt: String? = nil      // quoted text
    var ids: [String]? = nil   // read message ids
    var ttl: Int? = nil
    var dur: Double? = nil
    var w: [Int]? = nil        // waveform, 0...100
    var fwd: String? = nil     // original author of a forwarded message
    var f: MediaInfo? = nil    // where the encrypted file is and its key
    var th: String? = nil      // base64 JPEG preview
    var s: Int? = nil          // sticker number, or the chosen answer of a poll
    var o: [String]? = nil     // answers of a poll
    var kp: Int? = nil         // 1: do not remove the file from the server after downloading
    var g: String? = nil       // the group this belongs to
    var m: [String]? = nil     // members of the group
    var a: [String]? = nil     // its admins
    var to: String? = nil      // copy for my other devices: the chat, a username or "#group"
    var mid: String? = nil     // ... and the id of the message there
    var q: Int? = nil          // 1: arrives without a sound
    var al: String? = nil      // photos sent together have the same one
}

/// Edits, reactions and read marks that still have to reach the server.
struct OutboxItem: Codable {
    let id: String
    let to: String
    let envelope: Envelope
    var chat: String? = nil // the envelope is made from the message `envelope.mid` of this chat when it is sent
}

extension MeshManager {
    static let onlinePrefix = "online_"

    func peerUsername(_ chatId: String) -> String? {
        chatId.hasPrefix(Self.onlinePrefix) ? String(chatId.dropFirst(Self.onlinePrefix.count)) : nil
    }

    func isMuted(_ username: String) -> Bool {
        let store = UserDefaults.standard, name = username.lowercased(), until = store.double(forKey: "pulse_until_\(name)")
        return store.bool(forKey: "pulse_mute_\(name)") && (until == 0 || until > Date().timeIntervalSince1970)
    }
    func isBlocked(_ username: String) -> Bool { UserDefaults.standard.bool(forKey: "pulse_block_\(username.lowercased())") }
    var blockedNames: [String] {
        UserDefaults.standard.dictionaryRepresentation().compactMap { $0.key.hasPrefix("pulse_block_") && $0.value as? Bool == true ? String($0.key.dropFirst(12)) : nil }.sorted()
    }
    /// Zero hours: until it is switched back on
    func setMuted(_ value: Bool, _ username: String, hours: Double = 0) {
        UserDefaults.standard.set(value && hours > 0 ? Date().timeIntervalSince1970 + hours * 3600 : 0, forKey: "pulse_until_\(username.lowercased())")
        UserDefaults.standard.set(value, forKey: "pulse_mute_\(username.lowercased())")
        objectWillChange.send()
    }
    /// Blocks the person, not the name: every name known to have the same key goes together
    func setBlocked(_ value: Bool, _ username: String) {
        flagBlocked(value, username)
        if let key = profiles[username]?.public_key, !key.isEmpty {
            for (name, person) in profiles where person.public_key == key && name != myUsername { flagBlocked(value, name) }
        }
        if value { pump(username) }
        objectWillChange.send()
    }
    private func flagBlocked(_ value: Bool, _ username: String) { UserDefaults.standard.set(value, forKey: "pulse_block_\(username.lowercased())") }

    /// A blocked person who took another name stays blocked
    private func keepBlocked(_ username: String) {
        guard let key = profiles[username]?.public_key, !key.isEmpty, username != myUsername, !isBlocked(username) else { return }
        guard profiles.contains(where: { $0.value.public_key == key && isBlocked($0.key) }) else { return }
        flagBlocked(true, username)
        objectWillChange.send()
    }

    func refused(_ chatId: String) -> Bool {
        guard let user = peerUsername(chatId), isBlocked(user) else { return false }
        notice = "Контакт заблокирован. Сначала разблокируй"
        return true
    }

    func setupOnlineRelay() {
        onlineRelay.onConnected = { [weak self] in
            self?.onSignedOn?()
            self?.countDevices()
            self?.resendUnsent()
            self?.resumeTransfers()
            self?.findRenamed()
            PushManager.shared.start()
        }
        onlineRelay.onMessageReceived = { [weak self] id, from, body in self?.receiveOnline(id: id, from: from, body: body) }
        onlineRelay.onDelivered = { [weak self] id in self?.raiseStatus(of: [id], to: .delivered) }
        onlineRelay.onUndelivered = { [weak self] id in self?.markUndelivered(id) }
        onlineRelay.onLinkRequest = { [weak self] in self?.linkRequest = $0 }
        Net.shared.onChange = { [weak self] in self?.onlineRelay.reopen() }
        onlineRelay.onTyping = { [weak self] from in
            guard let self = self, !self.isBlocked(from) else { return }
            self.typingUntil[from] = Date().addingTimeInterval(5)
        }
        if !myUsername.isEmpty { onlineRelay.connect(username: myUsername) }
    }

    // MARK: Keys

    /// Loads the peer's profile and key. Callers for one peer are served in order, so messages keep their order.
    func withPeer(_ username: String, refresh: Bool = false, _ done: @escaping (Bool) -> Void) {
        if Self.isGroupKey(username) { return done(true) }
        let fresh = profileLoadedAt[username].map { Date().timeIntervalSince($0) < 300 } ?? false
        if !refresh, fresh, keyWaiters[username] == nil, crypto.hasECDHKey(for: username) {
            done(true)
            return
        }
        if keyWaiters[username] != nil {
            keyWaiters[username]?.append(done)
            return
        }
        keyWaiters[username] = [done]
        onlineRelay.fetchUserProfile(username: username) { [weak self] profile in
            guard let self = self else { return }
            if let profile = profile {
                let before = self.profiles[username]?.public_key
                self.profiles[username] = profile
                if let before = before, !before.isEmpty, let now = profile.public_key, !now.isEmpty, before != now { self.noteNewKey(username) }
                self.profileLoadedAt[username] = Date()
                if let key = profile.public_key, !key.isEmpty {
                    _ = self.crypto.deriveSharedKey(peerId: username, remotePublicKeyBase64: key)
                }
                self.keepBlocked(username)
            }
            let ready = self.crypto.hasECDHKey(for: username)
            while let next = self.keyWaiters[username]?.first {
                self.keyWaiters[username]?.removeFirst()
                next(ready)
            }
            self.keyWaiters[username] = nil
            if let profile = profile, profile.username != username { self.joinRenamed() }
        }
    }

    /// Two chats with one key may be one person who took another name: ask the server where the names lead
    func findRenamed() {
        let names = rooms.compactMap { peerUsername($0.id) }.filter { !Self.isGroupKey($0) && profiles[$0]?.public_key?.isEmpty == false }
        for same in Dictionary(grouping: names, by: { profiles[$0]?.public_key }).values where same.count > 1 {
            same.forEach { withPeer($0, refresh: true) { _ in } }
        }
    }

    /// The server says whose the old name was, the key says that it is the same person. Then both chats become one
    func joinRenamed() {
        for room in rooms {
            guard let old = peerUsername(room.id), !Self.isGroupKey(old), let person = profiles[old], let key = person.public_key, !key.isEmpty else { continue }
            let new = person.username
            guard !new.isEmpty, new != old, new != myUsername else { continue }
            if let other = profiles[new]?.public_key, !other.isEmpty, other != key { continue }
            if activeChatId == room.id { continue } // tried again when the chat closes
            let calls = CallCenter.shared, before = messagesByChat[room.id] ?? []
            if inFlight.contains(old) || calls.isBusy && calls.user == old || before.contains(where: { transferTasks[$0.id] != nil }) {
                DispatchQueue.main.asyncAfter(deadline: .now() + 3) { [weak self] in self?.joinRenamed() }
                continue
            }
            if profiles[new] == nil { profiles[new] = person }
            _ = crypto.deriveSharedKey(peerId: new, remotePublicKeyBase64: key)
            let chatId = openOnlineChat(username: new).id
            var known = Set<String>()
            messagesByChat[chatId] = (before + (messagesByChat[chatId] ?? [])).filter { known.insert($0.id).inserted }.map { msg in
                var moved = msg
                moved.chatId = chatId
                if msg.senderId == room.id { moved.senderId = chatId }
                return moved
            }.sorted { $0.timestamp < $1.timestamp }
            messagesByChat[room.id] = nil
            if let i = rooms.firstIndex(where: { $0.id == chatId }) {
                rooms[i].unread = (rooms[i].unread ?? 0) + (room.unread ?? 0)
                if room.pinned == true { rooms[i].pinned = true }
                if room.asks != true { rooms[i].asks = nil }
                rooms[i].draft = rooms[i].draft ?? room.draft
                rooms[i].pinnedId = rooms[i].pinnedId ?? room.pinnedId
            }
            rooms.removeAll { $0.id == room.id }
            outbox = outbox.map { item in
                var envelope = item.envelope
                if envelope.to == old { envelope.to = new }
                return OutboxItem(id: item.id, to: item.to == old ? new : item.to, envelope: envelope, chat: item.chat == room.id ? chatId : item.chat)
            }
            Walls.shared.move(room.id, chatId)
            if isMuted(old) {
                let until = UserDefaults.standard.double(forKey: "pulse_until_\(old)")
                setMuted(false, old)
                setMuted(true, new)
                UserDefaults.standard.set(until, forKey: "pulse_until_\(new)")
            }
            if let nick = Nick.of(old) { Nick.set(old, ""); Nick.set(new, nick) }
            if let timer = UserDefaults.standard.object(forKey: "pulse_timer_\(room.id)") {
                UserDefaults.standard.set(timer, forKey: "pulse_timer_\(chatId)")
                UserDefaults.standard.removeObject(forKey: "pulse_timer_\(room.id)")
            }
            if isBlocked(old) { flagBlocked(false, old); flagBlocked(true, new) }
            for group in rooms.compactMap({ peerUsername($0.id) }) where Self.isGroupKey(group) { memberRenamed(old, to: new, group) }
            profiles[old] = nil // somebody else may take the name one day
            profileLoadedAt[old] = nil
            addNote(chatId, "@\(old) теперь @\(new)")
            saveHistory(now: true)
            pump(new)
        }
    }

    /// A new phone, or somebody else behind the same name: the person should know before writing on
    private func noteNewKey(_ username: String) {
        let chatId = Self.onlinePrefix + username
        guard messagesByChat[chatId]?.isEmpty == false else { return }
        addNote(chatId, "Ключ шифрования сменился: у собеседника новый телефон или это другой человек. Сравни коды в профиле")
    }

    func addNote(_ chatId: String, _ text: String, id: String = UUID().uuidString) {
        var note = ChatMessage(id: id, chatId: chatId, senderId: chatId, senderName: "", text: text, imageData: nil, timestamp: Date(), isFromMe: false, status: .read, ttlSeconds: 0, expiresAt: nil)
        note.kind = "note"
        appendMessage(note)
    }

    /// Written by the caller into both chats
    func logCall(_ username: String, seconds: Double) {
        let chatId = openOnlineChat(username: username).id
        var msg = onlineMessage(chatId, text: seconds > 0 ? "Звонок" : "Звонок без ответа", ttl: .off)
        msg.kind = "call"
        msg.duration = seconds
        appendMessage(msg)
        transmit(msg)
    }

    // MARK: Sending

    func onlineMessage(_ chatId: String, text: String, image: Data? = nil, audio: Data? = nil, ttl: TTLOption?) -> ChatMessage {
        let seconds = (ttl ?? defaultTTL).rawValue
        return ChatMessage(
            id: UUID().uuidString, chatId: chatId, senderId: myId, senderName: myName, text: text,
            imageData: image, audioData: audio, timestamp: Date(), isFromMe: true, status: chatId == Self.savedId ? .read : .sending,
            ttlSeconds: seconds, expiresAt: seconds > 0 ? Date().addingTimeInterval(TimeInterval(seconds)) : nil
        )
    }

    func transmit(_ msg: ChatMessage) {
        guard let user = peerUsername(msg.chatId) else { return }
        if refused(msg.chatId) { return setStatus(msg.id, .failed) }
        if Self.isGroupKey(user) { sendToGroup(msg, user) } else { pump(user) }
    }

    /// Sends what waits for this person, strictly one by one, so the order never changes.
    /// Ids stay the same on a retry, so the server keeps a single copy.
    func pump(_ user: String) {
        guard !Self.isGroupKey(user), !inFlight.contains(user) else { return }
        if isBlocked(user) { // what waited for a blocked person is not sent; groups go on, and so does deleting
            (messagesByChat[Self.onlinePrefix + user] ?? []).filter { $0.isFromMe && $0.status == .sending }.forEach { setStatus($0.id, .failed) }
            outbox.removeAll { $0.to == user && $0.envelope.g == nil && $0.envelope.k != "del" }
        }
        let msg = messagesByChat[Self.onlinePrefix + user]?.first { $0.isFromMe && $0.status == .sending && !$0.waitsForUpload }
        let item = msg == nil ? outbox.first { $0.to == user } : nil
        guard let id = msg?.id ?? item?.id else { return }
        inFlight.insert(user)
        withPeer(user) { [weak self] ready in
            guard let self = self else { return }
            let drop = {
                if msg != nil { self.setStatus(id, .failed) }
                self.outbox.removeAll { $0.id == id && $0.to == user }
                if item?.chat != nil, !self.outbox.contains(where: { $0.id == id }), let chat = item?.chat, self.message(id, in: chat)?.status == .sending { self.setStatus(id, .failed) }
                self.saveHistory()
            }
            let next = {
                self.inFlight.remove(user)
                self.pump(user)
            }
            let later = {
                self.inFlight.remove(user)
                guard self.onlineRelay.isConnected else { return } // continues on reconnect
                DispatchQueue.main.asyncAfter(deadline: .now() + 5) { self.pump(user) }
            }
            guard ready else {
                if self.profileLoadedAt[user] != nil, (self.profiles[user]?.public_key ?? "").isEmpty { drop(); next() } else { later() }
                return
            }
            var payload: String?
            if let msg = msg {
                payload = self.payload(for: msg, to: user)
            } else if let item = item, let env = self.envelope(of: item), (self.profiles[user]?.proto ?? 1) >= (env.g == nil ? 2 : 3) { // an old app would show it as gibberish
                payload = self.seal(env, to: user)
            }
            guard let body = payload else { drop(); next(); return }
            self.onlineRelay.sendMessage(id: id, toUsername: user, payload: body, notify: msg != nil || item?.chat != nil && user != self.myUsername) { result in
                switch result {
                case .stored:
                    self.raiseStatus(of: [id], to: .sent)
                    self.outbox.removeAll { $0.id == id && $0.to == user }
                    if let msg = msg { self.copyToMyDevices(msg) }
                    self.saveHistory()
                    next()
                case .rejected:
                    drop()
                    next()
                case .offline:
                    later()
                }
            }
        }
    }

    private func envelope(for msg: ChatMessage) -> Envelope {
        var env = Envelope(k: "text", x: msg.text)
        if let image = msg.imageData { env = Envelope(k: "photo", x: msg.caption, d: image.base64EncodedString()) }
        if let audio = msg.audioData {
            env = Envelope(k: "voice", d: audio.base64EncodedString(), dur: msg.duration, w: msg.waveform)
        }
        if let kind = msg.kind { // versions 6.0 and 6.1 show the text
            env = Envelope(k: kind, x: kind == "call" ? ((msg.duration ?? 0) > 0 ? "Звонок" : "Пропущенный звонок") : kind == "poll" ? msg.text : "\(msg.text). Обнови Pulse, чтобы открыть", d: kind == "sticker" ? msg.imageData?.base64EncodedString() : nil, dur: msg.duration, f: msg.file, th: msg.preview?.base64EncodedString(), s: msg.sticker)
        }
        env.r = msg.replyToId
        env.rt = msg.replyText
        env.ttl = msg.ttlSeconds > 0 ? msg.ttlSeconds : nil
        env.fwd = msg.forwardedFrom
        env.q = msg.hush == true ? 1 : nil
        env.al = msg.album
        env.o = msg.options
        env.kp = msg.file != nil && (deviceCount > 1 || peerUsername(msg.chatId).map(Self.isGroupKey) == true) ? 1 : nil
        return env
    }

    private func envelope(of item: OutboxItem) -> Envelope? {
        guard let chat = item.chat else { return item.envelope }
        guard let id = item.envelope.mid, let msg = message(id, in: chat) else { return nil } // deleted meanwhile
        var env = envelope(for: msg)
        env.g = item.envelope.g
        env.to = item.envelope.to
        env.mid = env.to == nil ? nil : id
        return env
    }

    private func payload(for msg: ChatMessage, to user: String) -> String? {
        if (profiles[user]?.proto ?? 1) >= 2 {
            return seal(envelope(for: msg), to: user)
        }
        // Apps before 6.0 only understand these three formats
        let (prefix, data): (String, Data) = msg.audioData.map { ("E2E_VOICE:", $0) }
            ?? msg.imageData.map { ("E2E_PHOTO:", $0) }
            ?? ("E2E:", Data((msg.kind == nil ? msg.text : "\(msg.text). Обнови Pulse, чтобы открыть").utf8))
        return crypto.encryptOnline(data, peerId: user).map { prefix + $0.base64EncodedString() }
    }

    private func seal(_ envelope: Envelope, to user: String) -> String? {
        guard let json = try? JSONEncoder().encode(envelope),
              let cipher = crypto.encryptOnline(json, peerId: user) else { return nil }
        return "E2E2:" + cipher.base64EncodedString()
    }

    func sendControl(_ envelope: Envelope, to user: String) {
        if isBlocked(user), envelope.k != "del" { return } // no read marks for a blocked person either
        var envelope = envelope
        if Self.isGroupKey(user) {
            envelope.g = String(user.dropFirst())
            for member in groupPeers(user) { outbox.append(OutboxItem(id: UUID().uuidString, to: member, envelope: envelope)) }
        } else {
            outbox.append(OutboxItem(id: UUID().uuidString, to: user, envelope: envelope))
        }
        if deviceCount > 1 {
            envelope.to = user
            outbox.append(OutboxItem(id: UUID().uuidString, to: myUsername, envelope: envelope))
        }
        saveHistory()
        Set(outbox.map(\.to)).forEach(pump)
    }

    /// What I write here also appears on my other devices, sealed with my own key
    func copyToMyDevices(_ msg: ChatMessage) {
        guard deviceCount > 1, let key = peerUsername(msg.chatId), msg.ttlSeconds == 0 || msg.ttlSeconds >= 60 else { return }
        outbox.append(OutboxItem(id: UUID().uuidString, to: myUsername, envelope: Envelope(k: "ref", to: key, mid: msg.id), chat: msg.chatId))
        pump(myUsername)
    }

    private func resendUnsent() {
        for room in rooms where peerUsername(room.id).map(Self.isGroupKey) == true {
            messagesByChat[room.id]?.filter { $0.isFromMe && $0.status == .sending && !$0.waitsForUpload }.forEach(transmit)
        }
        let users = Set(rooms.compactMap { peerUsername($0.id) } + outbox.map(\.to))
        users.forEach(pump)
    }

    func retry(_ msg: ChatMessage) {
        if refused(msg.chatId) { return }
        if msg.file != nil { // the server may have dropped the old copy, so send a new one
            change(msg.id, in: msg.chatId) {
                $0.file = $0.file.map { MediaInfo(size: $0.size, name: $0.name, w: $0.w, h: $0.h) }
                $0.ready = nil
                if $0.ttlSeconds > 0 { $0.expiresAt = nil }
            }
        }
        setStatus(msg.id, .sending)
        if let user = peerUsername(msg.chatId) { profileLoadedAt[user] = nil }
        transmit(msg)
        message(msg.id, in: msg.chatId).map(upload)
    }

    // MARK: Receiving

    private func receiveOnline(id: String, from: String, body: String) {
        if handledIds.contains(id) {
            onlineRelay.acknowledge([id])
            return
        }
        guard !processing.contains(id) else { return }
        if isBlocked(from) {
            onlineRelay.acknowledge([id])
            return
        }
        processing.insert(id)
        guard let mark = body.firstIndex(of: ":"), body.hasPrefix("E2E"),
              let cipher = Data(base64Encoded: String(body[body.index(after: mark)...])) else {
            accept(id, from, Envelope(k: "text", x: "⚠️ Без шифрования: \(body)"))
            return
        }
        let kind = String(body[..<mark])
        withPeer(from) { [weak self] ready in
            guard let self = self else { return }
            if self.isBlocked(from) { // the key has shown who it is
                self.processing.remove(id)
                self.onlineRelay.acknowledge([id])
                return
            }
            if ready, let plain = self.crypto.decryptOnline(cipher, peerId: from) {
                self.accept(id, from, Self.envelope(kind, plain))
                return
            }
            // The peer may have a new key (new phone or reinstall): load it once more
            self.withPeer(from, refresh: true) { ready in
                guard ready, Date().timeIntervalSince(self.profileLoadedAt[from] ?? .distantPast) < 60 else {
                    self.processing.remove(id) // offline: not confirmed, so the server sends it again
                    return
                }
                if self.isBlocked(from) {
                    self.processing.remove(id)
                    self.onlineRelay.acknowledge([id])
                    return
                }
                let plain = self.crypto.decryptOnline(cipher, peerId: from)
                self.accept(id, from, plain.flatMap { Self.envelope(kind, $0) }
                    ?? Envelope(k: "text", x: "Не удалось расшифровать сообщение"))
            }
        }
    }

    private static func envelope(_ kind: String, _ plain: Data) -> Envelope? {
        switch kind {
        case "E2E": return Envelope(k: "text", x: String(decoding: plain, as: UTF8.self))
        case "E2E_VOICE": return Envelope(k: "voice", d: plain.base64EncodedString())
        case "E2E_PHOTO": return Envelope(k: "photo", d: plain.base64EncodedString())
        case "E2E2": return try? JSONDecoder().decode(Envelope.self, from: plain)
        default: return nil
        }
    }

    private func accept(_ id: String, _ from: String, _ envelope: Envelope?) {
        let own = from == myUsername // written on another device of mine
        let env = envelope ?? Envelope(k: "text", x: "Сообщение из новой версии Pulse. Обновите приложение.")
        guard let key = own ? env.to : env.g.map({ "#" + $0 }) ?? from, !key.isEmpty, !Self.isGroupKey(key) || Self.isGroupId(key) else { return finish(id) }
        let chatId = Self.onlinePrefix + key
        let group = Self.isGroupKey(key)
        if group, !["group", "leave"].contains(env.k) || rooms.contains(where: { $0.id == chatId }) == false, env.k != "group" {
            guard let room = rooms.first(where: { $0.id == chatId }) else {
                if !goneGroups.contains(key), !own, env.k != "leave" { // the invitation is still on its way: the server sends this again later
                    heldGroups.insert(key)
                    processing.remove(id)
                    return
                }
                return finish(id)
            }
            guard own || room.left != true && room.memberIds.contains(from) || env.k == "renamed" else { return finish(id) }
        }
        let admin = group && rooms.first { $0.id == chatId }?.admins?.contains(from) == true
        /// Only the author changes a message
        func written(_ ref: String?) -> ChatMessage? {
            guard let ref = ref, let msg = message(ref, in: chatId) else { return nil }
            return own ? (msg.isFromMe ? msg : nil) : !msg.isFromMe && (!group || msg.senderId == from) ? msg : nil
        }
        let who = own ? "me" : from
        switch env.k {
        case "read":
            if own {
                if let i = rooms.firstIndex(where: { $0.id == chatId }) { rooms[i].unread = 0 }
            } else { raiseStatus(of: env.ids ?? [], to: .read, in: chatId) }
        case "edit":
            if let msg = written(env.r), let text = env.x { change(msg.id, in: chatId) { $0.text = text; $0.edited = true } }
        case "del":
            if let msg = written(env.r) ?? (admin || own ? env.r.flatMap { message($0, in: chatId) } : nil) { remove(msg.id, in: chatId, fromMe: nil) }
        case "react":
            if let id = env.r, let emoji = env.x, !emoji.isEmpty { Motion.react(id, who, emoji) }
            update(env.r, in: chatId, fromMe: nil) { $0.reactions = Self.merged($0.reactions, who, env.x) }
        case "vote":
            update(env.r, in: chatId, fromMe: nil) { msg in
                guard let options = msg.options, let choice = env.s else { return }
                var votes = msg.votes ?? [:]
                votes[who] = options.indices.contains(choice) ? choice : nil
                msg.votes = votes
            }
        case "pin":
            setPin(env.r, in: chatId)
        case "clear":
            if !group { clearChat(chatId: chatId) }
        case "group":
            applyGroup(env, key: key, from: from, own: own)
        case "leave":
            if own { rooms.firstIndex { $0.id == chatId }.map { rooms[$0].left = true } } else { memberLeft(from, key) }
        case "renamed":
            if let old = env.x { memberRenamed(old, to: from, key) }
        default:
            typingUntil[from] = nil
            let media = env.d.flatMap { Data(base64Encoded: $0) }
            let ttl = max(0, env.ttl ?? 0)
            let file = env.f.flatMap { $0.isValid ? $0 : nil }
            let options = env.o.map { $0.prefix(10).map { String($0.prefix(100)) } } ?? []
            let ownSticker = env.k == "sticker" && media.map(StickerArt.isSafe) == true
            let known: Bool
            switch env.k {
            case "call": known = true
            case "sticker": known = ownSticker || env.s.map(Sticker.all.indices.contains) == true
            case "poll": known = options.count >= 2
            default: known = ["video", "circle", "file"].contains(env.k) && file != nil
            }
            let title: String?
            switch env.k {
            case "call": title = (env.dur ?? 0) > 0 ? "Звонок" : own ? "Звонок без ответа" : "Пропущенный звонок"
            case "poll": title = known ? env.x.map { String($0.replacingOccurrences(of: ". Обнови Pulse, чтобы открыть", with: "").prefix(300)) } : nil // 7.0 betas and older added it
            default: title = known ? ChatMessage.title(env.k, file: file, sticker: env.s) : nil
            }
            var msg = ChatMessage(
                id: own ? env.mid ?? id : id, chatId: chatId, senderId: own ? myId : group ? from : chatId, senderName: own ? myName : profiles[from]?.display_name ?? "@\(from)",
                text: env.k == "photo" ? env.x.flatMap { $0.isEmpty ? nil : $0 } ?? "Фото" : env.k == "voice" ? "Голосовое сообщение" : title ?? env.x ?? "Сообщение из новой версии Pulse. Обнови приложение.",
                imageData: env.k == "photo" || ownSticker ? media : nil, audioData: env.k == "voice" ? media : nil,
                timestamp: Date(), isFromMe: own, status: own ? .sent : .delivered, ttlSeconds: ttl,
                expiresAt: ttl > 0 ? Date().addingTimeInterval(TimeInterval(ttl)) : nil
            )
            msg.replyToId = env.r
            msg.replyText = env.rt
            msg.duration = env.dur
            msg.waveform = env.w
            msg.forwardedFrom = env.fwd
            msg.hush = env.q == 1 ? true : nil
            msg.album = env.k == "photo" ? env.al.map { String($0.prefix(40)) } : nil
            msg.keep = env.kp == 1 || group ? true : nil
            if known {
                msg.kind = env.k
                msg.sticker = env.k == "sticker" && !ownSticker ? env.s : nil
                msg.options = env.k == "poll" ? Array(options) : nil
                msg.preview = env.th.flatMap { Data(base64Encoded: $0) }
                if let file = file, ["video", "circle", "file"].contains(env.k) {
                    msg.file = file
                    msg.expiresAt = nil // the timer starts when the file is here
                }
            }
            deliver(msg, from: from, key: key)
            if wantsAutoDownload(msg) { download(msg) }
        }
        finish(id)
    }

    private func finish(_ id: String) {
        handledIds.insert(id)
        // Confirm only after the message is safely on disk
        saveHistory(now: true) { [weak self] saved in
            self?.processing.remove(id)
            if saved { self?.onlineRelay.acknowledge([id]) } else { self?.handledIds.remove(id) }
        }
    }

    private func deliver(_ msg: ChatMessage, from: String, key: String) {
        let group = Self.isGroupKey(key)
        if !group, !rooms.contains(where: { $0.id == msg.chatId }) {
            _ = openOnlineChat(username: key)
            if !msg.isFromMe, UserDefaults.standard.string(forKey: Pref.strangers) == "ask", let i = rooms.firstIndex(where: { $0.id == msg.chatId }) { rooms[i].asks = true }
            DispatchQueue.main.async { self.findRenamed() }
        }
        let isNew = !(messagesByChat[msg.chatId] ?? []).contains { $0.id == msg.id }
        appendMessage(msg)
        guard isNew, !msg.isFromMe else { return }
        if activeChatId == msg.chatId && UIApplication.shared.applicationState == .active {
            sendRead([msg], key)
            return
        }
        let i = rooms.firstIndex(where: { $0.id == msg.chatId })
        if let i = i {
            rooms[i].unread = (rooms[i].unread ?? 0) + 1
            if !isMuted(key) { rooms[i].archived = nil } // an archived chat comes back, unless it is muted
        }
        PushManager.clearPlaceholders()
        if let i = i, rooms[i].asks == true { return } // quietly
        let calledMe = group && msg.isText && msg.text.lowercased().range(of: "@\(myUsername)(?![a-z0-9_])", options: .regularExpression) != nil
        if !isMuted(key) || calledMe {
            let title = group ? "\(msg.senderName) в «\(i.map { rooms[$0].title } ?? "Группа")»" : msg.senderName
            voiceAndNotify.sendLocalNotification(title: title, body: Pref.on(Pref.preview) ? Marks.plain(msg.text) : "Новое сообщение", sound: soundEnabled && msg.hush != true, chat: msg.chatId)
        }
    }

    /// In a group only the author learns that the message was read
    private func sendRead(_ list: [ChatMessage], _ key: String) {
        if rooms.contains(where: { $0.id == Self.onlinePrefix + key && $0.asks == true }) { return } // a stranger does not learn that the message was seen
        guard Self.isGroupKey(key) else { return sendControl(Envelope(k: "read", ids: list.map(\.id)), to: key) }
        for (author, own) in Dictionary(grouping: list, by: \.senderId) where groupPeers(key).contains(author) {
            outbox.append(OutboxItem(id: UUID().uuidString, to: author, envelope: Envelope(k: "read", ids: own.map(\.id), g: String(key.dropFirst()))))
            pump(author)
        }
        if deviceCount > 1 {
            outbox.append(OutboxItem(id: UUID().uuidString, to: myUsername, envelope: Envelope(k: "read", to: key)))
            pump(myUsername)
        }
    }

    // MARK: Chat actions

    func markRead(_ chatId: String) {
        guard let i = rooms.firstIndex(where: { $0.id == chatId }), let count = rooms[i].unread, count > 0 else { return }
        rooms[i].unread = 0
        PushManager.clear(chatId)
        saveHistory()
        let list = (messagesByChat[chatId] ?? []).filter { !$0.isFromMe && $0.kind != "note" }.suffix(count)
        if let user = peerUsername(chatId), !list.isEmpty { sendRead(Array(list), user) }
    }

    func edit(_ msg: ChatMessage, to text: String) {
        if refused(msg.chatId) { return }
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !clean.isEmpty, clean != msg.text else { return }
        update(msg.id, in: msg.chatId, fromMe: true) { $0.text = clean; $0.edited = true }
        if let user = peerUsername(msg.chatId) { sendControl(Envelope(k: "edit", x: clean, r: msg.id), to: user) }
    }

    func delete(_ msg: ChatMessage, forBoth: Bool) {
        remove(msg.id, in: msg.chatId, fromMe: nil)
        if forBoth, msg.isFromMe || isAdmin(msg.chatId), let user = peerUsername(msg.chatId) {
            sendControl(Envelope(k: "del", r: msg.id), to: user)
            msg.file.map(FileBox.delete)
        }
    }

    func react(_ emoji: String, to msg: ChatMessage) {
        if refused(msg.chatId) { return }
        let next = msg.reactions?["me"] == emoji ? nil : emoji
        if let next = next { Motion.react(msg.id, "me", next) }
        update(msg.id, in: msg.chatId, fromMe: nil) { $0.reactions = Self.merged($0.reactions, "me", next) }
        if let user = peerUsername(msg.chatId) { sendControl(Envelope(k: "react", x: next ?? "", r: msg.id), to: user) }
    }

    func canForward(_ msg: ChatMessage) -> Bool {
        isRich(msg.chatId) && msg.ttlSeconds == 0 && !["call", "note"].contains(msg.kind ?? "") && (msg.file == nil || msg.localFile != nil)
    }

    func forward(_ msg: ChatMessage, to chatId: String, named: Bool = true) {
        if msg.file != nil {
            notice = forwardFile(msg, to: chatId, named: named)
            return
        }
        var copy = onlineMessage(chatId, text: msg.text, image: msg.imageData, audio: msg.audioData, ttl: .off)
        copy.duration = msg.duration
        copy.waveform = msg.waveform
        copy.kind = msg.kind
        copy.sticker = msg.sticker
        copy.options = msg.options
        copy.album = msg.album
        copy.forwardedFrom = named ? msg.forwardedFrom ?? (msg.isFromMe ? myName : msg.senderName) : nil
        appendMessage(copy)
        transmit(copy)
    }

    private static func merged(_ old: [String: String]?, _ who: String, _ emoji: String?) -> [String: String]? {
        var all = old ?? [:]
        all[who] = (emoji ?? "").isEmpty ? nil : String((emoji ?? "").prefix(4))
        return all.isEmpty ? nil : all
    }

    // MARK: Message updates

    func update(_ id: String?, in chatId: String, fromMe: Bool?, _ change: (inout ChatMessage) -> Void) {
        guard let id = id, let i = messagesByChat[chatId]?.firstIndex(where: { $0.id == id }),
              fromMe == nil || messagesByChat[chatId]?[i].isFromMe == fromMe else { return }
        change(&messagesByChat[chatId]![i])
        refreshPreview(chatId)
        saveHistory()
    }

    func change(_ id: String, in chatId: String, _ edit: (inout ChatMessage) -> Void) { update(id, in: chatId, fromMe: nil, edit) }

    private func remove(_ id: String, in chatId: String, fromMe: Bool?) {
        let old = (messagesByChat[chatId] ?? []).filter { $0.id == id && (fromMe == nil || $0.isFromMe == fromMe) }
        guard !old.isEmpty else { return }
        let gone = { self.messagesByChat[chatId]?.removeAll { $0.id == id && (fromMe == nil || $0.isFromMe == fromMe) } }
        if Dust.crumble(id) { withAnimation(.soft(0.42).delay(0.25)) { _ = gone() } } else { _ = gone() }
        forget(old)
        refreshPreview(chatId)
        saveHistory()
    }

    func setStatus(_ id: String, _ status: DeliveryStatus) {
        for (chatId, list) in messagesByChat {
            if let i = list.firstIndex(where: { $0.id == id }) {
                messagesByChat[chatId]?[i].status = status
                saveHistory()
                return
            }
        }
    }

    private func markUndelivered(_ id: String) {
        guard messagesByChat.values.contains(where: { $0.contains { $0.id == id && $0.isFromMe && $0.status == .sent } }) else { return }
        setStatus(id, .failed)
    }

    /// Moves outgoing messages forward only: sending, sent, delivered, read.
    func raiseStatus(of ids: [String], to status: DeliveryStatus, in onlyChat: String? = nil) {
        let wanted = Set(ids)
        guard !wanted.isEmpty else { return }
        for (chatId, list) in messagesByChat where onlyChat == nil || onlyChat == chatId {
            for (i, msg) in list.enumerated() where msg.isFromMe && wanted.contains(msg.id) && msg.status.rank < status.rank {
                messagesByChat[chatId]?[i].status = status
            }
        }
        saveHistory()
    }
}
