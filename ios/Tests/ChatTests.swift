import SwiftUI
import XCTest
@testable import Pulse

/// Needs the throwaway server and the echo bot from test/ (see .github/workflows/test.yml)
@MainActor
final class ChatTests: XCTestCase {
    private let chat = "online_echobot"

    private func wait(_ what: String, _ seconds: Double = 60, _ ready: () -> Bool) async throws {
        let end = Date().addingTimeInterval(seconds)
        while !ready() {
            if Date() > end { return XCTFail("Не дождались: \(what)") }
            try await Task.sleep(nanoseconds: 200_000_000)
        }
    }

    private func shot(_ view: some View, _ name: String) async throws {
        guard let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first else { return XCTFail("no scene") }
        let window = UIWindow(windowScene: scene)
        window.rootViewController = UIHostingController(rootView: view)
        window.makeKeyAndVisible()
        try await Task.sleep(nanoseconds: 2_500_000_000)
        func scrolls(_ v: UIView) -> [UIScrollView] { ((v as? UIScrollView).map { [$0] } ?? []) + v.subviews.flatMap(scrolls) }
        for v in scrolls(window) where v.bounds.height > 300 {
            print("got scroll \(name): offset \(v.contentOffset.y) content \(v.contentSize.height) height \(v.bounds.height) insets \(v.adjustedContentInset.top) \(v.adjustedContentInset.bottom)")
            if name == "chat" || name == "album" {
                let left = v.contentSize.height + v.adjustedContentInset.bottom - v.bounds.height - v.contentOffset.y
                XCTAssertEqual(left, 0, accuracy: 2, "Чат открылся не на последнем сообщении")
                XCTAssertGreaterThanOrEqual(v.adjustedContentInset.bottom, 60, "Поле ввода закрывает сообщения")
            }
        }
        let image = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in window.drawHierarchy(in: window.bounds, afterScreenUpdates: true) }
        try image.pngData()?.write(to: URL(fileURLWithPath: "/tmp/pulse-shots/\(name).png"))
        window.isHidden = true
    }

    private func film(_ name: String) throws -> URL {
        let copy = VideoMaker.temporary("mp4")
        try FileManager.default.copyItem(at: URL(fileURLWithPath: "/tmp/pulse-films/\(name).mp4"), to: copy)
        return copy
    }

    func testEverythingComesBack() async throws {
        let mesh = MeshManager(), auth = AuthManager()
        auth.register(email: "ios@x.test", password: "secret1", code: "", username: "iosuser", displayName: "Марк", crypto: mesh.crypto) { me in
            mesh.switchAccount(username: me.username)
        }
        try await wait("подключение") { mesh.onlineRelay.isConnected }
        _ = mesh.openOnlineChat(username: "echobot")
        func back(_ kind: String) -> ChatMessage? { mesh.messagesByChat[chat]?.last { !$0.isFromMe && $0.kind == kind } }

        // A file of several pieces, the last one incomplete
        let data = Data((0..<2_600_000).map { UInt8(truncatingIfNeeded: $0 &* 31 >> 3) })
        let file = VideoMaker.temporary("bin")
        try data.write(to: file)
        XCTAssertNil(mesh.sendFile(file, kind: "file", name: "Договор.pdf", in: chat, ttl: .off))
        try await wait("файл назад") { back("file")?.localFile != nil }
        XCTAssertEqual(try back("file")?.localFile.map { try Data(contentsOf: $0) }, data)
        XCTAssertEqual(back("file")?.text, "Договор.pdf")
        XCTAssertGreaterThanOrEqual(mesh.messagesByChat[chat]?.first?.status.rank ?? 0, DeliveryStatus.sent.rank)

        for index in [0, 1] { mesh.sendSticker(index, in: chat, ttl: .off, replyTo: nil) }
        try await wait("стикер назад") { mesh.messagesByChat[chat]?.contains { !$0.isFromMe && $0.sticker == 1 } == true } // the bot may answer two in any order

        // A sticker of my own goes there and comes back as the same picture
        let photo = UIGraphicsImageRenderer(size: CGSize(width: 900, height: 600)).image { context in
            UIColor(red: 1, green: 0.78, blue: 0.34, alpha: 1).setFill()
            context.fill(CGRect(x: 0, y: 0, width: 900, height: 600))
            UIColor(red: 0.18, green: 0.53, blue: 0.67, alpha: 1).setFill()
            context.cgContext.fillEllipse(in: CGRect(x: 280, y: 130, width: 340, height: 340))
        }
        let own = StickerArt.draw(photo, .drop, zoom: 1.2, at: .zero).pngData()!
        XCTAssertTrue(StickerArt.isSafe(own))
        XCTAssertFalse(StickerArt.isSafe(Data("not a picture".utf8)))
        mesh.addSticker(StickerArt.draw(photo, .circle, zoom: 1, at: .zero).pngData()!)
        mesh.addSticker(own)
        mesh.sendSticker(mesh.ownStickers[0], in: chat, ttl: .off, replyTo: nil)
        try await wait("свой стикер назад") { back("sticker")?.imageData != nil }
        XCTAssertEqual(back("sticker")?.imageData, own)
        mesh.loadStickers()
        XCTAssertEqual(mesh.ownStickers.count, 2)

        let clip = await VideoMaker.compress(try film("wide"))
        XCTAssertNotNil(clip?.preview)
        if let clip = clip {
            XCTAssertNil(mesh.sendFile(clip.url, kind: "video", name: "video.mp4", in: chat, ttl: .off, preview: clip.preview, size: clip.size, duration: clip.duration))
        }
        try await wait("видео назад") { back("video")?.localFile != nil }
        XCTAssertEqual(back("video")?.duration ?? 0, 3, accuracy: 0.5)

        // Two pieces of different shape, like after changing the camera
        let circle = await VideoMaker.circle([try film("wide"), try film("tall")])
        XCTAssertEqual(circle?.duration ?? 0, 6, accuracy: 0.7)
        XCTAssertEqual(circle?.size, CGSize(width: 480, height: 480))
        if let clip = circle {
            XCTAssertNil(mesh.sendFile(clip.url, kind: "circle", name: "circle.mp4", in: chat, ttl: .off, preview: clip.preview, size: clip.size, duration: clip.duration))
        }
        try await wait("кружок назад") { back("circle")?.localFile != nil }

        // Every vector animation opens, and a chat keeps its own background
        for name in ["bell", "bin", "call", "camera", "chats", "download", "eye", "lock", "people", "pin", "play", "plus", "profile", "search", "send", "settings", "smile", "status", "typing", "friend", "under"] + Motion.reactions.values {
            XCTAssertNotNil(Motion.load(name, .red, .white), "Анимация \(name)")
        }
        var wall = Wall()
        wall.kind = "faces"
        Walls.shared.set(wall, chat)
        XCTAssertEqual(Walls.shared.of(chat).kind, "faces")
        XCTAssertEqual(Walls.shared.of("online_other").kind, "tone")
        try await shot(WallSheet(chat: chat, tone: mesh.tone("echobot")), "walls")

        // The caption travels with the photo
        let snap = UIGraphicsImageRenderer(size: CGSize(width: 40, height: 40)).image { UIColor.red.setFill(); $0.fill(CGRect(x: 0, y: 0, width: 40, height: 40)) }.pngData()!
        mesh.sendPhoto(snap, in: chat, ttl: .off, caption: "На даче")
        XCTAssertEqual(mesh.messagesByChat[chat]?.last?.caption, "На даче")
        try await wait("подпись назад") { mesh.messagesByChat[chat]?.contains { !$0.isFromMe && $0.caption == "На даче" } == true }

        // Polls, votes and pins
        mesh.sendPoll("Куда идём?", ["В кино", "В парк"], in: chat)
        try await wait("опрос назад") { back("poll")?.options?.count == 2 }
        if let poll = back("poll") {
            mesh.vote(1, poll)
            XCTAssertEqual(mesh.message(poll.id, in: chat)?.votes, ["me": 1])
            mesh.pin(poll, in: chat)
            XCTAssertEqual(mesh.rooms.first { $0.id == chat }?.pinnedId, poll.id)
        }
        mesh.sendText("Смотри https://example.com и @echobot", in: chat)
        XCTAssertEqual(Links.text("Смотри https://example.com и @echobot").runs.compactMap(\.link).count, 2)

        let trip = mesh.createGroup("Тест", ["echobot"])
        mesh.sendText("Привет всем", in: trip)
        try await wait("ответ в группе") { mesh.messagesByChat[trip]?.contains { !$0.isFromMe && $0.senderId == "echobot" && $0.text == "Привет всем" } == true }
        XCTAssertGreaterThanOrEqual(mesh.messagesByChat[trip]?.last { $0.isFromMe }?.status.rank ?? 0, DeliveryStatus.sent.rank)
        try await shot(NavigationStack { ChatView(chatId: trip) }.environmentObject(mesh).environmentObject(auth), "trip")

        // A group: only members get in, only admins change it
        let key = "#" + UUID().uuidString.lowercased(), room = MeshManager.onlinePrefix + key
        mesh.applyGroup(Envelope(k: "group", x: "Чужая", m: ["echobot", "someone"], a: ["echobot"]), key: key, from: "echobot", own: false)
        XCTAssertNil(mesh.groupRoom(key))
        mesh.applyGroup(Envelope(k: "group", x: "Поход", m: ["echobot", "iosuser", "someone"], a: ["echobot"]), key: key, from: "echobot", own: false)
        XCTAssertEqual(mesh.groupRoom(key)?.title, "Поход")
        mesh.applyGroup(Envelope(k: "group", x: "Взлом", m: ["someone", "iosuser"], a: ["someone"]), key: key, from: "someone", own: false)
        XCTAssertEqual(mesh.groupRoom(key)?.title, "Поход")
        mesh.memberLeft("echobot", key)
        XCTAssertEqual(mesh.groupRoom(key)?.admins, ["iosuser"])
        XCTAssertTrue(mesh.isAdmin(room))
        try await shot(GroupView(key: key).environmentObject(mesh).environmentObject(auth), "group")

        // A face stands by the last message of a row from one person
        for (i, line) in ["Кто идёт в субботу?", "Я беру палатку"].enumerated() {
            mesh.appendMessage(ChatMessage(id: UUID().uuidString, chatId: room, senderId: "someone", senderName: "Someone", text: line, imageData: nil, timestamp: Date().addingTimeInterval(Double(i)), isFromMe: false, status: .read, ttlSeconds: 0, expiresAt: nil))
        }
        try await shot(NavigationStack { ChatView(chatId: room) }.environmentObject(mesh).environmentObject(auth), "group-faces")

        // Calls with a real connection: to the bot and from the bot
        let calls = CallCenter.shared
        calls.setup(mesh)
        func bot(_ path: String) async throws -> [String: Any] {
            let data = try await URLSession.shared.data(from: URL(string: "http://127.0.0.1:8085/" + path)!).0
            return try JSONSerialization.jsonObject(with: data) as? [String: Any] ?? [:]
        }
        let screen = CallView().environmentObject(calls).environmentObject(mesh).environmentObject(auth)
        calls.start("echobot")
        try await wait("звонит", 20) { [.ringing, .connecting, .live].contains(calls.stage) } // on a slow machine the bot answers before we look
        try await shot(screen, "call-ringing")
        try await wait("разговор", 40) { calls.stage == .live }
        let quiet = try await bot("")["heard"] as? Int ?? 0
        try await shot(screen, "call-live")
        let heard = try await bot("")["heard"] as? Int ?? 0
        XCTAssertGreaterThan(heard, quiet + 50, "Бот не слышит телефон")
        _ = try await bot("film")
        try await wait("видео бота", 20) { calls.peerCameraOn && calls.remoteVideo != nil }
        try await shot(screen, "call-film")
        calls.toggleMute()
        XCTAssertTrue(calls.isMuted)
        calls.minimised = true
        try await shot(MainView().environmentObject(mesh).environmentObject(auth), "call-bar")
        calls.minimised = false
        calls.hangUp()
        try await wait("звонок в чате", 20) { calls.stage == .idle && mesh.messagesByChat[chat]?.contains { $0.isFromMe && $0.kind == "call" && ($0.duration ?? 0) > 0 } == true }
        _ = try await bot("call/iosuser")
        try await wait("входящий", 20) { calls.stage == .incoming }
        try await shot(screen, "call-incoming")
        calls.answer()
        try await wait("разговор по входящему", 40) { calls.stage == .live }
        _ = try await bot("hang")
        try await wait("бот положил трубку", 20) { calls.stage == .idle }

        // Notes stay on the phone
        mesh.sendText("Код от домофона: спросить", in: MeshManager.savedId)
        if let got = back("file") { mesh.forward(got, to: MeshManager.savedId) }
        // Photos sent together come back together
        for _ in 0..<3 { mesh.sendPhoto(photo.jpegData(compressionQuality: 0.8)!, in: chat, ttl: .off, album: "album-1") }
        try await wait("альбом назад") { mesh.messagesByChat[chat]?.filter { !$0.isFromMe && $0.album == "album-1" }.count == 3 }
        try await shot(NavigationStack { ChatView(chatId: chat) }.environmentObject(mesh), "album")
        // Without the name of the author, and a message without a sound comes as any other
        if let got = back("sticker") { mesh.forward(got, to: chat, named: false) }
        XCTAssertNil(mesh.messagesByChat[chat]?.last?.forwardedFrom)
        mesh.sendText("тихо", in: chat, ttl: .off, hush: true)
        try await wait("тихое назад") { mesh.messagesByChat[chat]?.contains { !$0.isFromMe && $0.text == "тихо" } == true }
        let notes = mesh.messagesByChat[MeshManager.savedId] ?? []
        XCTAssertEqual(notes.count, 2)
        XCTAssertTrue(notes.allSatisfy { $0.status == .read })
        XCTAssertNotNil(notes.last?.localFile)

        try await shot(StickerMaker(picture: photo).environmentObject(mesh), "sticker-maker")
        try await shot(NavigationStack { ChatView(chatId: chat) }.environmentObject(mesh).environmentObject(auth), "chat")
        try await shot(NavigationStack { ChatView(chatId: MeshManager.savedId) }.environmentObject(mesh).environmentObject(auth), "saved")
        try await shot(RootView().environmentObject(mesh).environmentObject(auth), "list")
        try await wait("доп. юзы") { mesh.loadExtraNames(); return mesh.extraUsernames.count == 7 }
        try await shot(NavigationStack { MyProfileView() }.environmentObject(mesh).environmentObject(auth), "profile")
        try await shot(NavigationStack { SettingsView() }.environmentObject(mesh).environmentObject(auth), "settings")
        try await shot(NavigationStack { ProxyView() }.environmentObject(mesh).environmentObject(auth), "proxy")
        try await shot(BannedView().environmentObject(mesh).environmentObject(auth), "banned")
        try await shot(LazyVGrid(columns: [GridItem(), GridItem()]) { ForEach(Sticker.all.indices, id: \.self) { StickerView(index: $0) } }, "stickers")

        // Proxies carry the messages too, and nothing goes around a broken one
        func used(_ kind: String) async throws -> Int {
            let (data, _) = try await URLSession.shared.data(from: URL(string: "http://127.0.0.1:8083")!)
            return (try JSONSerialization.jsonObject(with: data) as? [String: Int])?[kind] ?? 0
        }
        for (kind, port) in [(ProxyServer.Kind.socks5, 8081), (.http, 8082)] {
            var proxy = ProxyServer(kind: kind, host: "127.0.0.1", port: port, user: "user", password: "pass")
            let before = try await used(kind.rawValue)
            let answer = await Net.check(proxy)
            XCTAssertNotNil(answer, "\(kind)")
            Net.shared.update { $0.list = [proxy]; $0.chosen = proxy.id; $0.on = true }
            try await wait("связь через \(kind)") { mesh.onlineRelay.link == .ready }
            mesh.sendText("через \(kind)", in: chat)
            try await wait("ответ через \(kind)") { mesh.messagesByChat[chat]?.contains { !$0.isFromMe && $0.isText && $0.text == "через \(kind)" } == true }
            let after = try await used(kind.rawValue)
            XCTAssertGreaterThanOrEqual(after, before + 2, "WebSocket мимо прокси \(kind)")
            proxy.password = "wrong"
            let wrong = await Net.check(proxy)
            XCTAssertNil(wrong)
            Net.shared.update { $0.list = [proxy] }
            try await wait("отказ \(kind)") { mesh.onlineRelay.link == .failed }
            XCTAssertFalse(mesh.onlineRelay.isConnected)
        }
        Net.shared.update { $0.on = false }
        try await wait("снова напрямую") { mesh.onlineRelay.isConnected }

        // The admin's screens, and a real ban through them
        func command(_ path: String) async throws -> String {
            String(decoding: try await URLSession.shared.data(from: URL(string: "http://127.0.0.1:8084/" + path)!).0, as: UTF8.self)
        }
        let hidden = auth.isAdmin
        XCTAssertFalse(hidden)
        _ = try await command("owner/iosuser")
        await auth.refreshSession(mesh.crypto)
        XCTAssertTrue(auth.isAdmin)
        mesh.withPeer("echobot", refresh: true) { _ in }
        try await wait("айди для админа") { mesh.profiles["echobot"]?.account_id != nil }
        if let profile = mesh.profiles["echobot"] {
            try await shot(ScrollView { AdminCard(profile: profile) {}.padding(18) }.background(Color.paper).environmentObject(mesh).environmentObject(auth), "admin-card")
        }
        let made = await API.call("POST", "/api/register", ["email": "spam@x.test", "password": "secret1", "username": "spamer", "display_name": "Спам"])
        XCTAssertTrue(made.ok, made.error ?? "")
        let ban = await API.call("PUT", "/api/bans", ["username": "spamer", "id": try await command("id/spamer")])
        XCTAssertTrue(ban.ok, ban.error ?? "")
        let again = await API.call("POST", "/api/login", ["email": "spam@x.test", "password": "secret1"])
        XCTAssertTrue(again.banned)
        try await shot(NavigationStack { BansView() }.environmentObject(mesh).environmentObject(auth), "admin-bans")
        try await shot(NavigationStack { MyProfileView() }.environmentObject(mesh).environmentObject(auth), "admin-profile")

        // Deleting a message deletes its file, and history survives a restart
        let gone = back("video")?.localFile
        if let msg = back("video") { mesh.delete(msg, forBoth: false) }
        XCTAssertFalse(gone.map { FileManager.default.fileExists(atPath: $0.path) } ?? true)
        await withCheckedContinuation { done in mesh.saveHistory(now: true) { _ in done.resume() } }
        XCTAssertNotNil(MeshManager().messagesByChat[chat]?.last { !$0.isFromMe && $0.kind == "circle" }?.localFile)

        // Somebody takes another name: the chat stays one, with everything in it
        let before = Set((mesh.messagesByChat[chat] ?? []).map(\.id)), next = "online_echobot2"
        mesh.setMuted(true, "echobot")
        mesh.sendText("/имя echobot2", in: chat)
        try await wait("один чат после смены юза") {
            !mesh.rooms.contains { $0.id == chat } && mesh.messagesByChat[next]?.contains { !$0.isFromMe && $0.text == "/имя echobot2" } == true
        }
        XCTAssertTrue(before.isSubset(of: Set((mesh.messagesByChat[next] ?? []).map(\.id))))
        XCTAssertTrue(mesh.messagesByChat[next]?.allSatisfy { $0.chatId == next } == true)
        XCTAssertTrue(mesh.isMuted("echobot2") && !mesh.isMuted("echobot"))
        XCTAssertEqual(Walls.shared.own(next)?.kind, "faces")
        XCTAssertNil(Walls.shared.own(chat))
        mesh.sendText("после смены", in: next)
        try await wait("ответ под новым юзом") { mesh.messagesByChat[next]?.contains { !$0.isFromMe && $0.text == "после смены" } == true }
        XCTAssertFalse(mesh.rooms.contains { $0.id == chat })
        mesh.setMuted(false, "echobot2")

        // My own name for a person is shown here and never goes along with a message. Silence for an hour ends by itself
        Nick.set("echobot2", "Анюта")
        mesh.setMuted(true, "echobot2", hours: 1)
        XCTAssertTrue(mesh.isMuted("echobot2"))
        mesh.setMuted(false, "echobot2")
        XCTAssertEqual(mesh.displayName("echobot2"), "Анюта")
        mesh.sendText("имя", in: next)
        try await wait("ответ с именем") { mesh.messagesByChat[next]?.contains { !$0.isFromMe && $0.text == "имя" } == true }
        XCTAssertEqual(mesh.messagesByChat[next]?.last { !$0.isFromMe && $0.text == "имя" }?.senderName, "Аня")
        Nick.set("echobot2", "")

        // Nothing can be written to a blocked person
        mesh.setBlocked(true, "echobot2")
        try await shot(NavigationStack { ChatView(chatId: next) }.environmentObject(mesh).environmentObject(auth), "blocked")
        calls.start("echobot2")
        XCTAssertFalse(calls.isBusy)
        mesh.sendText("заблокированному", in: next)
        XCTAssertEqual(mesh.messagesByChat[next]?.last?.status, .failed)
        mesh.setBlocked(false, "echobot2")

        // Another name does not help a blocked person: the answer comes from it and is not shown
        mesh.sendText("/имя echobot3", in: next)
        try await wait("просьба сменить юз ушла") { mesh.messagesByChat[next]?.last { $0.text == "/имя echobot3" }.map { $0.status != .sending } == true }
        mesh.setBlocked(true, "echobot2")
        try await wait("блок перешёл на новый юз") { mesh.isBlocked("echobot3") }
        try await Task.sleep(nanoseconds: 3_000_000_000)
        XCTAssertFalse(mesh.messagesByChat.values.joined().contains { !$0.isFromMe && $0.text == "/имя echobot3" })
        mesh.setBlocked(false, "echobot3")
        // A stranger waits outside until let in
        for old in mesh.rooms.map(\.id) where old.hasPrefix("online_echobot") { mesh.deleteRoom(chatId: old) }
        UserDefaults.standard.set("ask", forKey: Pref.strangers)
        mesh.sendControl(Envelope(k: "text", x: "незнакомец"), to: "echobot3")
        try await wait("запрос") { mesh.rooms.first { $0.id == "online_echobot3" }?.asks == true }
        mesh.letIn("online_echobot3")
        UserDefaults.standard.set("chats", forKey: Pref.strangers)
        XCTAssertFalse(mesh.isBlocked("echobot2") || mesh.isBlocked("echobot3"))

        // Clearing for both comes back from the bot and wipes what was written after it
        mesh.sendText("**важное** и ||тайна||", in: "online_echobot3")
        try await wait("ответ перед очисткой") { mesh.messagesByChat["online_echobot3"]?.contains { !$0.isFromMe && $0.text.hasPrefix("**важное") } == true }
        mesh.clearForBoth(chatId: "online_echobot3")
        mesh.sendText("исчезнет", in: "online_echobot3")
        try await wait("очистка у обоих") { mesh.messagesByChat["online_echobot3"]?.contains { $0.isFromMe } != true }
    }

    func testMarks() {
        XCTAssertEqual(Marks.plain("**важное** и ||тайна тут||"), "важное и ░░░░░ ░░░")
        XCTAssertEqual(Marks.read("||тайна||", open: true).text, "тайна")
        XCTAssertEqual(Marks.plain("a__b__c 2**3**4 https://x.ru/__a__"), "a__b__c 2**3**4 https://x.ru/__a__")
        XCTAssertEqual(CallCenter.marks("a=fingerprint:sha-256 AA:01", "a=fingerprint:sha-256 BB:02"), CallCenter.marks("a=fingerprint:sha-256 bb:02\r\n", "x\r\na=fingerprint:sha-256 aa:01\r\n"))
        XCTAssertEqual(CallCenter.marks("a=fingerprint:sha-256 AA:01", "a=fingerprint:sha-256 BB:02"), "🧲 🐬 🍉 🌙")
    }
}
