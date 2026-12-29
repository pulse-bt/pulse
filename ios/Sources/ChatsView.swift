import SwiftUI

struct RootView: View {
    @EnvironmentObject var mesh: MeshManager
    @State private var tab = 0
    @State private var turns = [0, 0, 0]
    @State private var path: [String] = []
    @State private var settingsPath = NavigationPath()

    var body: some View {
        if #available(iOS 26.0, *) {
            TabView(selection: $tab) {
                chats.tabItem { Label("Чаты", systemImage: "bubble.left.and.bubble.right") }.tag(0)
                profile.tabItem { Label("Профиль", systemImage: "person") }.tag(1)
                settings.tabItem { Label("Настройки", systemImage: "gearshape") }.tag(2)
            }
            .tint(.brand)
        } else {
            ZStack(alignment: .bottom) {
                chats.opacity(tab == 0 ? 1 : 0).allowsHitTesting(tab == 0).accessibilityHidden(tab != 0)
                profile.opacity(tab == 1 ? 1 : 0).allowsHitTesting(tab == 1).accessibilityHidden(tab != 1)
                settings.opacity(tab == 2 ? 1 : 0).allowsHitTesting(tab == 2).accessibilityHidden(tab != 2)
                if path.isEmpty && settingsPath.isEmpty {
                    HStack(spacing: 4) {
                        tabButton(0, "Чаты", "chats")
                        tabButton(1, "Профиль", "profile")
                        tabButton(2, "Настройки", "settings")
                    }
                    .padding(5)
                    .glass(Capsule())
                    .padding(.bottom, 6)
                    .ignoresSafeArea(.keyboard)
                }
            }
        }
    }

    private var chats: some View {
        NavigationStack(path: $path) { ChatsView(path: $path) { tab = 2; settingsPath.append("proxy") } }
            .onAppear(perform: openAsked).onChange(of: mesh.openRequest) { _ in openAsked() }
    }
    /// The chat of a tapped notification
    private func openAsked() {
        guard let chat = mesh.openRequest else { return }
        mesh.openRequest = nil
        guard mesh.rooms.contains(where: { $0.id == chat }) else { return }
        tab = 0
        if path != [chat] { path = [chat] }
    }
    private var profile: some View { NavigationStack { MyProfileView() } }
    private var settings: some View {
        NavigationStack(path: $settingsPath) { SettingsView().navigationDestination(for: String.self) { _ in ProxyView() } }
    }

    private func tabButton(_ index: Int, _ title: String, _ icon: String) -> some View {
        Button { if tab != index { turns[index] += 1 }; tab = index } label: {
            VStack(spacing: 2) {
                MotionIcon(name: icon, play: .once(turns[index]), tint: tab == index ? .brand : .quiet)
                Text(title).font(.system(size: 12, weight: .medium))
            }
                .foregroundColor(tab == index ? .brand : .quiet)
                .frame(width: 92, height: 50)
                .background(tab == index ? Color.brand.opacity(0.12) : .clear, in: Capsule())
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(tab == index ? .isSelected : [])
    }
}

struct ChatsView: View {
    @EnvironmentObject var mesh: MeshManager
    @Binding var path: [String]
    var onProxy: () -> Void = {}
    @State private var query = ""
    @State private var searching = false
    @State private var profileUser: RemoteUserProfile?
    @State private var toDelete: ChatRoom?
    @State private var grouping = false
    @State private var folder = "" // "archive", "asks" or the usual list
    @State private var groups = 0
    @State private var searched = false
    @FocusState private var searchFocused: Bool

    private var rooms: [ChatRoom] {
        mesh.rooms.filter { mesh.isRich($0.id) }.sorted {
            let a = $0.pinned == true, b = $1.pinned == true
            return a == b ? $0.lastMessageDate > $1.lastMessageDate : a
        }
    }
    private var stored: [ChatRoom] { rooms.filter { place($0) == "archive" } }
    private var asking: [ChatRoom] { rooms.filter { place($0) == "asks" } }
    private func place(_ room: ChatRoom) -> String { room.asks == true ? "asks" : room.archived == true ? "archive" : "" }
    private var foundRooms: [ChatRoom] {
        let q = OnlineRelayManager.clean(query)
        return q.isEmpty ? rooms.filter { place($0) == folder } : rooms.filter { room in
            room.title.lowercased().contains(q)
                || mesh.peerUsername(room.id).flatMap { mesh.profiles[$0]?.shownName.lowercased().contains(q) } == true
        }
    }

    /// Words inside the messages
    private var foundMessages: [ChatMessage] {
        let words = query.trimmingCharacters(in: .whitespaces)
        guard words.count > 1 else { return [] }
        let all = rooms.flatMap { mesh.messagesByChat[$0.id] ?? [] }.filter { $0.kind != "note" && $0.text.localizedCaseInsensitiveContains(words) }
        return Array(all.sorted { $0.timestamp > $1.timestamp }.prefix(50))
    }

    var body: some View {
        List {
            if folder.isEmpty, OnlineRelayManager.clean(query).isEmpty {
                if !asking.isEmpty { folderRow("asks", "Запросы", "person.badge.plus", asking.count) }
                if !stored.isEmpty {
                    let unread = stored.reduce(0) { $0 + ($1.unread ?? 0) }
                    folderRow("archive", "Архив", "archivebox", unread > 0 ? unread : stored.count)
                }
            }
            ForEach(foundRooms) { room in
                Button { path = [room.id] } label: { ChatRow(room: room) }
                    .buttonStyle(.plain)
                    .plainRow()
                    .swipeActions(edge: .leading) {
                        Button { toggle(room) } label: {
                            Label(room.pinned == true ? "Открепить" : "Закрепить", systemImage: room.pinned == true ? "pin.slash" : "pin")
                        }
                        .tint(Color.brandFill)
                    }
                    .swipeActions(edge: .trailing) { deleteButton(room) }
                    .contextMenu {
                        Button { toggle(room) } label: {
                            Label(room.pinned == true ? "Открепить" : "Закрепить", systemImage: "pin")
                        }
                        if let user = mesh.peerUsername(room.id) {
                            if mesh.isMuted(user) {
                                Button { mesh.setMuted(false, user) } label: { Label("Включить звук", systemImage: "bell") }
                            } else {
                                Menu {
                                    Button("На час") { mesh.setMuted(true, user, hours: 1) }
                                    Button("На 8 часов") { mesh.setMuted(true, user, hours: 8) }
                                    Button("На 2 дня") { mesh.setMuted(true, user, hours: 48) }
                                    Button("Навсегда") { mesh.setMuted(true, user) }
                                } label: { Label("Без звука", systemImage: "bell.slash") }
                            }
                        }
                        if (room.unread ?? 0) > 0 {
                            Button { mesh.markRead(room.id) } label: { Label("Прочитано", systemImage: "checkmark.message") }
                        } else if room.id != MeshManager.savedId, mesh.messagesByChat[room.id]?.isEmpty == false {
                            Button { markUnread(room) } label: { Label("Непрочитанное", systemImage: "message.badge") }
                        }
                        if rooms.filter({ ($0.unread ?? 0) > 0 }).count > 1 {
                            Button { rooms.forEach { mesh.markRead($0.id) } } label: { Label("Прочитать все", systemImage: "checkmark.message") }
                        }
                        if room.id != MeshManager.savedId {
                            Button { putAway(room) } label: { Label(room.archived == true ? "Вернуть из архива" : "В архив", systemImage: "archivebox") }
                        }
                        deleteButton(room)
                    }
            }

            if !OnlineRelayManager.clean(query).isEmpty {
                Text("Люди").font(.headline).foregroundColor(.quiet).padding(.top, 12).padding(.horizontal, 20).plainRow()
                let people = mesh.onlineRelay.searchResults.filter { $0.username != mesh.myUsername }
                if people.isEmpty {
                    VStack(spacing: 6) {
                        if foundRooms.isEmpty { MotionIcon(name: "under", play: .once(1), size: 132) }
                        Text("Никого не нашли").foregroundColor(.quiet)
                    }
                    .frame(maxWidth: .infinity, alignment: foundRooms.isEmpty ? .center : .leading).padding(.horizontal, 20).plainRow()
                }
                ForEach(people) { user in
                    Button { profileUser = user } label: { personRow(user) }.buttonStyle(.plain).plainRow()
                }
                let found = foundMessages
                if !found.isEmpty { Text("Сообщения").font(.headline).foregroundColor(.quiet).padding(.top, 12).padding(.horizontal, 20).plainRow() }
                ForEach(found) { msg in
                    Button { mesh.jump = msg.id; path = [msg.chatId] } label: { FoundRow(msg: msg, words: query.trimmingCharacters(in: .whitespaces)) }.buttonStyle(.plain).plainRow()
                }
            } else if folder.isEmpty, !rooms.contains(where: { $0.id != MeshManager.savedId }) {
                VStack(spacing: 10) {
                    MotionIcon(name: "friend", play: .once(1), size: 132)
                    Text("Здесь появятся чаты").font(.title2.weight(.semibold)).foregroundColor(.ink)
                    Text("Найди человека по @имени и напиши ему").foregroundColor(.quiet)
                    Button("Найти человека", action: openSearch)
                        .font(.headline).foregroundColor(.white)
                        .padding(.horizontal, 22).frame(height: 48)
                        .background(Color.brandFill, in: Capsule())
                        .buttonStyle(.plain)
                        .padding(.top, 8)
                }
                .multilineTextAlignment(.center)
                .frame(maxWidth: .infinity)
                .padding(.top, 90)
                .plainRow()
            }
            Color.clear.frame(height: 70).plainRow()
        }
        .listStyle(.plain)
        .scrollContentBackground(.hidden)
        .scrollDismissesKeyboard(.immediately)
        .background(Color.paper.ignoresSafeArea())
        .safeAreaInset(edge: .top, spacing: 8) { header }
        .overlay(alignment: .bottomTrailing) { ProxyCircle(onTap: onProxy).padding(.trailing, 16).padding(.bottom, 84) }
        .toolbar(.hidden, for: .navigationBar)
        .navigationDestination(for: String.self) { ChatView(chatId: $0) }
        .onChange(of: asking.isEmpty) { if $0, folder == "asks" { folder = "" } }
        .onChange(of: query) { mesh.onlineRelay.searchUsers(query: $0) }
        .onAppear { for room in rooms { mesh.peerUsername(room.id).map { mesh.withPeer($0) { _ in } } } }
        .sheet(item: $profileUser) { user in
            PersonView(username: user.username) {
                profileUser = nil
                closeSearch()
                path = [mesh.openOnlineChat(username: user.username).id]
            }
        }
        .sheet(isPresented: $grouping) { NewGroupSheet { path = [$0] } }
        .confirmationDialog(toDelete.flatMap { mesh.peerUsername($0.id) }.map(MeshManager.isGroupKey) == true ? "Выйти из группы и удалить чат?" : "Удалить чат с этого телефона?", isPresented: Binding(get: { toDelete != nil }, set: { if !$0 { toDelete = nil } }), titleVisibility: .visible) {
            Button("Удалить чат", role: .destructive) { toDelete.map { mesh.deleteRoom(chatId: $0.id) } }
        }
    }

    private func folderRow(_ key: String, _ title: String, _ icon: String, _ count: Int) -> some View {
        Button { withAnimation(.soft(0.25)) { folder = key } } label: {
            HStack(spacing: 28) {
                Image(systemName: icon).font(.system(size: 20)).foregroundColor(.quiet).frame(width: 28)
                Text(title).font(.system(size: 16)).foregroundColor(.ink)
                Spacer()
                Text("\(count)").font(.system(size: 13)).foregroundColor(.quiet)
            }
            .padding(.horizontal, 32).frame(minHeight: 48).contentShape(Rectangle())
        }
        .buttonStyle(.plain).plainRow()
    }

    private var header: some View {
        HStack(spacing: 8) {
            if searching {
                HStack(spacing: 8) {
                    Image(systemName: "magnifyingglass").foregroundColor(.quiet)
                    TextField("Люди и сообщения", text: $query)
                        .foregroundColor(.ink)
                        .focused($searchFocused)
                        .autocorrectionDisabled()
                        .textInputAutocapitalization(.never)
                }
                .padding(.horizontal, 16).frame(height: 44)
                .glass(Capsule())
                Button(action: closeSearch) { GlassMotion(name: "search", play: .turn(true), from: false) }.accessibilityLabel("Закрыть поиск")
            } else {
                HStack(spacing: 8) {
                    if !folder.isEmpty {
                        Button { withAnimation(.soft(0.25)) { folder = "" } } label: { Image(systemName: "chevron.left").font(.system(size: 17, weight: .semibold)).foregroundColor(.ink).frame(width: 28, height: 44).contentShape(Rectangle()) }
                            .accessibilityLabel("Назад к чатам")
                    }
                    Text(folder == "archive" ? "Архив" : folder == "asks" ? "Запросы" : "Чаты").font(.system(size: 20, weight: .semibold)).foregroundColor(.ink)
                    if !mesh.onlineRelay.isConnected {
                        ProgressView().controlSize(.small).accessibilityLabel("Подключение")
                    }
                }
                .padding(.horizontal, 18).frame(height: 44)
                .glass(Capsule())
                Spacer()
                Button { groups += 1; grouping = true } label: { GlassMotion(name: "people", play: .once(groups)) }.accessibilityLabel("Новая группа")
                Button(action: openSearch) { GlassMotion(name: "search", play: .turn(false), from: searched) }.accessibilityLabel("Поиск и новый чат")
            }
        }
        .buttonStyle(.plain)
        .padding(.horizontal, 14)
        .padding(.top, 4)
    }

    private func openSearch() { searched = true; withAnimation(.snappy) { searching = true }; searchFocused = true }
    private func closeSearch() { searchFocused = false; query = ""; withAnimation(.snappy) { searching = false } }

    /// An archived chat comes back with the next message, unless it is muted
    private func putAway(_ room: ChatRoom) {
        guard let i = mesh.rooms.firstIndex(where: { $0.id == room.id }) else { return }
        withAnimation(.soft(0.25)) {
            mesh.rooms[i].archived = room.archived == true ? nil : true
            if mesh.rooms[i].archived == true { mesh.rooms[i].pinned = false }
            if stored.isEmpty { folder = "" }
        }
        mesh.saveHistory()
    }

    private func markUnread(_ room: ChatRoom) {
        guard let i = mesh.rooms.firstIndex(where: { $0.id == room.id }) else { return }
        mesh.rooms[i].unread = 1
        mesh.saveHistory()
    }

    private func toggle(_ room: ChatRoom) {
        guard let i = mesh.rooms.firstIndex(where: { $0.id == room.id }) else { return }
        withAnimation { mesh.rooms[i].pinned = !(room.pinned ?? false) }
        mesh.saveHistory()
    }

    private func deleteButton(_ room: ChatRoom) -> some View {
        Button { toDelete = room } label: { Label("Удалить", systemImage: "trash") }.tint(.red)
    }

    private func personRow(_ user: RemoteUserProfile) -> some View {
        HStack(spacing: 14) {
            Avatar(name: user.shownName, tone: PersonTone(username: user.username, custom: user.color), photo: user.avatarImageData, size: 46, isOnline: user.isOnlineNow)
            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 4) {
                    Text(user.shownName).font(.system(size: 17, weight: .medium)).foregroundColor(.ink)
                    if let badge = user.shownBadge { BadgeView(badge: badge, size: 16) }
                }
                Text("@\(user.username)").font(.subheadline).foregroundColor(.quiet)
            }
            Spacer()
        }
        .padding(.horizontal, 20).padding(.vertical, 8)
        .contentShape(Rectangle())
    }
}

private extension View {
    func plainRow() -> some View {
        listRowSeparator(.hidden).listRowBackground(Color.clear).listRowInsets(EdgeInsets())
    }
}

/// A message with the words that were looked for, from a little before them
private struct FoundRow: View {
    @EnvironmentObject var mesh: MeshManager
    let msg: ChatMessage
    let words: String

    private var line: Text {
        let shown = Marks.plain(msg.text)
        guard let hit = shown.range(of: words, options: [.caseInsensitive, .diacriticInsensitive]) else { return Text(shown).foregroundColor(.quiet) }
        let far = shown.distance(from: shown.startIndex, to: hit.lowerBound) > 24
        let start = far ? shown.index(hit.lowerBound, offsetBy: -16) : shown.startIndex
        return Text((far ? "…" : "") + shown[start..<hit.lowerBound]).foregroundColor(.quiet)
            + Text(shown[hit]).foregroundColor(.ink).fontWeight(.medium) + Text(shown[hit.upperBound...]).foregroundColor(.quiet)
    }

    var body: some View {
        let user = mesh.peerUsername(msg.chatId) ?? ""
        let name = mesh.profiles[user]?.shownName ?? mesh.rooms.first { $0.id == msg.chatId }?.title ?? ""
        HStack(spacing: 14) {
            if msg.chatId == MeshManager.savedId { SavedAvatar(size: 46) } else { Avatar(name: name, tone: mesh.tone(user), photo: mesh.profiles[user]?.avatarImageData, size: 46) }
            VStack(alignment: .leading, spacing: 2) {
                HStack {
                    Text(name).font(.system(size: 17, weight: .medium)).foregroundColor(.ink).lineLimit(1)
                    Spacer()
                    Text(When.short(msg.timestamp)).font(.footnote).foregroundColor(.quiet)
                }
                line.font(.system(size: 15)).lineLimit(1)
            }
        }
        .padding(.horizontal, 20).padding(.vertical, 8).contentShape(Rectangle())
    }
}

struct ChatRow: View {
    @EnvironmentObject var mesh: MeshManager
    @AppStorage(Pref.dense) private var dense = false
    let room: ChatRoom

    var body: some View {
        let user = mesh.peerUsername(room.id)
        let profile = user.flatMap { mesh.profiles[$0] }
        let tone = mesh.tone(user ?? room.id)
        let unread = room.unread ?? 0
        let last = mesh.messagesByChat[room.id]?.last
        HStack(spacing: 14) {
            if room.id == MeshManager.savedId { SavedAvatar(size: dense ? 42 : 52) } else {
                Avatar(name: profile?.shownName ?? room.title, tone: tone, photo: profile?.avatarImageData, size: dense ? 42 : 52, isOnline: profile?.isOnlineNow ?? false)
            }
            VStack(alignment: .leading, spacing: 3) {
                HStack(spacing: 5) {
                    Text(profile?.shownName ?? room.title)
                        .font(.system(size: 17, weight: unread > 0 ? .semibold : .medium)).foregroundColor(.ink).lineLimit(1)
                    if let badge = profile?.shownBadge { BadgeView(badge: badge, size: 17) }
                    if let user = user, mesh.isMuted(user) {
                        Image(systemName: "bell.slash").font(.caption).foregroundColor(.quiet).accessibilityLabel("Без звука")
                    }
                    Spacer(minLength: 8)
                    if let last = last {
                        if last.isFromMe && user != nil { StatusMark(status: last.status, color: .quiet) }
                        Text(When.short(last.timestamp)).font(.footnote).foregroundColor(.quiet)
                    }
                }
                HStack(spacing: 8) {
                    preview(user, last, tone)
                        .font(.system(size: 15)).lineLimit(1)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    if unread > 0 {
                        Text("\(unread)").font(.footnote.weight(.semibold)).foregroundColor(.white)
                            .padding(.horizontal, 7).frame(minWidth: 22, minHeight: 22)
                            .background(tone.fill, in: Capsule())
                            .accessibilityLabel("Непрочитанных: \(unread)")
                    } else if room.pinned == true {
                        Image(systemName: "pin.fill").font(.caption).foregroundColor(.quiet).accessibilityLabel("Закреплён")
                    }
                }
            }
        }
        .padding(.horizontal, 12).padding(.vertical, dense ? 4 : 11)
        .background(unread > 0 ? tone.wash : .clear, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .padding(.horizontal, 8).padding(.vertical, 1)
        .contentShape(Rectangle())
    }

    private func preview(_ user: String?, _ last: ChatMessage?, _ tone: PersonTone) -> Text {
        if let user = user, mesh.typingUntil[user] != nil { return Text("печатает…").foregroundColor(tone.text) }
        if let draft = room.draft, !draft.isEmpty {
            return Text("Черновик: ").foregroundColor(.danger) + Text(draft).foregroundColor(.quiet)
        }
        if let last = last, let user = user, MeshManager.isGroupKey(user), last.kind != "note" {
            return Text(last.isFromMe ? "Ты: " : "\(last.senderName): ").foregroundColor(.ink) + Text(Marks.plain(last.text)).foregroundColor(.quiet)
        }
        return Text((last?.text).map(Marks.plain) ?? (room.id == MeshManager.savedId ? "Видишь только ты" : "Нет сообщений")).foregroundColor(.quiet)
    }
}

struct StatusMark: View {
    let status: DeliveryStatus
    let color: Color

    var body: some View {
        Group {
            switch status {
            case .failed: Image(systemName: "exclamationmark.circle.fill").foregroundColor(.danger).accessibilityLabel("Не доставлено")
            default:
                let (system, label) = status == .sending ? ("clock", "Отправляется") : status == .sent ? ("checkmark", "Отправлено") : status == .delivered ? ("checkmark.circle", "Доставлено") : ("checkmark.circle.fill", "Прочитано")
                MotionIcon(name: "status", play: .status(status), tint: color, size: 15, system: system).accessibilityElement().accessibilityLabel(label)
            }
        }
        .font(.system(size: 11, weight: .semibold))
    }
}
