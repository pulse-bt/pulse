import AVFoundation
import SwiftUI
import PhotosUI
import QuickLook

struct ChatView: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let chatId: String

    @State private var text = ""
    @State private var replyTo: ChatMessage?
    @State private var editing: ChatMessage?
    @State private var forwarding: [ChatMessage] = []
    @State private var deleting: [ChatMessage] = []
    @State private var chosen: Set<String> = [] // several messages at once
    @State private var firstNew: String? // the first message that was not read when the chat opened
    @State private var photo: ChatMessage?
    @State private var movie: ChatMessage?
    @State private var document: URL?
    @State private var fileCard: ChatMessage?
    @State private var exporting: ChatMessage?
    @State private var mentioned: String?
    @State private var picking = false
    @State private var pickingMovie = false
    @State private var pickedMovie: PhotosPickerItem?
    @State private var pickingFile = false
    @State private var shooting = false
    @State private var circling = false
    @State private var polling = false
    @State private var stickers = false
    @State private var making = false
    @State private var preparing = false
    @State private var picked: [PhotosPickerItem] = []
    @State private var ttl: TTLOption = .off
    @State private var showPerson = false
    @State private var searching = false
    @State private var days = false
    @State private var day = Date()
    @State private var dayTarget: String?
    @State private var query = ""
    @State private var lastTyping = Date.distantPast
    @FocusState private var focused: Bool

    private var saved: Bool { chatId == MeshManager.savedId }
    private var user: String { mesh.peerUsername(chatId) ?? "" }
    private var tone: PersonTone { mesh.tone(user.isEmpty ? chatId : user) }
    private var profile: RemoteUserProfile? { mesh.profiles[user] }
    private var group: ChatRoom? { mesh.groupRoom(user) }
    private var pinned: ChatMessage? { mesh.rooms.first { $0.id == chatId }?.pinnedId.flatMap { mesh.message($0, in: chatId) } }
    private var title: String { profile?.shownName ?? mesh.rooms.first { $0.id == chatId }?.title ?? "@\(user)" }
    private var messages: [ChatMessage] {
        let all = mesh.messagesByChat[chatId] ?? []
        let q = query.trimmingCharacters(in: .whitespaces)
        return searching && !q.isEmpty ? all.filter { $0.text.localizedCaseInsensitiveContains(q) } : all
    }

    @StateObject private var scroll = ChatScroll()
    @State private var fresh = 0 // came while older messages were on the screen
    @State private var total = 0
    @State private var photos: [Data] = [] // chosen, waiting for a caption
    @State private var selecting: ChatMessage?
    @StateObject private var hold = CircleHold()
    @State private var pins = 1
    @State private var wasTyped = false // the microphone and the arrow are one icon that turns
    @ObservedObject private var walls = Walls.shared
    @ObservedObject private var callCenter = CallCenter.shared
    private var wall: Wall { walls.of(chatId) }

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                LazyVStack(spacing: 0) {
                    let list = messages
                    ForEach(rows(list), id: \.element.id) { i, msg in
                        let previous = i > 0 ? list[i - 1] : nil
                        let album = self.album(list, i)
                        let newDay = previous.map { !Calendar.current.isDate($0.timestamp, inSameDayAs: msg.timestamp) } ?? true
                        if newDay {
                            Text(When.day(msg.timestamp)).font(.footnote.weight(.medium)).foregroundColor(.quiet).padding(.horizontal, 12).padding(.vertical, 6)
                                .background(Color.paper.opacity(wall.kind == "photo" ? 0.8 : 0), in: Capsule()).padding(.vertical, 8)
                        }
                        if album.contains(where: { $0.id == firstNew }) {
                            Text("Новые сообщения").font(.footnote.weight(.medium)).foregroundColor(tone.text).padding(.horizontal, 12).padding(.vertical, 6)
                                .background(Color.card, in: Capsule()).padding(.vertical, 8)
                        }
                        if msg.kind == "note" { NoteRow(msg: msg).padding(.vertical, 8).id(msg.id) } else {
                        let next = i + album.count < list.count ? list[i + album.count] : nil
                        HStack(alignment: .bottom, spacing: 8) {
                        if group != nil, !msg.isFromMe { face(msg, last: !together(msg, next)) }
                        Bubble(
                            msg: msg, tone: tone, isGroup: (user.isEmpty && !saved || group != nil) && !together(previous, msg),
                            onReply: { replyTo = msg; editing = nil; focused = true },
                            onEdit: { editing = msg; replyTo = nil; text = msg.text; focused = true },
                            onForward: { forwarding = album },
                            onDelete: { deleting = album },
                            onPhoto: { focused = false; photo = $0 },
                            onOpen: { open(msg) },
                            onSelect: { selecting = msg },
                            onChoose: { focused = false; withAnimation(.soft(0.2)) { chosen = Set(album.map(\.id)) } },
                            onQuote: { id in withAnimation { proxy.scrollTo(row(id), anchor: .center) } },
                            album: album
                        )
                        }
                        .modifier(Choosing(active: !chosen.isEmpty, on: chosen.contains(msg.id), wash: tone.wash) { chosen.formSymmetricDifference(album.map(\.id)) })
                        .modifier(Arrive(msg: msg))
                        .transition(.asymmetric(insertion: .identity, removal: .identity))
                        .padding(.top, !newDay && !together(previous, msg) ? 10 : 3)
                        .id(msg.id)
                        }
                    }
                }
                .padding(.horizontal, 12)
                .padding(.bottom, 8)
                if !user.isEmpty, mesh.typingUntil[user] != nil {
                    MotionIcon(name: "typing", play: .loop, tint: tone.text, size: 28).padding(.horizontal, 14).padding(.vertical, 6).background(Color.card, in: Capsule()).accessibilityElement().accessibilityLabel("Печатает").frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 12).padding(.bottom, 6)
                        .transition(Pref.isCalm ? .opacity : .scale(scale: 0.6, anchor: .bottomLeading).combined(with: .opacity))
                }
                if messages.isEmpty && !searching && !user.isEmpty {
                    VStack(spacing: 8) {
                        Waving()
                        Text("Здесь пока пусто").font(.title3.weight(.semibold)).foregroundColor(.ink)
                        Text("Помаши, чтобы начать").foregroundColor(.quiet)
                        Button { mesh.sendSticker(0, in: chatId, ttl: .off, replyTo: nil) } label: {
                            Text("Помахать").font(.system(size: 17, weight: .semibold)).foregroundColor(.white).padding(.horizontal, 28).frame(height: 50).background(tone.fill, in: Capsule())
                        }
                        .buttonStyle(.plain).padding(.top, 10)
                    }
                    .padding(.top, 90)
                } else if messages.isEmpty {
                    Text(searching ? "Ничего не нашлось" : saved ? "Сохраняй сюда заметки, фото и файлы. Они остаются на этом телефоне" : "Напиши первое сообщение")
                        .multilineTextAlignment(.center).padding(.horizontal, 40)
                        .foregroundColor(.quiet).padding(.top, 180)
                }
                Color.clear.frame(height: 1).id("end").background(ScrollFinder(scroll: scroll))
            }
            .scrollDismissesKeyboard(.interactively)
            .overlay(alignment: .bottomTrailing) {
                if scroll.away {
                    Button { withAnimation(.soft(0.3)) { proxy.scrollTo("end", anchor: .bottom) } } label: {
                        GlassIcon(system: "chevron.down", tint: tone.text)
                            .overlay(alignment: .top) {
                                if fresh > 0 { Text("\(fresh)").font(.caption.weight(.semibold)).monospacedDigit().foregroundColor(.white).padding(.horizontal, 6).frame(minWidth: 20, minHeight: 20).background(tone.fill, in: Capsule()).offset(y: -10) }
                            }
                    }
                    .buttonStyle(.plain).padding(.trailing, 12).padding(.bottom, 8).transition(.opacity)
                    .accessibilityLabel(fresh > 0 ? "Вниз, новых сообщений: \(fresh)" : "Вниз")
                }
            }
            .animation(.soft(0.2), value: scroll.away)
            .onChange(of: scroll.away) { if !$0 { fresh = 0 } }
            .background { WallView(wall: wall, tone: tone).ignoresSafeArea() }
            .safeAreaInset(edge: .top, spacing: 0) {
                VStack(spacing: 0) {
                    if chosen.isEmpty { header } else { choiceBar }
                    if group != nil { GroupCallBar(key: user, tone: tone) }
                    if let msg = pinned { pinBar(msg) { withAnimation { proxy.scrollTo(row(msg.id), anchor: .center) } } }
                }
            }
            .safeAreaInset(edge: .bottom, spacing: 0) { if mesh.isBlocked(user) { blockedBar } else if mesh.rooms.first(where: { $0.id == chatId })?.asks == true { askBar } else { composer } }
            .onAppear {
                ttl = TTLOption(rawValue: UserDefaults.standard.integer(forKey: "pulse_timer_\(chatId)")) ?? .off
                if let id = mesh.jump, mesh.message(id, in: chatId) != nil {
                    mesh.jump = nil
                    // Rows get their real height only once drawn, so once more a little later
                    for delay in [0.05, 0.5] { DispatchQueue.main.asyncAfter(deadline: .now() + delay) { proxy.scrollTo(row(id), anchor: .center) } }
                    return
                }
                proxy.scrollTo("end", anchor: .bottom)
                scroll.hold(1.5)
            }
            .onChange(of: mesh.messagesByChat[chatId]?.last?.id) { _ in
                let list = mesh.messagesByChat[chatId] ?? []
                defer { total = list.count }
                // Reading older messages goes on undisturbed
                if scroll.away, list.last?.isFromMe != true { if list.count > total { fresh += 1 }; return }
                withAnimation(.easeOut(duration: 0.2)) { proxy.scrollTo("end", anchor: .bottom) }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.25) { scroll.hold(0.6) }
            }
            .onChange(of: dayTarget) { id in
                guard let id = id else { return }
                dayTarget = nil
                for delay in [0.3, 0.8] { DispatchQueue.main.asyncAfter(deadline: .now() + delay) { proxy.scrollTo(row(id), anchor: .top) } }
            }
            .onChange(of: mesh.typingUntil[user] != nil) { on in
                if on { DispatchQueue.main.asyncAfter(deadline: .now() + 0.1) { scroll.settle(animated: true) } }
            }
            .animation(.soft(0.35), value: mesh.typingUntil[user] != nil)
            .onChange(of: focused) { on in
                guard on else { return }
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.3) { scroll.settle(animated: true) }
            }
        }
        .toolbar(.hidden, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .onAppear {
            mesh.activeChatId = chatId
            if let count = mesh.rooms.first(where: { $0.id == chatId })?.unread, count > 0 {
                firstNew = (mesh.messagesByChat[chatId] ?? []).filter { !$0.isFromMe && $0.kind != "note" }.suffix(count).first?.id
            }
            mesh.markRead(chatId)
            total = mesh.messagesByChat[chatId]?.count ?? 0
            mesh.voiceAndNotify.next = { [weak mesh] id in
                guard let list = mesh?.messagesByChat[chatId], let i = list.firstIndex(where: { $0.id == id }), i + 1 < list.count,
                      list[i + 1].senderId == list[i].senderId, let audio = list[i + 1].audioData else { return nil }
                return (list[i + 1].id, audio)
            }
            text = mesh.rooms.first { $0.id == chatId }?.draft ?? ""
            if !user.isEmpty { mesh.withPeer(user, refresh: true) { _ in } }
            if group != nil { for member in mesh.groupPeers(user) { mesh.withPeer(member) { _ in } } } // names and faces in a group
        }
        .onDisappear {
            if mesh.activeChatId == chatId { mesh.activeChatId = nil }
            if mesh.voiceAndNotify.isRecording { mesh.voiceAndNotify.cancelRecording() }
            if let i = mesh.rooms.firstIndex(where: { $0.id == chatId }), editing == nil {
                mesh.rooms[i].draft = text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? nil : text
                mesh.saveHistory()
            }
        }
        .photosPicker(isPresented: $picking, selection: $picked, maxSelectionCount: 10, selectionBehavior: .ordered, matching: .images)
        .onChange(of: picked) { items in
            guard !items.isEmpty else { return }
            picked = []
            Task {
                for item in items { // one after another, so the order stays
                    guard let data = try? await item.loadTransferable(type: Data.self) else { continue }
                    await MainActor.run { if photos.count < 10 { photos.append(data) } }
                }
            }
        }
        .photosPicker(isPresented: $pickingMovie, selection: $pickedMovie, matching: .videos)
        .onChange(of: pickedMovie) { item in
            guard let item = item else { return }
            pickedMovie = nil
            preparing = true
            Task { @MainActor in
                if let film = try? await item.loadTransferable(type: PickedMovie.self) { await sendMovie(film.url) } else { mesh.notice = "Не удалось открыть видео" }
                preparing = false
            }
        }
        .sheet(isPresented: $pickingFile) {
            FilePicker { url in
                mesh.notice = mesh.sendFile(url, kind: "file", name: url.lastPathComponent, in: chatId, ttl: ttl, replyTo: replyTo)
                replyTo = nil
            }
            .ignoresSafeArea()
        }
        .fullScreenCover(isPresented: $shooting) {
            CameraPicker { photos.append($0) } onMovie: { url in
                preparing = true
                Task { @MainActor in
                    await sendMovie(url)
                    preparing = false
                }
            }
            .ignoresSafeArea()
        }
        .fullScreenCover(isPresented: $circling) {
            CircleRecorder(tone: tone, hold: hold) { clip in
                mesh.notice = mesh.sendFile(clip.url, kind: "circle", name: "circle.mp4", in: chatId, ttl: ttl, replyTo: replyTo, preview: clip.preview, size: clip.size, duration: clip.duration)
                replyTo = nil
            }
        }
        .fullScreenCover(item: $movie) { msg in if let url = msg.localFile { MovieViewer(url: url, poster: msg.preview) } }
        .quickLookPreview($document)
        .sheet(isPresented: $days) {
            VStack(spacing: 12) {
                DatePicker("День", selection: $day, in: ...Date(), displayedComponents: .date).datePickerStyle(.graphical).tint(tone.text)
                WideButton(title: "Показать") {
                    let all = mesh.messagesByChat[chatId] ?? [], start = Calendar.current.startOfDay(for: day)
                    days = false; searching = false; query = ""
                    dayTarget = (all.first { $0.timestamp >= start } ?? all.last)?.id
                }
            }
            .padding(20).presentationDetents([.height(480)])
        }
        .sheet(item: $fileCard) { msg in FileSheet(msg: msg, onSave: { later { exporting = msg } }, onOpen: { later { document = msg.localFile } }) }
        .sheet(item: $exporting) { msg in if let url = msg.localFile { ExportPicker(url: url).ignoresSafeArea() } }
        .sheet(isPresented: Binding(get: { mentioned != nil }, set: { if !$0 { mentioned = nil } })) {
            if let name = mentioned { PersonView(username: name, onSearch: { mentioned = nil }) { mentioned = nil; _ = mesh.openOnlineChat(username: name) } }
        }
        .environment(\.openURL, OpenURLAction { url in
            if url.scheme == "pulse-tag" {
                withAnimation(.snappy) { searching = true; query = "#" + (url.absoluteString.dropFirst("pulse-tag:".count).removingPercentEncoding ?? "") }
                return .handled
            }
            guard url.scheme == "pulse-user" else { return .systemAction }
            let name = String(url.absoluteString.dropFirst("pulse-user:".count))
            if name != mesh.myUsername { focused = false; mentioned = name }
            return .handled
        })
        .alert(mesh.notice ?? "", isPresented: Binding(get: { mesh.notice != nil }, set: { if !$0 { mesh.notice = nil } })) { Button("Понятно") {} }
        .sheet(isPresented: $showPerson) {
            if group != nil { GroupView(key: user) } else { PersonView(username: user, onSearch: { showPerson = false; searching = true }) { showPerson = false } }
        }
        .sheet(item: $selecting) { SelectText(text: $0.text).presentationDetents([.medium, .large]) }
        .sheet(isPresented: $polling) { PollSheet(chatId: chatId) }
        .sheet(isPresented: $making) { StickerMaker() }
        .sheet(isPresented: Binding(get: { !forwarding.isEmpty }, set: { if !$0 { forwarding = [] } })) { ForwardSheet(list: forwarding) { chosen = [] } }
        .overlay { if let msg = photo { PhotoViewer(id: msg.id, data: msg.imageData ?? Data()) { photo = nil }.id(msg.id) } }
        .confirmationDialog(deleting.count > 1 ? "Удалить выбранные сообщения: \(deleting.count)?" : "Удалить сообщение?", isPresented: Binding(get: { !deleting.isEmpty }, set: { if !$0 { deleting = [] } }), titleVisibility: .visible) {
            if deleting.allSatisfy(\.isFromMe) && !user.isEmpty || mesh.isAdmin(chatId) {
                Button(group == nil ? "Удалить у обоих" : "Удалить у всех", role: .destructive) { remove(forBoth: true) }
            }
            Button("Удалить у меня", role: .destructive) { remove(forBoth: false) }
        }
    }

    private func remove(forBoth: Bool) {
        deleting.forEach { mesh.delete($0, forBoth: forBoth) }
        deleting = []
        chosen = []
    }

    // MARK: Several messages

    private var choiceBar: some View {
        let list = (mesh.messagesByChat[chatId] ?? []).filter { chosen.contains($0.id) }
        let texts = list.filter(\.isText).map(\.text)
        return HStack(spacing: 8) {
            Button { chosen = [] } label: { GlassIcon(system: "xmark", tint: tone.text) }.accessibilityLabel("Снять выбор")
            Text("Выбрано: \(list.count)").font(.system(size: 16, weight: .semibold)).foregroundColor(.ink).lineLimit(1)
                .padding(.horizontal, 16).frame(maxWidth: .infinity, minHeight: 44, alignment: .leading).glass(Capsule(), tint: tone.text)
            if !texts.isEmpty {
                Button { UIPasteboard.general.string = texts.joined(separator: "\n"); chosen = [] } label: { GlassIcon(system: "doc.on.doc", tint: tone.text) }.accessibilityLabel("Скопировать")
            }
            if list.allSatisfy(mesh.canForward) {
                Button { forwarding = list } label: { GlassIcon(system: "arrowshape.turn.up.right", tint: tone.text) }.accessibilityLabel("Переслать")
            }
            Button { deleting = list } label: { GlassIcon(system: "trash", tint: .danger) }.accessibilityLabel("Удалить")
        }
        .buttonStyle(.plain).padding(.horizontal, 12).padding(.top, 4).padding(.bottom, 6)
    }

    // MARK: Header

    private var header: some View {
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                Button { dismiss() } label: { GlassIcon(system: "chevron.left", tint: tone.text) }.accessibilityLabel("Назад")
                Button { if !user.isEmpty { showPerson = true } } label: {
                    HStack(spacing: 10) {
                        if saved { SavedAvatar(size: 34) } else { Avatar(name: title, tone: tone, photo: profile?.avatarImageData, size: 34) }
                        VStack(alignment: .leading, spacing: 0) {
                            HStack(spacing: 5) {
                                Text(title).font(.system(size: 16, weight: .semibold)).foregroundColor(.ink).lineLimit(1)
                                if let badge = profile?.shownBadge { BadgeView(badge: badge, size: 16) }
                            }
                            Text(mesh.typingUntil[user] != nil ? "печатает…" : saved ? "видишь только ты" : group.map { $0.left == true ? "ты не в группе" : GroupView.count($0.memberIds.count) } ?? profile?.statusText ?? "")
                                .font(.system(size: 12)).foregroundColor(mesh.typingUntil[user] != nil ? tone.text : .quiet).lineLimit(1)
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(.leading, 5).padding(.trailing, 14)
                    .frame(height: 44)
                    .contentShape(Capsule())
                    .glass(Capsule(), tint: tone.text)
                }
                if !user.isEmpty && group == nil {
                    Button { focused = false; CallCenter.shared.start(user) } label: { GlassMotion(name: "call", play: .turn(callCenter.isBusy && callCenter.user == user), tint: tone.text) }.accessibilityLabel("Позвонить")
                }
                if let group = group, group.left != true {
                    Button { focused = false; GroupCall.shared.join(user) } label: { GlassMotion(name: "call", play: .turn(false), tint: tone.text) }.accessibilityLabel("Позвонить всем")
                }
                Button { withAnimation(.snappy) { searching.toggle(); query = "" } } label: {
                    GlassMotion(name: "search", play: .turn(searching), tint: tone.text)
                }
                .accessibilityLabel(searching ? "Закрыть поиск" : "Поиск в чате")
            }
            .buttonStyle(.plain)
            if searching {
                HStack(spacing: 0) {
                    TextField("Искать в чате", text: $query).foregroundColor(.ink).padding(.leading, 16)
                    Button { focused = false; days = true } label: { Image(systemName: "calendar").foregroundColor(.quiet).frame(width: 44, height: 44).contentShape(Rectangle()) }
                        .buttonStyle(.plain).accessibilityLabel("Найти по дате")
                }
                .frame(height: 44).glass(Capsule())
            }
        }
        .padding(.horizontal, 12)
        .padding(.top, 4)
        .padding(.bottom, 6)
    }

    private func pinBar(_ msg: ChatMessage, _ show: @escaping () -> Void) -> some View {
        HStack(spacing: 10) {
            Button(action: show) {
                HStack(spacing: 10) {
                    MotionIcon(name: "pin", play: .once(pins), tint: tone.text, size: 18)
                    Text(Marks.plain(msg.text)).font(.subheadline).foregroundColor(.ink).lineLimit(1)
                    Spacer(minLength: 0)
                }
                .frame(height: 44).contentShape(Rectangle())
            }
            .accessibilityLabel("Закреплено: \(Marks.plain(msg.text))")
            Button { mesh.pin(nil, in: chatId) } label: { Image(systemName: "xmark").font(.footnote).foregroundColor(.quiet).frame(width: 40, height: 44) }.accessibilityLabel("Открепить")
        }
        .buttonStyle(.plain).padding(.leading, 16).padding(.trailing, 4).glass(Capsule()).padding(.horizontal, 12).padding(.bottom, 6)
    }

    // MARK: Composer

    /// The word after "@" that is being typed now, in a group
    private var hints: [String] {
        guard let room = group, let word = text.split(whereSeparator: { $0 == " " || $0 == "\n" }).last, word.first == "@", text.last?.isWhitespace != true else { return [] }
        let start = word.dropFirst().lowercased()
        return room.memberIds.filter { $0 != mesh.myUsername && ($0.hasPrefix(start) || mesh.displayName($0).lowercased().hasPrefix(start)) }.prefix(6).map { $0 }
    }

    private var canSend: Bool { !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || !photos.isEmpty && editing == nil }

    /// Two messages of one person in a row, on one day
    private func together(_ a: ChatMessage?, _ b: ChatMessage?) -> Bool {
        guard let a = a, let b = b, a.kind != "note", b.kind != "note" else { return false }
        return a.isFromMe == b.isFromMe && a.senderId == b.senderId && Calendar.current.isDate(a.timestamp, inSameDayAs: b.timestamp)
    }

    /// In a group the face stands by the last message of a row from one person
    @ViewBuilder private func face(_ msg: ChatMessage, last: Bool) -> some View {
        if last {
            let person = mesh.profiles[msg.senderId]
            Button { focused = false; mentioned = msg.senderId } label: {
                Avatar(name: person?.shownName ?? msg.senderName, tone: mesh.tone(msg.senderId), photo: person?.avatarImageData, size: 34)
            }
            .buttonStyle(.plain).accessibilityLabel("Профиль: \(person?.shownName ?? msg.senderName)")
        } else {
            Color.clear.frame(width: 34, height: 1)
        }
    }

    /// A stranger wrote: let in or block
    private var askBar: some View {
        VStack(spacing: 10) {
            Text("Пока не примешь, человек не узнает, что ты это видишь").font(.subheadline).foregroundColor(.quiet).multilineTextAlignment(.center)
            WideButton(title: "Принять") { mesh.letIn(chatId) }
            WideButton(title: "Заблокировать", soft: true, danger: true) { mesh.setBlocked(true, user); dismiss() }
        }
        .padding(14).glass(RoundedRectangle(cornerRadius: 24, style: .continuous)).padding(.horizontal, 12).padding(.bottom, 8)
    }

    /// The photos that were sent together with the one at `i`, which is the first of them
    private func album(_ list: [ChatMessage], _ i: Int) -> [ChatMessage] {
        list[i].album == nil ? [list[i]] : Array(list[i...].prefix { oneAlbum($0, list[i]) })
    }
    /// An album is drawn by its first photo, the others have no row
    private func rows(_ list: [ChatMessage]) -> [(offset: Int, element: ChatMessage)] {
        Array(list.enumerated()).filter { $0.offset == 0 || !oneAlbum(list[$0.offset - 1], $0.element) }
    }
    private func row(_ id: String) -> String {
        let list = messages
        guard var i = list.firstIndex(where: { $0.id == id }) else { return id }
        while i > 0, oneAlbum(list[i - 1], list[i]) { i -= 1 }
        return list[i].id
    }
    private func oneAlbum(_ a: ChatMessage?, _ b: ChatMessage) -> Bool {
        guard let a = a, let key = a.album else { return false }
        return key == b.album && a.isFromMe == b.isFromMe && a.senderId == b.senderId
    }

    private var blockedBar: some View {
        VStack(spacing: 10) {
            Text("Контакт заблокирован").font(.subheadline).foregroundColor(.quiet)
            WideButton(title: "Разблокировать", soft: true) { mesh.setBlocked(false, user) }
        }
        .padding(14).glass(RoundedRectangle(cornerRadius: 24, style: .continuous)).padding(.horizontal, 12).padding(.bottom, 8)
    }

    @ViewBuilder private var composer: some View {
        if group?.left == true {
            Text("Ты больше не в этой группе").font(.subheadline).foregroundColor(.quiet).frame(maxWidth: .infinity).frame(height: 56)
        } else { fields }
    }

    private var fields: some View {
        VStack(spacing: 6) {
            if !hints.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 6) {
                        ForEach(hints, id: \.self) { name in
                            Button { text = String(text.dropLast(text.reversed().prefix { $0 != "@" }.count)) + name + " " } label: {
                                HStack(spacing: 6) {
                                    Avatar(name: mesh.displayName(name), tone: mesh.tone(name), photo: mesh.profiles[name]?.avatarImageData, size: 26)
                                    Text(mesh.displayName(name)).font(.subheadline).foregroundColor(.ink)
                                }
                                .padding(.leading, 7).padding(.trailing, 14).frame(height: 44).glass(Capsule())
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
            }
            if let msg = editing ?? replyTo {
                HStack(spacing: 10) {
                    Image(systemName: editing != nil ? "pencil" : "arrowshape.turn.up.left").foregroundColor(tone.text)
                    VStack(alignment: .leading, spacing: 1) {
                        Text(editing != nil ? "Изменение" : msg.isFromMe ? "Ответ себе" : "Ответ: \(group == nil ? title : msg.senderName)").font(.footnote.weight(.semibold)).foregroundColor(tone.text)
                        Text(Marks.plain(msg.text)).font(.footnote).foregroundColor(.quiet).lineLimit(1)
                    }
                    Spacer()
                    Button {
                        if editing != nil { text = "" }
                        editing = nil
                        replyTo = nil
                    } label: { Image(systemName: "xmark").foregroundColor(.quiet).frame(width: 36, height: 36) }
                        .accessibilityLabel("Отмена")
                }
                .padding(.leading, 16).padding(.trailing, 6).frame(height: 48)
                .glass(RoundedRectangle(cornerRadius: 20, style: .continuous))
            }
            if !photos.isEmpty && editing == nil {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(Array(photos.enumerated()), id: \.offset) { i, data in
                            Color.card.frame(width: 72, height: 72)
                                .overlay { if let image = AvatarCache.image(data) { Image(uiImage: image).resizable().scaledToFill() } }
                                .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                                .overlay(alignment: .topTrailing) {
                                    Button { photos.remove(at: i) } label: {
                                        Image(systemName: "xmark").font(.system(size: 11, weight: .semibold)).foregroundColor(.white).frame(width: 22, height: 22)
                                            .background(.black.opacity(0.55), in: Circle()).frame(width: 36, height: 36).contentShape(Rectangle())
                                    }
                                    .buttonStyle(.plain).accessibilityLabel("Убрать фото")
                                }
                        }
                    }
                    .padding(8)
                }
                .glass(RoundedRectangle(cornerRadius: 20, style: .continuous))
            }
            if preparing {
                HStack(spacing: 10) { ProgressView().controlSize(.small); Text("Готовим видео…").font(.footnote).foregroundColor(.ink) }
                    .padding(.horizontal, 16).frame(height: 36).glass(Capsule())
            }
            HStack(alignment: .bottom, spacing: 8) {
                if !mesh.voiceAndNotify.isRecording {
                    Menu {
                        Button { picking = true } label: { Label("Фото", systemImage: "photo") }
                        Button { pickingMovie = true } label: { Label("Видео", systemImage: "video") }.disabled(preparing)
                        Button { pickingFile = true } label: { Label("Файл", systemImage: "doc") }
                        if !saved { Button { polling = true } label: { Label("Опрос", systemImage: "chart.bar") } }
                        if UIImagePickerController.isSourceTypeAvailable(.camera) {
                            Button { shoot { shooting = true } } label: { Label("Снять", systemImage: "camera") }.disabled(preparing)
                        }
                        Picker(selection: Binding(get: { ttl }, set: { ttl = $0; UserDefaults.standard.set($0.rawValue, forKey: "pulse_timer_\(chatId)") })) {
                            ForEach(TTLOption.allCases) { Text($0.label).tag($0) }
                        } label: { Label("Самоуничтожение", systemImage: "timer") }
                            .pickerStyle(.menu)
                    } label: { GlassIcon(system: ttl == .off ? "plus" : "timer", tint: tone.text) }
                        .accessibilityLabel("Прикрепить")
                    HStack(alignment: .bottom, spacing: 0) {
                        TextField(!photos.isEmpty ? "Подпись" : ttl == .off ? (saved ? "Заметка" : "Сообщение") : "Исчезнет через \(ttl.label)", text: $text, axis: .vertical)
                            .lineLimit(1...6)
                            .foregroundColor(.ink)
                            .focused($focused)
                            .padding(.leading, 16).padding(.vertical, 11)
                        if !canSend && editing == nil {
                            fieldButton("smile", .turn(stickers), "Стикеры") {
                                withAnimation(.snappy) { stickers.toggle() }
                                focused = !stickers
                            }
                        }
                    }
                        .padding(.trailing, canSend ? 16 : 4)
                        .frame(minHeight: 44)
                        .glass(RoundedRectangle(cornerRadius: 20, style: .continuous))
                        .onChange(of: text) { _ in typing(); let now = canSend; DispatchQueue.main.async { wasTyped = now } }
                }
                if canSend && !mesh.voiceAndNotify.isRecording {
                    Button { send() } label: { SendIcon(tone: tone, arrow: true, from: wasTyped, check: editing != nil) }
                        .contextMenu {
                            if editing == nil, !saved { Button { send(hush: true) } label: { Label("Без звука", systemImage: "bell.slash") } }
                            if !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                                ForEach(Marks.Kind.allCases, id: \.self) { look in Button { text = Marks.put(text, look); send() } label: { Label(look.title, systemImage: look.icon) } }
                            }
                        }
                        .buttonStyle(.plain).accessibilityLabel(editing != nil ? "Сохранить" : "Отправить")
                } else {
                    VoiceRecorder(voice: mesh.voiceAndNotify, tone: tone, fromArrow: wasTyped, hold: hold, onCircle: {
                        stickers = false
                        focused = false
                        mesh.voiceAndNotify.stopPlaying()
                        circling = true
                    }) { clip in
                        mesh.sendVoice(clip, in: chatId, ttl: ttl, replyTo: replyTo)
                        replyTo = nil
                    }
                }
            }
            if stickers && !canSend {
                ScrollView {
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 14), count: 3), spacing: 6) {
                        Button { making = true } label: {
                            VStack(spacing: 4) { Image(systemName: "plus").font(.system(size: 24)); Text("Свой").font(.subheadline.weight(.medium)) }
                                .foregroundColor(tone.text).frame(width: 90, height: 90).background(tone.wash, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                        }
                        .buttonStyle(.plain).accessibilityLabel("Сделать свой стикер")
                        ForEach(mesh.ownStickers, id: \.self) { file in
                            Button { sent { mesh.sendSticker(file, in: chatId, ttl: ttl, replyTo: replyTo) } } label: { OwnSticker(data: try? Data(contentsOf: file)).frame(width: 92, height: 92) }
                                .buttonStyle(.plain)
                                .contextMenu { Button(role: .destructive) { mesh.removeSticker(file) } label: { Label("Удалить", systemImage: "trash") } }
                        }
                        ForEach(Sticker.all.indices, id: \.self) { index in
                            Button { sent { mesh.sendSticker(index, in: chatId, ttl: ttl, replyTo: replyTo) } } label: { StickerView(index: index, alive: true).frame(maxWidth: 96) }
                                .buttonStyle(.plain)
                        }
                    }
                    .padding(14)
                }
                .frame(height: 300)
                .glass(RoundedRectangle(cornerRadius: 24, style: .continuous))
                .transition(.opacity)
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 8)
        .onChange(of: focused) { if $0 { stickers = false } }
    }

    private func sent(_ send: () -> Void) {
        send()
        replyTo = nil
        withAnimation(.snappy) { stickers = false }
    }

    private func fieldButton(_ film: String, _ play: MotionIcon.Play, _ label: String, _ run: @escaping () -> Void) -> some View {
        Button(action: run) { MotionIcon(name: film, play: play, tint: .quiet).frame(width: 40, height: 44).contentShape(Rectangle()) }
            .buttonStyle(.plain).accessibilityLabel(label)
    }

    /// Without the permission the system camera is just a black screen
    private func shoot(_ run: @escaping () -> Void) {
        AVCaptureDevice.requestAccess(for: .video) { ok in
            DispatchQueue.main.async { if ok { run() } else { mesh.notice = "Разреши Pulse доступ к камере в настройках iPhone" } }
        }
    }

    @MainActor private func sendMovie(_ url: URL) async {
        let clip = await VideoMaker.compress(url)
        try? FileManager.default.removeItem(at: url)
        guard let clip = clip else { return mesh.notice = "Не удалось подготовить видео" }
        mesh.notice = mesh.sendFile(clip.url, kind: "video", name: "video.mp4", in: chatId, ttl: ttl, replyTo: replyTo, preview: clip.preview, size: clip.size, duration: clip.duration)
        replyTo = nil
    }

    private func open(_ msg: ChatMessage) {
        guard let url = msg.localFile else { return mesh.download(msg) }
        focused = false
        _ = url
        if msg.kind == "video" { MovieViewer.atOnce { movie = msg } } else { fileCard = msg }
    }
    /// The next window opens only after the last one is gone
    private func later(_ run: @escaping () -> Void) { DispatchQueue.main.asyncAfter(deadline: .now() + 0.45, execute: run) }

    private func typing() {
        guard focused, canSend, !user.isEmpty, group == nil, Date().timeIntervalSince(lastTyping) > 3 else { return }
        lastTyping = Date()
        mesh.onlineRelay.sendTyping(to: user)
    }

    private func send(hush: Bool = false) {
        if let msg = editing {
            mesh.edit(msg, to: text)
            editing = nil
        } else if !photos.isEmpty {
            let caption = text.trimmingCharacters(in: .whitespacesAndNewlines)
            let album = photos.count > 1 ? UUID().uuidString : nil
            for (i, data) in photos.enumerated() { mesh.sendPhoto(data, in: chatId, ttl: ttl, replyTo: i == 0 ? replyTo : nil, caption: i == 0 ? caption : "", hush: hush, album: album) }
            photos = []
            replyTo = nil
        } else {
            mesh.sendText(text, in: chatId, ttl: ttl, replyTo: replyTo, hush: hush)
            replyTo = nil
        }
        text = ""
        if mesh.hapticsEnabled { UIImpactFeedbackGenerator(style: .soft).impactOccurred() }
    }
}

private struct SendIcon: View {
    let tone: PersonTone
    let arrow: Bool
    let from: Bool
    var check = false
    var body: some View {
        Group {
            if check { Image(systemName: "checkmark").font(.system(size: 18, weight: .semibold)).foregroundColor(.white) }
            else { MotionIcon(name: "send", play: .turn(arrow), tint: .white, size: 25, from: from) }
        }
            .frame(width: 44, height: 44).background(tone.fill, in: Circle())
    }
}

/// The finger on the record button also steers the circle recorder, which stands on its own screen
final class CircleHold: ObservableObject {
    enum State { case free, held, send, cancel }
    @Published var state = State.free
    @Published var rise: CGFloat = 0
    @Published var aside = false

    static func hint(_ rise: CGFloat, _ aside: Bool) -> String { rise >= 1 ? "Отпусти: запись закрепится" : aside ? "Отпусти: запись удалится" : "Влево: отмена, вверх: закрепить" }
}

/// A tap changes the microphone to the camera and back. Hold to record: letting go sends it, on the left deletes it, at the lock leaves it recording.
/// Holding again takes a locked recording off the lock.
private struct VoiceRecorder: View {
    @ObservedObject var voice: VoiceAndNotifyManager
    let tone: PersonTone
    let fromArrow: Bool
    let hold: CircleHold
    let onCircle: () -> Void
    let onClip: (VoiceClip) -> Void
    @AppStorage("pulse_record_circle") private var circle = false
    @State private var turned = false // the camera has been on the button, so its icon goes on from there
    @State private var bins = 0 // the lid opens first, then the recording is gone
    @State private var drag: CGSize = .zero
    @State private var locked = false
    @State private var pressed = false
    @State private var again = false // the finger came back to a locked recording
    @State private var filming = false
    @State private var waiting: DispatchWorkItem? // still a tap
    @State private var hint: String?
    @GestureState private var holding = false

    // The stronger direction wins
    private var high: CGFloat { -drag.height / 60 }
    private var far: CGFloat { -drag.width / 90 }
    private var rise: CGFloat { high >= far ? min(1, max(0, high)) : 0 }
    private var aside: Bool { far > high && far >= 1 }
    private var kept: Bool { locked && voice.isRecording }

    var body: some View {
        HStack(spacing: 8) {
            if voice.isRecording {
                if locked {
                    Button(action: throwAway) { GlassMotion(name: "bin", play: .once(bins), tint: .danger) }.buttonStyle(.plain).accessibilityLabel("Удалить запись")
                }
                HStack(spacing: 10) {
                    if locked {
                        Button { voice.hearDraft() } label: {
                            MotionIcon(name: "play", play: .turn(voice.playingMessageId == VoiceAndNotifyManager.draftId), tint: tone.text).frame(width: 32, height: 44).contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).accessibilityLabel(voice.playingMessageId == VoiceAndNotifyManager.draftId ? "Остановить" : "Прослушать запись")
                    }
                    if voice.draft == nil { Circle().fill(Color.danger).frame(width: 8, height: 8) }
                    Text(String(format: "%d:%02d", voice.recordingSeconds / 60, voice.recordingSeconds % 60)).monospacedDigit().foregroundColor(.ink)
                    Spacer(minLength: 0)
                    if let draft = voice.draft {
                        WaveBars(bars: draft.waveform, color: .ink, playing: voice.playingMessageId == VoiceAndNotifyManager.draftId, part: { voice.position }, seek: voice.seek)
                    } else {
                        Text(locked ? "Удерживай, чтобы открепить" : CircleHold.hint(rise, aside))
                            .font(.footnote).foregroundColor(aside ? .danger : .quiet).lineLimit(1).minimumScaleFactor(0.7)
                    }
                    if locked && voice.draft == nil { Image(systemName: "lock.fill").font(.footnote).foregroundColor(.quiet).accessibilityLabel("Запись закреплена") }
                }
                .padding(.horizontal, 16).frame(height: 44).glass(Capsule())
            }
            icon.frame(width: 44, height: 44).background(tone.fill, in: Circle())
                .scaleEffect(voice.isRecording && !locked ? 1.2 : 1)
                .animation(.soft(0.2), value: voice.isRecording && !locked)
                .overlay(alignment: .top) { if voice.isRecording && !locked { lock } }
                .contentShape(Circle())
                .gesture(press)
                .accessibilityLabel(kept ? "Отправить запись" : circle ? "Записать кружок" : "Голосовое сообщение")
                .accessibilityAddTraits(.isButton)
                .accessibilityAction { if kept { finish() } else if circle { film(held: false) } else if allowed() { voice.startRecording(); locked = true } }
                .accessibilityAction(named: circle ? "Переключить на голосовое" : "Переключить на кружок") { if !voice.isRecording { change() } }
        }
        .overlay(alignment: .topTrailing) {
            if let hint = hint {
                Text(hint).font(.footnote).foregroundColor(.ink).fixedSize()
                    .padding(.horizontal, 14).frame(height: 36).glass(Capsule()).offset(y: -46)
            }
        }
        .onChange(of: voice.isRecording) { if !$0 { locked = false; drag = .zero } }
        .onChange(of: holding) { on in
            // The system took the finger away, for example for a call: the recording is kept
            if !on { DispatchQueue.main.async { if pressed { lost() } } }
        }
    }

    /// The microphone turns into the arrow on one drawing and into the camera on another. Both begin with the same microphone
    @ViewBuilder private var icon: some View {
        if kept || !circle && !turned { MotionIcon(name: "send", play: .turn(kept), tint: .white, size: 25, from: turned ? false : fromArrow) }
        else { MotionIcon(name: "camera", play: .turn(circle), tint: .white, size: 25, from: turned ? false : circle) }
    }

    private var lock: some View {
        let caught = rise >= 1
        return VStack(spacing: 10) {
            MotionIcon(name: "lock", play: .turn(caught), tint: caught ? .white : .ink)
            Image(systemName: "chevron.up").font(.system(size: 13, weight: .semibold)).foregroundColor(caught ? .white : .quiet).offset(y: -5 * rise)
        }
        .frame(width: 44, height: 76).background(caught ? tone.fill : Color.card, in: Capsule())
        .offset(y: -88).allowsHitTesting(false).accessibilityHidden(true)
    }

    private var press: some Gesture {
        DragGesture(minimumDistance: 0)
            .updating($holding) { _, on, _ in on = true }
            .onChanged { value in
                if !pressed {
                    guard bins == 0 else { return }
                    pressed = true
                    again = kept
                    drag = .zero
                    let start = DispatchWorkItem { waiting = nil; begin() }
                    waiting = start
                    DispatchQueue.main.asyncAfter(deadline: .now() + 0.18, execute: start)
                }
                let before = rise >= 1 || aside
                drag = value.translation
                if filming { hold.rise = rise; hold.aside = aside }
                if waiting == nil, voice.isRecording || filming, !before, rise >= 1 || aside { UIImpactFeedbackGenerator(style: .heavy).impactOccurred() }
            }
            .onEnded { _ in
                guard pressed else { return }
                pressed = false
                let up = rise >= 1, away = aside
                drag = .zero
                if let start = waiting {
                    start.cancel()
                    waiting = nil
                    if again { finish() } else if !voice.isRecording { change() }
                } else if filming {
                    filming = false
                    hold.state = up ? .free : away ? .cancel : .send
                } else {
                    // isRecording is set a moment after the start
                    DispatchQueue.main.async {
                        guard voice.isRecording else { return }
                        if voice.draft != nil { finish() } else if up { locked = true } else if away { cancel() } else { finish() }
                    }
                }
            }
    }

    private func begin() {
        if again {
            guard voice.draft == nil else { return } // already stopped, letting go sends it
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            withAnimation(.soft(0.2)) { locked = false }
        } else if circle {
            film(held: AVCaptureDevice.authorizationStatus(for: .video) == .authorized && AVCaptureDevice.authorizationStatus(for: .audio) == .authorized)
        } else if allowed() {
            UIImpactFeedbackGenerator(style: .medium).impactOccurred()
            voice.startRecording()
        }
    }

    /// Without the finger the recorder shows its own buttons
    private func film(held: Bool) {
        UIImpactFeedbackGenerator(style: .medium).impactOccurred()
        filming = held
        hold.rise = 0
        hold.aside = false
        hold.state = held ? .held : .free
        onCircle()
    }

    private func change() {
        turned = true
        circle.toggle()
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        say(circle ? "Удерживай, чтобы снять кружок" : "Удерживай, чтобы записать голос")
    }

    private func lost() {
        pressed = false
        drag = .zero
        waiting?.cancel()
        waiting = nil
        if filming { filming = false; hold.state = .free }
        if voice.isRecording { locked = true }
    }

    private func allowed() -> Bool {
        let session = AVAudioSession.sharedInstance()
        switch session.recordPermission {
        case .granted: return true
        case .undetermined: session.requestRecordPermission { ok in DispatchQueue.main.async { say(ok ? "Удерживай, чтобы записать" : "Без микрофона голосовое не записать") } }
        default: say("Разреши микрофон в настройках iPhone")
        }
        return false
    }

    private func say(_ text: String) {
        withAnimation(.soft(0.2)) { hint = text }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { if hint == text { withAnimation(.soft(0.2)) { hint = nil } } }
    }

    private func throwAway() {
        guard bins == 0 else { return }
        bins = 1
        DispatchQueue.main.asyncAfter(deadline: .now() + (Pref.isCalm ? 0 : 0.62)) { if bins > 0, voice.isRecording { cancel() } else { bins = 0 } }
    }
    private func cancel() { bins = 0; voice.cancelRecording(); locked = false; drag = .zero }
    private func finish() { bins = 0; voice.stopRecording(onFinished: onClip); locked = false; drag = .zero }
}

/// Not a message of anyone: a changed key, something that happened in a group
private struct NoteRow: View {
    @EnvironmentObject var mesh: MeshManager
    let msg: ChatMessage
    var body: some View {
        Text(msg.text).font(.footnote).foregroundColor(.quiet).multilineTextAlignment(.center).padding(.horizontal, 16).padding(.vertical, 8)
            .background(Color.card, in: RoundedRectangle(cornerRadius: 16, style: .continuous)).padding(.horizontal, 24).frame(maxWidth: .infinity)
            .contextMenu { Button(role: .destructive) { mesh.delete(msg, forBoth: false) } label: { Label("Удалить", systemImage: "trash") } }
    }
}

// MARK: - Bubble

struct Bubble: View {
    @EnvironmentObject var mesh: MeshManager
    let msg: ChatMessage
    let tone: PersonTone
    let isGroup: Bool
    let onReply: () -> Void
    let onEdit: () -> Void
    let onForward: () -> Void
    let onDelete: () -> Void
    let onPhoto: (ChatMessage) -> Void
    let onOpen: () -> Void
    let onSelect: () -> Void
    let onChoose: () -> Void
    let onQuote: (String) -> Void
    var album: [ChatMessage] = []
    var still: UIImage? = nil // a picture of this message is being taken, with this frame of the video
    @Environment(\.colorScheme) private var scheme
    @State private var pull: CGFloat = 0
    @State private var burst: Date?
    @State private var arrived = false

    private var main: Color { msg.isFromMe ? .white : .ink }
    private var soft: Color { msg.isFromMe && !bare ? .white.opacity(0.85) : .quiet }
    private var online: Bool { mesh.isRich(msg.chatId) }
    private var saved: Bool { msg.chatId == MeshManager.savedId }
    @AppStorage(Pref.letters) private var letters = "16"
    @AppStorage(Pref.tap) private var tap = "❤️"
    @AppStorage(Pref.corners) private var corners = "20"
    @State private var opened = false // the hidden words
    @Environment(\.openURL) private var openURL
    private var bare: Bool { msg.kind == "sticker" || msg.kind == "circle" || msg.isLargeEmoji }

    var body: some View {
        HStack(spacing: 0) {
            if msg.isFromMe { Spacer(minLength: 56) }
            VStack(alignment: msg.isFromMe ? .trailing : .leading, spacing: 4) {
                bubble
                    .background { Spot(id: msg.id, picture: picture) }
                    // Media opens on the first tap, so there nothing waits for a second one
                    .gesture(TapGesture(count: 2).onEnded { if online { love() } }, including: tap.isEmpty || ["photo", "video", "file", "circle"].contains(msg.kind ?? "") || msg.imageData != nil ? .subviews : .all)
                    .overlay(alignment: .bottomTrailing) { if burst != nil { HeartBurst().offset(x: 30, y: 46) } }
                    .contentShape(.contextMenuPreview, RoundedRectangle(cornerRadius: 20, style: .continuous))
                    .contextMenu { menu }
                if let reactions = msg.reactions {
                    HStack(spacing: 4) {
                        ForEach(reactions.sorted { $0.key < $1.key }, id: \.key) { who, emoji in
                            Button { if who == "me" { mesh.react(emoji, to: msg) } } label: {
                                Group {
                                    if let film = Motion.reactions[emoji] { MotionIcon(name: film, play: .once(Motion.isFresh(msg.id, who, emoji) ? 1 : 0), size: 24) } else { Text(emoji).font(.system(size: 15)) }
                                }
                                .padding(.horizontal, 8).frame(height: 30).background(tone.wash, in: Capsule()).background(Color.card, in: Capsule()).accessibilityElement().accessibilityLabel(emoji)
                            }
                            .buttonStyle(.plain)
                        }
                    }
                }
                if msg.status == .failed {
                    Button { mesh.retry(msg) } label: {
                        Text("Не доставлено. Повторить").font(.footnote.weight(.medium)).foregroundColor(.danger).frame(minHeight: 32)
                    }
                    .buttonStyle(.plain)
                }
            }
            if msg.status == .failed {
                Button { mesh.retry(msg) } label: {
                    Image(systemName: "exclamationmark.circle.fill").font(.system(size: 22))
                        .symbolRenderingMode(.palette).foregroundStyle(Color.white, Color(UIColor(hex: 0xD93A32)))
                        .frame(width: 36, height: 44).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Не доставлено. Отправить ещё раз")
            }
            if !msg.isFromMe { Spacer(minLength: 56) }
        }
        .offset(x: pull)
        .background(alignment: .trailing) {
            Image(systemName: "arrowshape.turn.up.left.fill").foregroundColor(tone.text).opacity(Double(min(1, -pull / 50)))
        }
        .simultaneousGesture(
            DragGesture(minimumDistance: 24)
                .onChanged { v in
                    // A finger on the wave of a playing voice message moves along it
                    if online, mesh.voiceAndNotify.playingMessageId != msg.id, v.translation.width < 0, abs(v.translation.width) > abs(v.translation.height) * 1.6 { pull = max(-64, v.translation.width + 24) }
                }
                .onEnded { _ in
                    if pull < -44 { UIImpactFeedbackGenerator(style: .light).impactOccurred(); onReply() }
                    withAnimation(.snappy) { pull = 0 }
                }
        )
    }

    private var bubble: some View {
        content
            .padding(.horizontal, bare ? 2 : 13).padding(.vertical, bare ? 2 : 9)
            .environment(\.openURL, OpenURLAction { url in
                if url.scheme == "pulse-hidden" { opened = true } else { openURL(url) }
                return .handled
            })
            .background(bare ? Color.clear : msg.isFromMe ? tone.fill : Color.card, in: RoundedRectangle(cornerRadius: CGFloat(Double(corners) ?? 20), style: .continuous))
            .environment(\.gap, bare ? .paper : msg.isFromMe ? tone.fill : .card).environment(\.snapshot, still != nil)
    }

    /// Only this message on a transparent ground, so the dust has its exact shape
    @MainActor private func picture() -> UIImage? {
        guard let size = Dust.shared.frame(msg.id)?.size else { return nil }
        var copy = self
        copy.still = Dust.shared.frameNow(msg.id) ?? UIImage()
        if msg.kind == "circle", Dust.shared.players[msg.id] == nil { copy.still = msg.preview.flatMap(UIImage.init(data:)) ?? UIImage() }
        let renderer = ImageRenderer(content: copy.bubble.frame(width: size.width, height: size.height)
            .environmentObject(mesh).environment(\.colorScheme, scheme))
        renderer.scale = 2
        return renderer.uiImage
    }

    private var albumGrid: some View {
        let odd = album.count % 2 // an odd one is wide and comes first
        let rows = (odd == 1 ? [[album[0]]] : []) + stride(from: odd, to: album.count, by: 2).map { [album[$0], album[$0 + 1]] }
        return VStack(spacing: 3) {
            ForEach(rows, id: \.first?.id) { row in
                HStack(spacing: 3) {
                    ForEach(row) { one in
                        Button { onPhoto(one) } label: {
                            Color.black.opacity(0.08).frame(height: row.count == 1 ? 150 : 116)
                                .overlay { if let data = one.imageData, let image = AvatarCache.image(data) { Image(uiImage: image).resizable().scaledToFill() } }
                                .clipped().contentShape(Rectangle())
                        }
                        .buttonStyle(.plain).background { Spot(id: "photo-" + one.id) }.accessibilityLabel("Открыть фото")
                    }
                }
            }
        }
        .frame(width: 236).clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous)).padding(.horizontal, -7).padding(.top, -3)
    }

    private func love() {
        let adds = tap == "❤️" && msg.reactions?["me"] != tap
        withAnimation(.soft(0.35)) { mesh.react(tap, to: msg) }
        guard adds else { return }
        UIImpactFeedbackGenerator(style: .light).impactOccurred()
        guard !Pref.isCalm else { return }
        let now = Date()
        burst = now
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7) { if burst == now { burst = nil } }
    }

    @ViewBuilder private var content: some View {
        VStack(alignment: .leading, spacing: 6) {
            if isGroup && !msg.isFromMe {
                Text(msg.senderName).font(.footnote.weight(.semibold)).foregroundColor((online ? mesh.tone(msg.senderId) : PersonTone(username: msg.senderName)).text)
            }
            if let author = msg.forwardedFrom {
                Label("Переслано: \(author)", systemImage: "arrowshape.turn.up.right").font(.footnote).foregroundColor(soft)
            }
            if let quote = msg.replyText {
                Button { msg.replyToId.map(onQuote) } label: {
                    Text(quote).font(.footnote).foregroundColor(soft).lineLimit(2)
                        .padding(.horizontal, 10).padding(.vertical, 6)
                        .background((msg.isFromMe ? Color.white : tone.fill).opacity(0.14), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
                }
                .buttonStyle(.plain)
            }
            if album.count > 1 {
                albumGrid
                if let caption = msg.caption { Text(Links.text(caption, open: opened)).font(.system(size: 16)).foregroundColor(main).tint(msg.isFromMe ? .white : tone.text).frame(width: 222, alignment: .leading) }
                footer.frame(maxWidth: .infinity, alignment: .trailing).frame(width: 222)
            } else if let data = msg.imageData, msg.kind == nil, let image = AvatarCache.image(data) {
                Button { onPhoto(msg) } label: {
                    Image(uiImage: image).resizable().scaledToFill()
                        .frame(width: 236, height: min(300, max(120, 236 * image.size.height / max(1, image.size.width))))
                        .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                }
                .buttonStyle(.plain).background { Spot(id: "photo-" + msg.id) }.padding(.horizontal, -7).padding(.top, -3).accessibilityLabel("Открыть фото")
                if let caption = msg.caption { Text(Links.text(caption, open: opened)).font(.system(size: 16)).foregroundColor(main).tint(msg.isFromMe ? .white : tone.text).frame(width: 222, alignment: .leading) }
                footer.frame(maxWidth: .infinity, alignment: .trailing).frame(width: 222)
            } else if let audio = msg.audioData {
                voice(audio)
            } else if msg.kind == "sticker" {
                Group { if let index = msg.sticker { StickerView(index: index, alive: still == nil) } else { OwnSticker(data: msg.imageData) } }
                    .frame(width: 132, height: 132)
                footer.frame(width: 132, alignment: .trailing)
            } else if msg.kind == "circle" {
                CircleMessage(msg: msg, still: still)
                HStack {
                    Text(msg.lost == true ? "Больше не хранится" : length).font(.system(size: 12)).foregroundColor(.quiet)
                    Spacer()
                    footer
                }
                .frame(width: 200)
            } else if msg.kind == "video" {
                Button(action: onOpen) {
                    ZStack(alignment: .topLeading) {
                        Color.black.opacity(0.25)
                        if let data = msg.preview, let image = AvatarCache.image(data) {
                            Image(uiImage: image).resizable().scaledToFill().frame(width: 236, height: videoHeight).clipped()
                        }
                        TransferMark(part: mesh.transfers[msg.id], icon: here ? "play.fill" : msg.lost == true ? "xmark" : "arrow.down")
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                        Text(transferText ?? (here ? length : msg.file?.sizeText ?? "")).font(.system(size: 12, weight: .medium)).foregroundColor(.white)
                            .padding(.horizontal, 8).frame(height: 24).background(.black.opacity(0.45), in: Capsule()).padding(8)
                    }
                    .frame(width: 236, height: videoHeight)
                    .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                    .contentShape(Rectangle())
                }
                .buttonStyle(.plain).padding(.horizontal, -7).padding(.top, -3)
                .accessibilityLabel(here ? "Открыть видео, \(length)" : "Скачать видео")
                footer.frame(width: 222, alignment: .trailing)
            } else if msg.kind == "poll" {
                PollBody(msg: msg, main: main, soft: soft)
                footer.frame(width: 240, alignment: .trailing)
            } else if msg.kind == "call" {
                Button { mesh.peerUsername(msg.chatId).map(CallCenter.shared.start) } label: {
                    HStack(spacing: 12) {
                        Image(systemName: (msg.duration ?? 0) > 0 || msg.isFromMe ? "phone.fill" : "phone.arrow.down.left.fill").font(.system(size: 17))
                            .foregroundColor(msg.isFromMe ? tone.fill : .white).frame(width: 42, height: 42)
                            .background(msg.isFromMe ? Color.white : (msg.duration ?? 0) > 0 ? tone.fill : Color(UIColor(hex: 0xB3382F)), in: Circle())
                        VStack(alignment: .leading, spacing: 2) {
                            Text(msg.text).font(.system(size: 16, weight: .medium)).foregroundColor(main)
                            HStack(spacing: 8) { if (msg.duration ?? 0) > 0 { Text(length).font(.system(size: 13)).foregroundColor(soft) }; footer }
                        }
                    }
                }
                .buttonStyle(.plain).accessibilityHint("Перезвонить")
            } else if msg.kind == "file" {
                Button(action: onOpen) {
                    HStack(spacing: 12) {
                        ZStack {
                            Circle().fill(msg.isFromMe ? Color.white : tone.fill)
                            let part = mesh.transfers[msg.id].map { CGFloat($0) }
                            if part == nil, !arrived, here || msg.lost == true {
                                Image(systemName: "doc.fill").font(.system(size: 17)).foregroundColor(msg.isFromMe ? tone.fill : .white)
                            } else {
                                MotionIcon(name: "download", play: .load(part, done: arrived), tint: msg.isFromMe ? tone.fill : .white, size: 30, system: "arrow.down")
                            }
                        }
                        .frame(width: 42, height: 42)
                        .onChange(of: here) { now in
                            guard now, !msg.isFromMe else { return }
                            arrived = true
                            DispatchQueue.main.asyncAfter(deadline: .now() + 1.4) { arrived = false }
                        }
                        VStack(alignment: .leading, spacing: 2) {
                            Text(msg.text).font(.system(size: 16, weight: .medium)).foregroundColor(main).lineLimit(2).truncationMode(.middle)
                            Text(transferText ?? msg.file?.sizeText ?? "").font(.system(size: 13)).monospacedDigit().foregroundColor(soft)
                        }
                    }
                    .frame(minWidth: 190, alignment: .leading).contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                footer.frame(maxWidth: .infinity, alignment: .trailing).frame(maxWidth: 230)
            } else if msg.isLargeEmoji {
                VStack(alignment: .trailing, spacing: 2) { Text(msg.text).font(.system(size: 48)); footer }
            } else {
                ViewThatFits(in: .horizontal) {
                    HStack(alignment: .lastTextBaseline, spacing: 10) { Text(Links.text(msg.text, open: opened)).lineLimit(1); footer }
                    VStack(alignment: .trailing, spacing: 2) { Text(Links.text(msg.text, open: opened)).frame(maxWidth: .infinity, alignment: .leading); footer }
                }
                .font(.system(size: CGFloat(Double(letters) ?? 16))).foregroundColor(main).tint(msg.isFromMe ? .white : tone.text)
            }
        }
    }

    private var here: Bool { msg.localFile != nil }
    private var length: String { String(format: "%d:%02d", Int((msg.duration ?? 0).rounded()) / 60, Int((msg.duration ?? 0).rounded()) % 60) }
    private var videoHeight: CGFloat {
        guard let w = msg.file?.w, let h = msg.file?.h, w > 0, h > 0 else { return 236 }
        return min(300, max(120, 236 * CGFloat(h) / CGFloat(w)))
    }
    private var transferText: String? {
        if msg.lost == true { return "Больше не хранится" }
        return mesh.transfers[msg.id].map { "\(msg.isFromMe && msg.ready != true ? "Отправляем" : "Скачиваем"), \(Int($0 * 100))%" }
    }

    private var footer: some View {
        HStack(spacing: 4) {
            if msg.ttlSeconds > 0 { Image(systemName: "timer") }
            if msg.edited == true { Text("изменено") }
            Text(When.time(msg.timestamp))
            if msg.isFromMe && !saved && msg.status != .failed { StatusMark(status: msg.status, color: soft) }
        }
        .font(.system(size: 12)).foregroundColor(soft).fixedSize()
    }

    private func voice(_ audio: Data) -> some View {
        let playing = mesh.voiceAndNotify.playingMessageId == msg.id
        let bars = msg.waveform.flatMap { $0.isEmpty ? nil : $0 } ?? Array(repeating: 12, count: 32)
        let seconds = Int((msg.duration ?? VoiceLength.of(audio, id: msg.id)).rounded())
        return HStack(spacing: 10) {
                Button { mesh.voiceAndNotify.playAudio(audio, messageId: msg.id) } label: {
                    MotionIcon(name: "play", play: .turn(playing), tint: msg.isFromMe ? tone.fill : .white, size: 24, system: "play.fill").frame(width: 40, height: 40)
                        .background(msg.isFromMe ? Color.white : tone.fill, in: Circle())
                }
                .accessibilityLabel(playing ? "Остановить голосовое" : "Слушать голосовое, \(seconds) секунд")
                VStack(alignment: .leading, spacing: 4) {
                    WaveBars(bars: bars, color: main, playing: playing, part: { mesh.voiceAndNotify.position }, seek: mesh.voiceAndNotify.seek)
                    HStack {
                        Text(String(format: "%d:%02d", seconds / 60, seconds % 60)).font(.system(size: 12)).foregroundColor(soft)
                        Spacer()
                        footer
                    }
                }
                .frame(width: 158)
                if playing {
                    Button { mesh.voiceAndNotify.nextSpeed() } label: {
                        Text(mesh.voiceAndNotify.speed == 1.5 ? "1,5×" : "\(Int(mesh.voiceAndNotify.speed))×").font(.system(size: 13, weight: .semibold)).foregroundColor(main)
                            .frame(width: 40, height: 40).background(main.opacity(0.14), in: Circle())
                    }
                    .accessibilityLabel("Скорость голосового")
                }
        }
        .buttonStyle(.plain)
    }

    @ViewBuilder private var menu: some View {
        if online {
            Menu {
                ForEach(["❤️", "👍", "😂", "😮", "😢", "🔥"], id: \.self) { emoji in Button(emoji) { mesh.react(emoji, to: msg) } }
            } label: { Label("Реакция", systemImage: "face.smiling") }
            Button(action: onReply) { Label("Ответить", systemImage: "arrowshape.turn.up.left") }
            let isPinned = mesh.rooms.first { $0.id == msg.chatId }?.pinnedId == msg.id
            Button { mesh.pin(isPinned ? nil : msg, in: msg.chatId) } label: { Label(isPinned ? "Открепить" : "Закрепить", systemImage: isPinned ? "pin.slash" : "pin") }
        }
        if msg.isText {
            Button { UIPasteboard.general.string = msg.text } label: { Label("Скопировать", systemImage: "doc.on.doc") }
            Button(action: onSelect) { Label("Выделить текст", systemImage: "selection.pin.in.out") }
            if online && msg.isFromMe && msg.status.rank >= DeliveryStatus.sent.rank { Button(action: onEdit) { Label("Изменить", systemImage: "pencil") } }
        }
        if let caption = msg.caption { Button { UIPasteboard.general.string = caption } label: { Label("Скопировать подпись", systemImage: "doc.on.doc") } }
        if msg.kind == "sticker", let png = msg.imageData { Button { mesh.addSticker(png); mesh.notice = "Стикер добавлен к твоим" } label: { Label("Добавить к своим", systemImage: "face.smiling") } }
        if let url = msg.localFile { ShareLink(item: url) { Label("Поделиться", systemImage: "square.and.arrow.up") } }
        if mesh.canForward(msg) { Button(action: onForward) { Label("Переслать", systemImage: "arrowshape.turn.up.right") } }
        if online { Button(action: onChoose) { Label("Выбрать", systemImage: "checkmark.circle") } }
        Button(role: .destructive, action: onDelete) { Label("Удалить", systemImage: "trash") }
    }
}

/// While messages are being chosen a tap only chooses
private struct Choosing: ViewModifier {
    let active: Bool, on: Bool, wash: Color
    let toggle: () -> Void
    func body(content: Content) -> some View {
        content
            .allowsHitTesting(!active)
            .background { if on { RoundedRectangle(cornerRadius: 20, style: .continuous).fill(wash) } }
            .overlay { if active { Button(action: toggle) { Color.clear.contentShape(Rectangle()) }.buttonStyle(.plain).accessibilityLabel(on ? "Снять выбор" : "Выбрать") } }
    }
}

/// Several messages to several chats
struct ForwardSheet: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    let list: [ChatMessage]
    var onSent: () -> Void = {}
    @State private var to: Set<String> = []
    @State private var named = true

    private var rooms: [ChatRoom] {
        mesh.rooms.filter { mesh.isRich($0.id) && $0.left != true && !mesh.isBlocked(mesh.peerUsername($0.id) ?? "") }.sorted { $0.lastMessageDate > $1.lastMessageDate }
    }

    var body: some View {
        NavigationStack {
            List(rooms) { room in row(room).listRowBackground(Color.card) }
                .scrollContentBackground(.hidden)
                .background(Color.paper)
                .safeAreaInset(edge: .bottom) {
                    VStack(spacing: 12) {
                        CardGroup { SwitchRow("Имя автора", "person", $named) }
                        WideButton(title: "Переслать", run: send).disabled(to.isEmpty).opacity(to.isEmpty ? 0.5 : 1)
                    }
                    .padding(.horizontal, 20).padding(.vertical, 12).background(Color.paper)
                }
                .navigationTitle("Кому переслать")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } } }
        }
    }

    private func row(_ room: ChatRoom) -> some View {
        let user = mesh.peerUsername(room.id) ?? ""
        let name = mesh.profiles[user]?.shownName ?? room.title
        return Button { to.formSymmetricDifference([room.id]) } label: {
            HStack(spacing: 12) {
                if room.id == MeshManager.savedId { SavedAvatar(size: 40) } else {
                    Avatar(name: name, tone: mesh.tone(user), photo: mesh.profiles[user]?.avatarImageData, size: 40)
                }
                Text(name).foregroundColor(.ink).lineLimit(1)
                Spacer()
                if to.contains(room.id) { Image(systemName: "checkmark").font(.system(size: 17, weight: .semibold)).foregroundColor(.brand) }
            }
            .contentShape(Rectangle())
        }
        .accessibilityAddTraits(to.contains(room.id) ? .isSelected : [])
    }

    private func send() {
        for room in rooms where to.contains(room.id) { list.forEach { mesh.forward($0, to: room.id, named: named) } }
        onSent()
        dismiss()
    }
}

/// Grows out of the photo in the chat and goes back into it when pulled down
struct PhotoViewer: View {
    let id: String
    let data: Data
    let onClose: () -> Void
    @State private var open = false
    @State private var zoom: CGFloat = 1
    @State private var baseZoom: CGFloat = 1
    @State private var shift: CGSize = .zero
    @State private var baseShift: CGSize = .zero
    @State private var said: String?

    private var fade: Double { open ? max(0.25, 1 - (zoom > 1 ? 0 : Double(abs(shift.height)) / 400)) : 0 }

    var body: some View {
        GeometryReader { space in
            let whole = space.frame(in: .global)
            let start = Dust.shared.frame("photo-" + id).map { $0.offsetBy(dx: -whole.minX, dy: -whole.minY) }
            ZStack {
                Color.black.opacity(fade)
                if let image = AvatarCache.image(data) {
                    let full = fit(image.size, whole.size)
                    let now = open ? full : start ?? full.insetBy(dx: full.width * 0.1, dy: full.height * 0.1)
                    Image(uiImage: image).resizable().scaledToFill()
                        .frame(width: now.width, height: now.height)
                        .clipShape(RoundedRectangle(cornerRadius: open ? 0 : 14, style: .continuous))
                        .scaleEffect(zoom).offset(shift)
                        .position(x: now.midX, y: now.midY)
                        .opacity(open || start != nil ? 1 : 0)
                        .accessibilityLabel("Фото")
                    VStack {
                        HStack {
                            Button(action: close) { GlassIcon(system: "xmark") }.accessibilityLabel("Закрыть")
                            Spacer()
                            if let said = said { Text(said).font(.footnote).foregroundColor(.white) }
                            Spacer()
                            Button { Gallery.save(image) { said = $0 } } label: { GlassIcon(system: "square.and.arrow.down") }.accessibilityLabel("Сохранить в Фото")
                            ShareLink(item: Image(uiImage: image), preview: SharePreview("Фото", image: Image(uiImage: image))) { GlassIcon(system: "square.and.arrow.up") }
                                .accessibilityLabel("Поделиться")
                        }
                        Spacer()
                    }
                    .buttonStyle(.plain).padding(.horizontal, 14).padding(.top, 60).environment(\.colorScheme, .dark)
                    .opacity(open && shift == .zero || zoom > 1 ? 1 : 0)
                }
            }
            .contentShape(Rectangle())
            .gesture(
                MagnificationGesture()
                    .onChanged { zoom = min(5, max(1, baseZoom * $0)) }
                    .onEnded { _ in baseZoom = zoom; if zoom == 1 { reset() } }
                    .simultaneously(with: DragGesture()
                        .onChanged { v in shift = CGSize(width: zoom > 1 ? baseShift.width + v.translation.width : v.translation.width * 0.4, height: baseShift.height + v.translation.height) }
                        .onEnded { v in
                            if zoom > 1 { baseShift = shift } else if abs(v.translation.height) > 90 || abs(v.predictedEndTranslation.height) > 300 { close() } else { reset() }
                        })
            )
            .onTapGesture(count: 2) { if zoom > 1 { reset() } else { withAnimation(.snappy) { zoom = 2.5; baseZoom = 2.5 } } }
        }
        .ignoresSafeArea()
        .onAppear { withAnimation(Pref.isCalm ? nil : .soft(0.28)) { open = true } }
        .accessibilityAddTraits(.isModal)
        .accessibilityAction(.escape, close)
    }

    private func fit(_ size: CGSize, _ space: CGSize) -> CGRect {
        let scale = min(space.width / max(1, size.width), space.height / max(1, size.height))
        let w = size.width * scale, h = size.height * scale
        return CGRect(x: (space.width - w) / 2, y: (space.height - h) / 2, width: w, height: h)
    }

    private func close() {
        guard open else { return }
        withAnimation(Pref.isCalm ? nil : .soft(0.24)) { open = false; zoom = 1; shift = .zero }
        DispatchQueue.main.asyncAfter(deadline: .now() + (Pref.isCalm ? 0 : 0.24), execute: onClose)
    }

    private func reset() { withAnimation(.snappy) { zoom = 1; baseZoom = 1; shift = .zero; baseShift = .zero } }
}

/// ScrollViewReader stops at the edge of the screen, under the input field. This goes on to the real end.
@MainActor
/// 32 bars of a voice message. While it plays, a finger moves along it
struct WaveBars: View {
    let bars: [Int]
    let color: Color
    let playing: Bool
    let part: () -> Double
    let seek: (Double) -> Void
    @State private var finger: Double?
    private static let width: CGFloat = 158

    var body: some View {
        TimelineView(.animation(minimumInterval: nil, paused: !playing)) { _ in
            let done = finger ?? part()
            HStack(spacing: 2.5) {
                ForEach(Array(bars.prefix(32).enumerated()), id: \.offset) { i, level in
                    Capsule().fill(color.opacity(!playing ? 0.6 : (Double(i) + 0.5) / 32 <= done ? 1 : 0.35)).frame(width: 2.5, height: 4 + 20 * CGFloat(max(0, min(100, level))) / 100)
                }
            }
        }
        .frame(width: Self.width, height: 24, alignment: .leading).contentShape(Rectangle())
        .gesture(DragGesture(minimumDistance: 0)
            .onChanged { finger = min(1, max(0, $0.location.x / Self.width)) }
            .onEnded { seek(min(1, max(0, $0.location.x / Self.width))); finger = nil }, including: playing ? .all : .subviews)
        .accessibilityHidden(true)
    }
}

/// The text of a message to copy a part of
private struct SelectText: View {
    let text: String
    @Environment(\.dismiss) private var dismiss

    private struct Area: UIViewRepresentable {
        let text: String
        func makeUIView(context: Context) -> UITextView {
            let view = UITextView()
            view.isEditable = false
            view.backgroundColor = .clear
            view.font = .preferredFont(forTextStyle: .body)
            view.textColor = UIColor(Color.ink)
            view.textContainerInset = UIEdgeInsets(top: 8, left: 16, bottom: 24, right: 16)
            view.text = text
            return view
        }
        func updateUIView(_ view: UITextView, context: Context) {}
    }

    var body: some View {
        VStack(spacing: 0) {
            HStack {
                Text("Выдели нужное").font(.headline).foregroundColor(.ink)
                Spacer()
                Button { dismiss() } label: { GlassIcon(system: "xmark") }.buttonStyle(.plain).accessibilityLabel("Закрыть")
            }
            .padding(.horizontal, 20).padding(.top, 16)
            Area(text: text)
        }
        .background(Color.paper.ignoresSafeArea())
    }
}

private final class ChatScroll: ObservableObject {
    weak var probe: UIView? { didSet { DispatchQueue.main.async { [weak self] in self?.watch() } } }
    @Published private(set) var away = false // the last messages are out of sight
    private weak var watched: UIScrollView?
    private var watching: NSKeyValueObservation?
    private var growing: NSKeyValueObservation?

    private func watch() {
        guard let view = view, view !== watched else { return }
        watched = view
        // Heights are guessed until a row is drawn: a chat that stood at its end stays there when they change
        growing = view.observe(\.contentSize, options: [.old, .new]) { [weak self] view, change in
            guard let old = change.oldValue?.height, let new = change.newValue?.height, old != new else { return }
            let end = old + view.adjustedContentInset.bottom - view.bounds.height
            guard old > 0, abs(view.contentOffset.y - end) < 2 else { return }
            DispatchQueue.main.async { self?.settle() }
        }
        watching = view.observe(\.contentOffset) { [weak self] view, _ in
            let far = view.contentSize.height + view.adjustedContentInset.bottom - view.bounds.height - view.contentOffset.y > 320
            guard let self = self, far != self.away else { return }
            DispatchQueue.main.async { if self.away != far { self.away = far } }
        }
    }
    private var holding: Task<Void, Never>?

    private var view: UIScrollView? {
        var parent = probe?.superview
        while let view = parent, !(view is UIScrollView) { parent = view.superview }
        return parent as? UIScrollView
    }

    /// Rows get their real height only once drawn, so the end keeps moving for a moment.
    /// Stays at it for that long, unless a finger takes over.
    func hold(_ seconds: Double) {
        holding?.cancel()
        let end = Date().addingTimeInterval(seconds)
        holding = Task { @MainActor [weak self] in
            while !Task.isCancelled, Date() < end {
                if let view = self?.view, view.isTracking || view.isDecelerating { return }
                self?.settle()
                try? await Task.sleep(nanoseconds: 50_000_000)
            }
        }
    }

    func settle(animated: Bool = false) {
        guard let view = view, !view.isTracking, !view.isDecelerating else { return }
        view.layoutIfNeeded()
        let end = view.contentSize.height + view.adjustedContentInset.bottom - view.bounds.height
        let target = max(end, -view.adjustedContentInset.top)
        guard abs(view.contentOffset.y - target) > 1 else { return }
        #if DEBUG
        print("got scroll settle: \(view.contentOffset.y) to \(target), content \(view.contentSize.height)")
        #endif
        view.setContentOffset(CGPoint(x: view.contentOffset.x, y: target), animated: animated)
    }
}

private struct ScrollFinder: UIViewRepresentable {
    let scroll: ChatScroll

    func makeUIView(context: Context) -> UIView {
        let probe = UIView()
        probe.isUserInteractionEnabled = false
        scroll.probe = probe
        return probe
    }
    func updateUIView(_ view: UIView, context: Context) { scroll.probe = view }
}
