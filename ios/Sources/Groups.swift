import SwiftUI

/// Groups live only on the phones of their members: everybody gets an own sealed copy of every message.
/// The key of a group is "#" and a random id, "#" cannot be part of a username. Shared with Android (Groups.kt).
extension MeshManager {
    static let groupLimit = 30

    static func isGroupKey(_ key: String) -> Bool { key.hasPrefix("#") }
    static func isGroupId(_ key: String) -> Bool { key.range(of: "^#[0-9a-f-]{36}$", options: .regularExpression) != nil }

    func groupRoom(_ key: String) -> ChatRoom? { Self.isGroupKey(key) ? rooms.first { $0.id == Self.onlinePrefix + key } : nil }
    func groupPeers(_ key: String) -> [String] {
        guard let room = groupRoom(key), room.left != true else { return [] }
        return room.memberIds.filter { $0 != myUsername }
    }
    func isAdmin(_ chatId: String) -> Bool { rooms.first { $0.id == chatId }?.admins?.contains(myUsername) == true }
    func displayName(_ username: String) -> String { username == myUsername ? myName : profiles[username]?.shownName ?? "@\(username)" }

    private var goneKey: String { "pulse_gone_groups_\(myUsername)" }
    var goneGroups: Set<String> {
        get { Set(UserDefaults.standard.stringArray(forKey: goneKey) ?? []) }
        set { UserDefaults.standard.set(Array(newValue), forKey: goneKey) }
    }

    // MARK: Changing a group

    @discardableResult
    func createGroup(_ title: String, _ people: [String]) -> String {
        let key = "#" + UUID().uuidString.lowercased(), chatId = Self.onlinePrefix + key
        var room = ChatRoom(id: chatId, title: title, avatar: "", isGroup: true, memberIds: [myUsername] + people, lastMessageText: "", lastMessageDate: Date(), supportsPhotos: true)
        room.admins = [myUsername]
        rooms.insert(room, at: 0)
        addNote(chatId, "Группа создана")
        sendState(key)
        return chatId
    }

    /// Changes the group here and tells everybody, also those who are no longer in it
    func changeGroup(_ key: String, _ edit: (inout ChatRoom) -> Void) {
        guard let i = rooms.firstIndex(where: { $0.id == Self.onlinePrefix + key }), isAdmin(rooms[i].id), rooms[i].left != true else { return }
        let old = rooms[i]
        edit(&rooms[i])
        rooms[i].admins = rooms[i].admins?.filter(rooms[i].memberIds.contains)
        note(from: old, to: rooms[i])
        sendState(key, also: old.memberIds.filter { !rooms[i].memberIds.contains($0) })
    }

    private func sendState(_ key: String, also gone: [String] = []) {
        guard let room = groupRoom(key) else { return }
        let state = Envelope(k: "group", x: room.title, g: String(key.dropFirst()), m: room.memberIds, a: room.admins ?? [])
        for member in gone { outbox.append(OutboxItem(id: UUID().uuidString, to: member, envelope: state)) }
        sendControl(state, to: key)
    }

    func leaveGroup(_ key: String) {
        guard let i = rooms.firstIndex(where: { $0.id == Self.onlinePrefix + key }) else { return }
        if rooms[i].left != true {
            sendControl(Envelope(k: "leave"), to: key)
            rooms[i].left = true
            addNote(rooms[i].id, "Ты больше не в группе")
        }
        goneGroups.insert(key)
        saveHistory()
    }

    // MARK: News from others

    func applyGroup(_ env: Envelope, key: String, from: String, own: Bool) {
        var seen = Set<String>()
        let members = (env.m ?? []).map(OnlineRelayManager.clean).filter { $0.range(of: "^[a-z0-9_]{1,40}$", options: .regularExpression) != nil && seen.insert($0).inserted }.prefix(100)
        let admins = (env.a ?? []).filter(members.contains)
        let title = String((env.x ?? "").trimmingCharacters(in: .whitespacesAndNewlines).prefix(60))
        guard !members.isEmpty, !admins.isEmpty, !title.isEmpty else { return }
        let chatId = Self.onlinePrefix + key, inside = members.contains(myUsername)
        if let i = rooms.firstIndex(where: { $0.id == chatId }) {
            guard own || rooms[i].admins?.contains(from) == true else { return }
            let old = rooms[i]
            rooms[i].title = title
            rooms[i].memberIds = Array(members)
            rooms[i].admins = admins
            rooms[i].left = inside ? nil : true
            if inside { goneGroups.remove(key) }
            if old.left == true && inside { addNote(chatId, "Ты снова в группе") } else if old.left != true && !inside { addNote(chatId, "Тебя убрали из группы") } else { note(from: old, to: rooms[i]) }
        } else {
            guard inside, own || admins.contains(from) else { return }
            if !own, UserDefaults.standard.string(forKey: Pref.adds) == "chats", messagesByChat[Self.onlinePrefix + from]?.contains(where: \.isFromMe) != true {
                goneGroups.insert(key)
                return
            }
            goneGroups.remove(key)
            var room = ChatRoom(id: chatId, title: title, avatar: "", isGroup: true, memberIds: Array(members), lastMessageText: "", lastMessageDate: Date(), supportsPhotos: true)
            room.admins = admins
            rooms.insert(room, at: 0)
            addNote(chatId, own ? "Группа создана" : "\(displayName(from)) добавляет тебя в группу")
            if !own, !isMuted(key) { voiceAndNotify.sendLocalNotification(title: title, body: "Тебя добавили в группу", sound: soundEnabled) }
        }
        for member in members where member != myUsername && profiles[member] == nil { withPeer(member) { _ in } }
        // Messages that overtook the invitation wait on the server until the next connection
        if heldGroups.remove(key) != nil { onlineRelay.reopen() }
    }

    func memberLeft(_ user: String, _ key: String) {
        guard let i = rooms.firstIndex(where: { $0.id == Self.onlinePrefix + key }), rooms[i].memberIds.contains(user) else { return }
        rooms[i].memberIds.removeAll { $0 == user }
        rooms[i].admins?.removeAll { $0 == user }
        // Everybody comes to the same answer without asking
        if rooms[i].admins?.isEmpty != false, let next = rooms[i].memberIds.sorted().first { rooms[i].admins = [next] }
        addNote(rooms[i].id, "\(displayName(user)) больше не в группе")
    }

    /// A new name is believed only when the encryption key stayed the same
    func memberRenamed(_ old: String, to new: String, _ key: String) {
        guard let i = rooms.firstIndex(where: { $0.id == Self.onlinePrefix + key }), rooms[i].memberIds.contains(old), !rooms[i].memberIds.contains(new),
              let known = profiles[old]?.public_key, !known.isEmpty, known == profiles[new]?.public_key else { return }
        rooms[i].memberIds = rooms[i].memberIds.map { $0 == old ? new : $0 }
        rooms[i].admins = rooms[i].admins?.map { $0 == old ? new : $0 }
        addNote(rooms[i].id, "@\(old) теперь @\(new)")
    }

    func tellGroupsNewName(_ old: String) {
        for i in rooms.indices {
            guard let key = peerUsername(rooms[i].id), Self.isGroupKey(key), rooms[i].left != true else { continue }
            rooms[i].memberIds = rooms[i].memberIds.map { $0 == old ? myUsername : $0 }
            rooms[i].admins = rooms[i].admins?.map { $0 == old ? myUsername : $0 }
            sendControl(Envelope(k: "renamed", x: old), to: key)
        }
    }

    private func note(from old: ChatRoom, to new: ChatRoom) {
        if old.title != new.title { addNote(new.id, "Новое название: \(new.title)") }
        let came = new.memberIds.filter { !old.memberIds.contains($0) }, gone = old.memberIds.filter { !new.memberIds.contains($0) }
        if !came.isEmpty { addNote(new.id, "В группе теперь \(came.map(displayName).joined(separator: ", "))") }
        if !gone.isEmpty { addNote(new.id, "Больше не в группе: \(gone.map(displayName).joined(separator: ", "))") }
    }

    // MARK: Messages

    func sendToGroup(_ msg: ChatMessage, _ key: String) {
        guard msg.isFromMe, !outbox.contains(where: { $0.id == msg.id }), message(msg.id, in: msg.chatId)?.waitsForUpload == false else { return }
        let people = groupPeers(key)
        guard groupRoom(key)?.left != true else { return setStatus(msg.id, .failed) }
        if people.isEmpty { setStatus(msg.id, .sent) }
        for member in people {
            outbox.append(OutboxItem(id: msg.id, to: member, envelope: Envelope(k: "ref", g: String(key.dropFirst()), mid: msg.id), chat: msg.chatId))
        }
        copyToMyDevices(msg)
        saveHistory()
        people.forEach(pump)
    }

    func sendPoll(_ question: String, _ options: [String], in chatId: String) {
        var msg = onlineMessage(chatId, text: question, ttl: .off)
        msg.kind = "poll"
        msg.options = options
        appendMessage(msg)
        transmit(msg)
    }

    func vote(_ choice: Int, _ msg: ChatMessage) {
        if refused(msg.chatId) { return }
        let next = msg.votes?["me"] == choice ? -1 : choice
        change(msg.id, in: msg.chatId) {
            var votes = $0.votes ?? [:]
            votes["me"] = next < 0 ? nil : next
            $0.votes = votes
        }
        if let key = peerUsername(msg.chatId) { sendControl(Envelope(k: "vote", r: msg.id, s: next), to: key) }
    }

    func setPin(_ id: String?, in chatId: String) {
        guard let i = rooms.firstIndex(where: { $0.id == chatId }) else { return }
        withAnimation(.snappy) { rooms[i].pinnedId = id }
        saveHistory()
    }

    func pin(_ msg: ChatMessage?, in chatId: String) {
        if refused(chatId) { return }
        setPin(msg?.id, in: chatId)
        if let key = peerUsername(chatId) { sendControl(Envelope(k: "pin", r: msg?.id), to: key) }
    }
}

// MARK: - Screens

/// People to choose from: everybody there is a chat with, or anybody by name
private struct PeoplePicker: View {
    @EnvironmentObject var mesh: MeshManager
    @Binding var chosen: [String]
    var hidden: [String] = []
    @State private var query = ""

    private var people: [String] {
        let q = OnlineRelayManager.clean(query)
        let known = mesh.rooms.compactMap { mesh.peerUsername($0.id) }.filter { !MeshManager.isGroupKey($0) }
        let found = q.isEmpty ? known : known.filter { $0.contains(q) || mesh.displayName($0).lowercased().contains(q) } + mesh.onlineRelay.searchResults.map(\.username)
        var seen = Set(hidden + [mesh.myUsername])
        return found.filter { seen.insert($0).inserted }
    }

    var body: some View {
        VStack(spacing: 12) {
            TextField("Имя или @username", text: $query).autocorrectionDisabled().textInputAutocapitalization(.never).modifier(FieldStyle())
                .onChange(of: query) { mesh.onlineRelay.searchUsers(query: $0) }
            if people.isEmpty { Text(query.isEmpty ? "Найди людей по имени" : "Никого не нашли").foregroundColor(.quiet).padding(.vertical, 20) }
            LazyVStack(spacing: 0) {
                ForEach(people, id: \.self) { user in
                    let found = mesh.profiles[user] ?? mesh.onlineRelay.searchResults.first { $0.username == user }
                    let on = chosen.contains(user), old = found.map { ($0.proto ?? 1) < 3 } ?? false
                    Button { if on { chosen.removeAll { $0 == user } } else { chosen.append(user) } } label: {
                        HStack(spacing: 12) {
                            Avatar(name: found?.shownName ?? user, tone: mesh.tone(user), photo: found?.avatarImageData, size: 42)
                            VStack(alignment: .leading, spacing: 1) {
                                Text(found?.shownName ?? "@\(user)").foregroundColor(.ink)
                                Text(old ? "Старая версия Pulse, группы не увидит" : "@\(user)").font(.footnote).foregroundColor(.quiet)
                            }
                            Spacer()
                            Image(systemName: on ? "checkmark.circle.fill" : "circle").font(.system(size: 22)).foregroundColor(on ? .brand : .quiet)
                        }
                        .frame(minHeight: 56).contentShape(Rectangle())
                    }
                    .disabled(old).opacity(old ? 0.55 : 1).accessibilityAddTraits(on ? .isSelected : [])
                }
            }
        }
        .buttonStyle(.plain)
        .onAppear { mesh.onlineRelay.searchUsers(query: "") }
    }
}

struct NewGroupSheet: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let onOpen: (String) -> Void
    @State private var title = ""
    @State private var chosen: [String] = []

    private var ready: Bool { !title.trimmingCharacters(in: .whitespaces).isEmpty && !chosen.isEmpty && chosen.count < MeshManager.groupLimit }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    TextField("Название группы", text: $title).modifier(FieldStyle())
                    PeoplePicker(chosen: $chosen)
                }
                .padding(18)
            }
            .background(Color.paper.ignoresSafeArea())
            .navigationTitle("Новая группа").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Создать") {
                        let id = mesh.createGroup(String(title.trimmingCharacters(in: .whitespaces).prefix(60)), chosen)
                        dismiss()
                        onOpen(id)
                    }
                    .disabled(!ready)
                }
            }
        }
    }
}

struct GroupView: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let key: String
    @State private var title = ""
    @State private var renaming = false
    @State private var adding = false
    @State private var chosen: [String] = []
    @State private var gallery = false
    @State private var walls = false
    @State private var leaving = false
    @State private var picked: String?

    var body: some View {
        let room = mesh.groupRoom(key), chatId = MeshManager.onlinePrefix + key
        let tone = mesh.tone(key), admin = mesh.isAdmin(chatId) && room?.left != true, muted = mesh.isMuted(key)
        ScrollView {
            VStack(spacing: 20) {
                VStack(spacing: 6) {
                    Avatar(name: room?.title ?? "", tone: tone, size: 112).padding(.bottom, 8)
                    Text(room?.title ?? "").font(.title.weight(.semibold)).foregroundColor(.ink).multilineTextAlignment(.center)
                    Text(room?.left == true ? "Ты больше не в группе" : Self.count(room?.memberIds.count ?? 0)).foregroundColor(.quiet)
                }
                CardGroup {
                    if admin {
                        Button { title = room?.title ?? ""; renaming = true } label: { CardRow(title: "Изменить название", icon: "pencil") }
                        Button { chosen = []; adding = true } label: { CardRow(title: "Добавить людей", icon: "person.badge.plus") }
                    }
                    Button { gallery = true } label: { CardRow(title: "Фото, видео и файлы", icon: "photo.on.rectangle") }
                    Button { walls = true } label: { CardRow(title: "Фон чата", icon: "paintpalette") }
                    Button { mesh.setMuted(!muted, key) } label: { CardRow(title: muted ? "Включить звук" : "Без звука", icon: muted ? "bell" : "bell.slash") }
                }
                if room?.left != true {
                    CardGroup {
                        ForEach(room?.memberIds ?? [], id: \.self) { user in
                            Button { if admin && user != mesh.myUsername { picked = user } } label: {
                                HStack(spacing: 12) {
                                    Avatar(name: mesh.displayName(user), tone: user == mesh.myUsername ? mesh.myTone : mesh.tone(user), photo: user == mesh.myUsername ? mesh.myAvatarPhotoData : mesh.profiles[user]?.avatarImageData, size: 40)
                                    VStack(alignment: .leading, spacing: 1) {
                                        HStack(spacing: 5) {
                                            Text(mesh.displayName(user)).foregroundColor(.ink)
                                            if let badge = mesh.profiles[user]?.shownBadge { BadgeView(badge: badge, size: 16) }
                                        }
                                        Text(user == mesh.myUsername ? "это ты" : "@\(user)").font(.footnote).foregroundColor(.quiet)
                                    }
                                    Spacer()
                                    if room?.admins?.contains(user) == true { Text("админ").font(.footnote).foregroundColor(.quiet) }
                                }
                                .padding(.horizontal, 18).frame(minHeight: 56).contentShape(Rectangle())
                            }
                        }
                    }
                    CardGroup { Button { leaving = true } label: { CardRow(title: "Выйти из группы", icon: "rectangle.portrait.and.arrow.right", color: .danger) } }
                }
            }
            .buttonStyle(.plain).padding(.horizontal, 18).padding(.top, 56).padding(.bottom, 32)
        }
        .background { Color.paper.overlay(tone.fill.opacity(0.05)).ignoresSafeArea() }
        .overlay(alignment: .topTrailing) { Button { dismiss() } label: { GlassIcon(system: "xmark") }.buttonStyle(.plain).padding(14).accessibilityLabel("Закрыть") }
        .onAppear { for user in mesh.groupPeers(key) { mesh.withPeer(user) { _ in } } }
        .sheet(isPresented: $gallery) { GalleryView(chatId: chatId) }
        .sheet(isPresented: $walls) { WallSheet(chat: chatId, tone: tone) }
        .sheet(isPresented: $adding) {
            NavigationStack {
                ScrollView { PeoplePicker(chosen: $chosen, hidden: room?.memberIds ?? []).padding(18) }
                    .background(Color.paper.ignoresSafeArea()).navigationTitle("Добавить людей").navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .cancellationAction) { Button("Отмена") { adding = false } }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("Добавить") { mesh.changeGroup(key) { $0.memberIds += chosen }; adding = false }
                                .disabled(chosen.isEmpty || (room?.memberIds.count ?? 0) + chosen.count > MeshManager.groupLimit)
                        }
                    }
            }
        }
        .alert("Название группы", isPresented: $renaming) {
            TextField("Название", text: $title)
            Button("Отмена", role: .cancel) {}
            Button("Сохранить") {
                let clean = String(title.trimmingCharacters(in: .whitespacesAndNewlines).prefix(60))
                if !clean.isEmpty { mesh.changeGroup(key) { $0.title = clean } }
            }
        }
        .confirmationDialog(picked.map(mesh.displayName) ?? "", isPresented: Binding(get: { picked != nil }, set: { if !$0 { picked = nil } }), titleVisibility: .visible) {
            if let user = picked {
                if room?.admins?.contains(user) == true {
                    Button("Снять права админа") { mesh.changeGroup(key) { $0.admins?.removeAll { $0 == user } } }
                } else {
                    Button("Сделать админом") { mesh.changeGroup(key) { $0.admins = ($0.admins ?? []) + [user] } }
                }
                Button("Убрать из группы", role: .destructive) { mesh.changeGroup(key) { $0.memberIds.removeAll { $0 == user } } }
            }
        }
        .confirmationDialog("Выйти из группы?", isPresented: $leaving, titleVisibility: .visible) {
            Button("Выйти", role: .destructive) { mesh.leaveGroup(key); dismiss() }
        }
    }

    static func count(_ n: Int) -> String {
        let tens = n % 100, ones = n % 10
        return "\(n) " + (ones == 1 && tens != 11 ? "участник" : (2...4).contains(ones) && !(12...14).contains(tens) ? "участника" : "участников")
    }
}

struct PollSheet: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let chatId: String
    @State private var question = ""
    @State private var options = ["", ""]

    private var clean: [String] { options.map { String($0.trimmingCharacters(in: .whitespacesAndNewlines).prefix(100)) }.filter { !$0.isEmpty } }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 12) {
                    TextField("Вопрос", text: $question, axis: .vertical).lineLimit(1...4).modifier(FieldStyle())
                    ForEach(options.indices, id: \.self) { i in TextField("Ответ \(i + 1)", text: $options[i]).modifier(FieldStyle()) }
                    if options.count < 10 {
                        Button { options.append("") } label: { Label("Ещё ответ", systemImage: "plus").foregroundColor(.brand).frame(maxWidth: .infinity, minHeight: 48) }.buttonStyle(.plain)
                    }
                    Text("Все видят, кто как проголосовал").font(.footnote).foregroundColor(.quiet)
                }
                .padding(18)
            }
            .background(Color.paper.ignoresSafeArea()).navigationTitle("Опрос").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Отправить") {
                        mesh.sendPoll(String(question.trimmingCharacters(in: .whitespacesAndNewlines).prefix(300)), clean, in: chatId)
                        dismiss()
                    }
                    .disabled(question.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || clean.count < 2)
                }
            }
        }
    }
}

struct PollBody: View {
    @EnvironmentObject var mesh: MeshManager
    let msg: ChatMessage
    let main: Color
    let soft: Color

    var body: some View {
        let votes = msg.votes ?? [:], total = votes.count, mine = votes["me"]
        VStack(alignment: .leading, spacing: 8) {
            Text(msg.text).font(.system(size: 16, weight: .semibold)).foregroundColor(main).fixedSize(horizontal: false, vertical: true)
            ForEach(Array((msg.options ?? []).enumerated()), id: \.offset) { i, option in
                let who = votes.filter { $0.value == i }.map(\.key).sorted()
                Button { UISelectionFeedbackGenerator().selectionChanged(); withAnimation(.snappy) { mesh.vote(i, msg) } } label: {
                    VStack(alignment: .leading, spacing: 3) {
                        HStack(spacing: 8) {
                            Image(systemName: mine == i ? "checkmark.circle.fill" : "circle").font(.system(size: 17))
                            Text(option).font(.system(size: 15)).fixedSize(horizontal: false, vertical: true)
                            Spacer(minLength: 8)
                            if total > 0 { Text("\(who.count)").font(.system(size: 14, weight: .medium)).monospacedDigit() }
                        }
                        if !who.isEmpty { Text(who.map { $0 == "me" ? "ты" : mesh.displayName($0) }.joined(separator: ", ")).font(.system(size: 12)).foregroundColor(soft).lineLimit(2).padding(.leading, 25) }
                    }
                    .foregroundColor(main).padding(.horizontal, 10).padding(.vertical, 9).frame(maxWidth: .infinity, minHeight: 44, alignment: .leading)
                    .background(alignment: .leading) {
                        GeometryReader { space in main.opacity(0.13).frame(width: space.size.width * (total > 0 ? CGFloat(who.count) / CGFloat(total) : 0)) }
                    }
                    .background(main.opacity(0.07)).clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous)).contentShape(Rectangle())
                }
                .buttonStyle(.plain).accessibilityAddTraits(mine == i ? .isSelected : [])
            }
        }
        .frame(width: 240)
    }
}

/// Everything sent in a chat, without the talk around it
struct GalleryView: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let chatId: String
    @State private var tab = 0
    @State private var photo: ChatMessage?
    @State private var movie: ChatMessage?
    @State private var file: ChatMessage?

    private func links(_ text: String) -> [URL] {
        Links.text(text).runs.compactMap(\.link).filter { $0.scheme == "http" || $0.scheme == "https" }
    }

    var body: some View {
        let all = (mesh.messagesByChat[chatId] ?? []).reversed()
        NavigationStack {
            ScrollView {
                VStack(spacing: 14) {
                    Picker("Что показать", selection: $tab) { Text("Медиа").tag(0); Text("Файлы").tag(1); Text("Ссылки").tag(2) }.pickerStyle(.segmented)
                    if tab == 0 {
                        let media = all.filter { $0.imageData != nil && $0.kind == nil || $0.kind == "video" }
                        if media.isEmpty { empty("Здесь будут фото и видео") }
                        LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 4), count: 3), spacing: 4) {
                            ForEach(media) { msg in
                                Button { if msg.imageData != nil { photo = msg } else if msg.localFile != nil { MovieViewer.atOnce { movie = msg } } else { mesh.download(msg) } } label: {
                                    Color.card.aspectRatio(1, contentMode: .fit).overlay {
                                        if let image = (msg.imageData ?? msg.preview).flatMap(AvatarCache.image) { Image(uiImage: image).resizable().scaledToFill() }
                                    }
                                    .overlay { if msg.kind == "video" { TransferMark(part: mesh.transfers[msg.id], icon: msg.localFile == nil ? "arrow.down" : "play.fill").scaleEffect(0.75) } }
                                    .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous)).contentShape(Rectangle())
                                }
                                .accessibilityLabel(msg.text)
                            }
                        }
                    } else if tab == 1 {
                        let files = all.filter { $0.kind == "file" }
                        if files.isEmpty { empty("Здесь будут файлы") }
                        ForEach(files) { msg in
                            Button { if msg.localFile != nil { file = msg } else { mesh.download(msg) } } label: {
                                row(msg.localFile == nil ? "arrow.down" : "doc.fill", msg.text, mesh.transfers[msg.id].map { "Скачиваем, \(Int($0 * 100))%" } ?? msg.file?.sizeText ?? "")
                            }
                        }
                    } else {
                        let found = all.filter(\.isText).flatMap { msg in links(msg.text).map { (msg, $0) } }
                        if found.isEmpty { empty("Здесь будут ссылки") }
                        ForEach(Array(found.enumerated()), id: \.offset) { _, item in
                            Link(destination: item.1) { row("link", item.1.host ?? item.1.absoluteString, item.1.absoluteString) }
                        }
                    }
                }
                .buttonStyle(.plain).padding(14)
            }
            .background(Color.paper.ignoresSafeArea()).navigationTitle("Медиа чата").navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Закрыть") { dismiss() } } }
        }
        .overlay { if let msg = photo { PhotoViewer(id: "gallery-" + msg.id, data: msg.imageData ?? Data()) { photo = nil } } }
        .fullScreenCover(item: $movie) { msg in if let url = msg.localFile { MovieViewer(url: url, poster: msg.preview) } }
        .sheet(item: $file) { msg in if let url = msg.localFile { ExportPicker(url: url).ignoresSafeArea() } }
    }

    private func empty(_ text: String) -> some View { Text(text).foregroundColor(.quiet).padding(.top, 80) }
    private func row(_ icon: String, _ title: String, _ detail: String) -> some View {
        HStack(spacing: 12) {
            Image(systemName: icon).foregroundColor(.white).frame(width: 42, height: 42).background(Color.brandFill, in: Circle())
            VStack(alignment: .leading, spacing: 2) {
                Text(title).foregroundColor(.ink).lineLimit(1).truncationMode(.middle)
                Text(detail).font(.footnote).foregroundColor(.quiet).lineLimit(1)
            }
            Spacer()
        }
        .frame(minHeight: 54).contentShape(Rectangle())
    }
}
