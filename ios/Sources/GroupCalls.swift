import CallKit
import SwiftUI
import WebRTC

/// A call of a whole group. There is no server in the middle: every phone is connected with every other one, so sound and
/// picture stay sealed the same way as in a call of two. Shared with Android (GroupCalls.kt).
/// A group has one call at most, so the id of the group is also the id of the call. Signals travel like those of a call of two:
/// here (I am in the call, repeated every 15 seconds), bye, goffer, ganswer, gice. Of two phones the one with the smaller `dev` makes the offer.
final class GroupCall: NSObject, ObservableObject {
    static let shared = GroupCall()
    static let limit = 8

    enum Stage { case idle, incoming, on }

    /// One phone in a call
    struct Seat: Identifiable {
        let id: String // the device
        var user: String
        var camera = false
        var muted = false
        var live = false
        var video: RTCVideoTrack?
        var since = Date()
        var seen = Date()
    }

    @Published private(set) var stage = Stage.idle
    @Published private(set) var key = ""
    @Published private(set) var since = Date()
    /// Who sits in the calls of my groups, also in those I have not joined
    @Published private(set) var running: [String: [Seat]] = [:]
    @Published private(set) var speaking: Set<String> = []
    @Published private(set) var isMuted = false
    @Published private(set) var cameraOn = false
    @Published private(set) var localVideo: RTCVideoTrack?
    @Published private(set) var systemShowsIncoming = false
    @Published var minimised = false

    static let me = "me"
    let device = UUID().uuidString.lowercased()
    private(set) var uuid = UUID()
    private var links: [String: Link] = [:]
    private var config: RTCConfiguration?
    private var clock: Timer?
    private var beats = 0
    private var ringUntil = Date.distantPast
    private var declined: [String: Date] = [:] // group -> when the declined call began
    private var noted: [String: Date] = [:]
    private var audioTrack: RTCAudioTrack?
    private var videoTrack: RTCVideoTrack?
    private var capturer: RTCCameraVideoCapturer?
    private var front = true

    private var calls: CallCenter { .shared }
    private var mesh: MeshManager? { calls.shown }
    /// Another account came to the screen
    func forget() { running = [:] }
    var isOn: Bool { stage == .on }
    var isBusy: Bool { stage != .idle }
    var seats: [Seat] { running[key] ?? [] }
    var title: String { mesh?.groupRoom(key)?.title ?? "" }

    // MARK: Coming and going

    func join(_ group: String) {
        guard let mesh = mesh, stage != .on, let room = mesh.groupRoom(group), room.left != true else { return }
        if stage == .incoming, key == group { return answer() }
        guard !calls.isBusy, stage == .idle else { return mesh.notice = "Сначала заверши текущий звонок" }
        guard mesh.onlineRelay.isConnected else { return mesh.notice = "Нет связи с сервером" }
        guard (running[group]?.count ?? 0) < Self.limit else { return mesh.notice = "В звонке уже \(Self.limit) человек" }
        calls.askMicrophone { [self] in
            guard stage == .idle, !calls.isBusy else { return }
            uuid = UUID()
            enter(group)
            guard calls.usesCallKit else { return }
            let action = CXStartCallAction(call: uuid, handle: CXHandle(type: .generic, value: room.title))
            action.contactIdentifier = room.title
            calls.controller.request(CXTransaction(action: action)) { error in
                if error != nil { DispatchQueue.main.async { self.end() } }
            }
        }
    }

    func answer() {
        guard stage == .incoming else { return }
        if calls.usesCallKit { calls.controller.request(CXTransaction(action: CXAnswerCallAction(call: uuid))) { _ in } } else { accept() }
    }

    func leave() {
        guard isBusy else { return }
        guard calls.usesCallKit else { return end() }
        calls.controller.request(CXTransaction(action: CXEndCallAction(call: uuid))) { error in
            if error != nil { DispatchQueue.main.async { self.end() } }
        }
    }

    /// The person answered, here or on the screen of the system
    func accept() {
        guard stage == .incoming else { return }
        let group = key
        systemShowsIncoming = false
        calls.askMicrophone { [self] in if stage == .incoming, key == group { enter(group) } }
    }

    private func enter(_ group: String) {
        mesh?.voiceAndNotify.stopPlaying()
        let first = (running[group] ?? []).isEmpty
        key = group
        since = running[group]?.map(\.since).min() ?? Date()
        ringUntil = first ? Date().addingTimeInterval(30) : .distantPast
        minimised = false
        stage = .on
        if first { note(group, "Ты начинаешь звонок", since) }
        CallKeeper.shared.update()
        if !calls.usesCallKit { calls.activateAudio() }
        let audio = CallCenter.factory.audioTrack(with: CallCenter.factory.audioSource(with: nil), trackId: "audio")
        audioTrack = audio
        let source = CallCenter.factory.videoSource()
        videoTrack = CallCenter.factory.videoTrack(with: source, trackId: "video")
        capturer = RTCCameraVideoCapturer(delegate: source)
        calls.setLoud(true)
        tick()
        Task { @MainActor in
            let fresh = await CallCenter.configuration()
            guard isOn, key == group else { return }
            guard let fresh = fresh else {
                mesh?.notice = "Скрыть IP сейчас нельзя: сервер для звонков не отвечает"
                return leave()
            }
            config = fresh
            tellAll()
            seats.forEach(connect)
        }
    }

    /// Leaves or declines
    func end() {
        guard isBusy else { return }
        if stage == .on { sendAll(CallSignal(t: "bye", dev: device)) } else { declined[key] = running[key]?.map(\.since).min() ?? Date() }
        if calls.usesCallKit { calls.provider.reportCall(with: uuid, endedAt: nil, reason: .remoteEnded) }
        links.values.forEach { $0.close() }
        links = [:]
        for i in (running[key] ?? []).indices { running[key]?[i].live = false; running[key]?[i].video = nil }
        capturer?.stopCapture()
        capturer = nil
        audioTrack = nil
        videoTrack = nil
        localVideo = nil
        config = nil
        speaking = []
        isMuted = false
        cameraOn = false
        front = true
        minimised = false
        systemShowsIncoming = false
        stage = .idle
        key = ""
        calls.setLoud(false)
        if !calls.usesCallKit { RTCAudioSession.sharedInstance().isAudioEnabled = false }
        CallKeeper.shared.update()
    }

    // MARK: Signals

    private func here(ring: Bool = false) -> CallSignal {
        CallSignal(t: "here", dev: device, at: Date().timeIntervalSince1970, g: String(key.dropFirst()), cam: cameraOn, mute: isMuted, ring: ring ? true : nil, since: since.timeIntervalSince1970)
    }
    private func tellAll() { if config != nil { sendAll(here(ring: Date() < ringUntil)) } }
    private func sendAll(_ signal: CallSignal) { mesh?.groupPeers(key).forEach { send(signal, to: $0) } }
    /// The server sees a new id each time, so it cannot tell that these signals belong to one call
    private func send(_ signal: CallSignal, to user: String) {
        guard mesh?.isBlocked(user) == false else { return }
        var signal = signal
        signal.g = String(key.dropFirst())
        calls.send(signal, to: user, call: UUID().uuidString, as: mesh)
    }

    func handle(_ signal: CallSignal, _ from: String) {
        let group = "#" + (signal.g ?? "")
        guard let mesh = mesh, let dev = signal.dev, dev != device, dev.count <= 64, mesh.groupPeers(group).contains(from) else { return }
        switch signal.t {
        case "here":
            guard let at = signal.at, abs(Date().timeIntervalSince1970 - at) < 90 else { return } // an old recorded signal
            let begun = Date(timeIntervalSince1970: min(max(signal.since ?? at, at - 86_400), at))
            let fresh = sit(dev, from, group, signal, begun)
            if signal.ring == true { note(group, "\(mesh.displayName(from)) начинает звонок", begun) }
            if isOn, key == group {
                since = min(since, begun)
                if fresh, config != nil { send(here(), to: from) }
                if let seat = seats.first(where: { $0.id == dev }) { connect(seat) }
            } else if signal.ring == true, fresh || stage == .idle { ring(group, begun) }
        case "bye": stand(dev, group)
        case "goffer":
            guard isOn, key == group, signal.to == device, let sdp = signal.sdp, let id = signal.p, let config = config, dev < device else { return }
            if !seats.contains(where: { $0.id == dev }) {
                guard seats.count < Self.limit - 1 else { return }
                sit(dev, from, group, signal, since)
            }
            links[dev]?.close()
            guard let link = Link(self, dev, from, id, config) else { return }
            links[dev] = link
            link.pc.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: sdp)) { [weak self] error in
                DispatchQueue.main.async {
                    guard let self = self, self.links[dev] === link else { return }
                    if error != nil { return self.drop(link) }
                    self.addTracks(link)
                    link.flush()
                    link.pc.answer(for: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)) { sdp, _ in self.publish(sdp, "ganswer", link) }
                }
            }
        case "ganswer":
            guard let link = links[dev], link.user == from, link.id == signal.p, !link.ready, let sdp = signal.sdp else { return }
            link.pc.setRemoteDescription(RTCSessionDescription(type: .answer, sdp: sdp)) { [weak self] error in
                DispatchQueue.main.async { if error != nil { self?.drop(link) } else { link.flush() } }
            }
        case "gice":
            guard let link = links[dev], link.user == from, link.id == signal.p, let sdp = signal.sdp else { return }
            link.take(RTCIceCandidate(sdp: sdp, sdpMLineIndex: signal.idx ?? 0, sdpMid: signal.mid))
        default: break
        }
    }

    /// Says whether this phone was not there before
    @discardableResult
    private func sit(_ dev: String, _ user: String, _ group: String, _ signal: CallSignal, _ begun: Date) -> Bool {
        var list = running[group] ?? []
        let i = list.firstIndex { $0.id == dev }
        if i == nil { list.append(Seat(id: dev, user: user)) }
        let at = i ?? list.count - 1
        list[at].user = user
        list[at].camera = signal.cam ?? list[at].camera
        list[at].muted = signal.mute ?? list[at].muted
        list[at].since = begun
        list[at].seen = Date()
        running[group] = list.sorted { $0.id < $1.id }
        startClock()
        return i == nil
    }

    private func stand(_ dev: String, _ group: String) {
        running[group]?.removeAll { $0.id == dev }
        if running[group]?.isEmpty == true { running[group] = nil }
        if key == group { links.removeValue(forKey: dev)?.close(); tune() }
        if stage == .incoming, key == group, running[group] == nil { end() }
    }

    private func note(_ group: String, _ text: String, _ begun: Date) {
        if let old = noted[group], abs(old.timeIntervalSince(begun)) < 5 { return }
        noted[group] = begun
        mesh?.addNote(MeshManager.onlinePrefix + group, text)
    }

    private func ring(_ group: String, _ begun: Date) {
        guard stage == .idle, !calls.isBusy, let mesh = mesh, !mesh.isMuted(group), Pref.on(Pref.calls, mesh.slot), mesh.own.string(forKey: Pref.who) != "nobody" else { return }
        if let old = declined[group], abs(old.timeIntervalSince(begun)) < 5 { return }
        key = group
        uuid = UUID()
        minimised = false
        stage = .incoming
        let id = uuid
        DispatchQueue.main.asyncAfter(deadline: .now() + 40) { if self.stage == .incoming, self.uuid == id { self.end() } }
        guard calls.usesCallKit else { return ringInApp() }
        let update = CXCallUpdate()
        update.remoteHandle = CXHandle(type: .generic, value: title)
        update.localizedCallerName = title
        update.supportsHolding = false
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsDTMF = false
        systemShowsIncoming = true
        calls.provider.reportNewIncomingCall(with: uuid, update: update) { error in
            DispatchQueue.main.async { if error != nil { self.systemShowsIncoming = false; self.ringInApp() } }
        }
    }
    private func ringInApp() {
        if mesh?.soundEnabled == true { mesh?.voiceAndNotify.sendLocalNotification(title: title, body: "Звонок в группе") }
    }

    // MARK: Connections

    private func connect(_ seat: Seat) {
        guard isOn, let config = config, links[seat.id] == nil, device < seat.id, links.count < Self.limit - 1,
              let link = Link(self, seat.id, seat.user, UUID().uuidString, config) else { return }
        links[seat.id] = link
        addTracks(link)
        link.pc.offer(for: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)) { sdp, _ in self.publish(sdp, "goffer", link) }
    }

    private func addTracks(_ link: Link) {
        if let audio = audioTrack { link.pc.add(audio, streamIds: ["pulse"]) }
        if let video = videoTrack { link.sender = link.pc.add(video, streamIds: ["pulse"]) }
    }

    private func publish(_ sdp: RTCSessionDescription?, _ kind: String, _ link: Link) {
        DispatchQueue.main.async {
            guard self.links[link.dev] === link else { return }
            guard let sdp = sdp else { return self.drop(link) }
            // The candidates start right after this, so the description has to leave first
            self.send(CallSignal(t: kind, sdp: sdp.sdp, dev: self.device, to: link.dev, p: link.id), to: link.user)
            link.pc.setLocalDescription(sdp) { error in
                DispatchQueue.main.async { if error != nil { self.drop(link) } else { self.tune() } }
            }
        }
    }

    private func drop(_ link: Link) {
        guard links[link.dev] === link else { return }
        link.close()
        links[link.dev] = nil
        edit(link.dev) { $0.live = false; $0.video = nil }
        tune()
        // The other side heard of it as well. A new attempt a little later
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { if let seat = self.seats.first(where: { $0.id == link.dev }) { self.connect(seat) } }
    }

    private func edit(_ dev: String, _ change: (inout Seat) -> Void) {
        if let i = running[key]?.firstIndex(where: { $0.id == dev }) { change(&running[key]![i]) }
    }

    /// The picture goes to each phone separately, so the more people there are, the smaller it has to be
    private func tune() {
        let many = links.count, thrift = Pref.on(Pref.thrift)
        let rate = thrift ? 150_000 : many <= 1 ? 1_500_000 : many <= 3 ? 600_000 : 250_000
        for link in links.values {
            link.sender?.track = cameraOn ? videoTrack : nil // nothing is sent until the camera is on
            guard let sender = link.sender, cameraOn else {
                if link.pace != 0 { link.pace = 0; _ = link.pc.setBweMinBitrateBps(30_000, currentBitrateBps: nil, maxBitrateBps: 2_000_000) }
                continue
            }
            if link.pace != rate { // starts at full quality instead of climbing to it
                link.pace = rate
                _ = link.pc.setBweMinBitrateBps(NSNumber(value: rate / 3), currentBitrateBps: NSNumber(value: rate), maxBitrateBps: NSNumber(value: rate + 200_000))
            }
            let now = sender.parameters
            now.degradationPreference = NSNumber(value: RTCDegradationPreference.maintainResolution.rawValue)
            now.encodings.forEach {
                $0.minBitrateBps = NSNumber(value: rate / 3)
                $0.maxBitrateBps = NSNumber(value: rate)
                $0.maxFramerate = NSNumber(value: thrift || many > 3 ? 15 : 24)
                $0.scaleResolutionDownBy = NSNumber(value: thrift || many > 3 ? 2.0 : 1.0)
            }
            sender.parameters = now
        }
    }

    // MARK: Every second

    private func startClock() {
        guard clock == nil else { return }
        clock = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.tick() }
    }

    private func tick() {
        startClock()
        beats += 1
        for (group, list) in running {
            let people = mesh?.groupPeers(group) ?? []
            for seat in list where !people.contains(seat.user) || !(seat.live && group == key) && Date().timeIntervalSince(seat.seen) > 40 { stand(seat.id, group) }
        }
        guard isOn else {
            if running.isEmpty { clock?.invalidate(); clock = nil }
            return
        }
        if mesh?.groupPeers(key).isEmpty != false { return leave() } // removed from the group, or alone in it
        if beats % (Date() < ringUntil ? 5 : 15) == 0 { tellAll() }
        for link in links.values {
            if !link.live, Date().timeIntervalSince(link.born) > 25 { drop(link); continue }
            guard link.live else { continue }
            link.pc.statistics { [weak self] report in
                let level = report.statistics.values.filter { $0.type == "inbound-rtp" && $0.values["kind"] as? String == "audio" }.compactMap { ($0.values["audioLevel"] as? NSNumber)?.doubleValue }.max() ?? 0
                let own = report.statistics.values.filter { $0.type == "media-source" && $0.values["kind"] as? String == "audio" }.compactMap { ($0.values["audioLevel"] as? NSNumber)?.doubleValue }.max() ?? 0
                DispatchQueue.main.async { self?.heard(link.dev, level); self?.heard(Self.me, self?.isMuted == true ? 0 : own) }
            }
        }
    }

    private func heard(_ who: String, _ level: Double) {
        let on = isOn && level > 0.02
        if on != speaking.contains(who) { if on { speaking.insert(who) } else { speaking.remove(who) } }
    }

    // MARK: Controls

    func toggleMute() {
        guard calls.usesCallKit else { return setMuted(!isMuted) }
        calls.controller.request(CXTransaction(action: CXSetMutedCallAction(call: uuid, muted: !isMuted))) { error in
            if error != nil { DispatchQueue.main.async { self.setMuted(!self.isMuted) } }
        }
    }
    func setMuted(_ on: Bool) {
        isMuted = on
        audioTrack?.isEnabled = !on
        tellAll()
    }

    func toggleCamera() {
        if cameraOn {
            capturer?.stopCapture()
            cameraOn = false
            localVideo = nil
            tune()
            return tellAll()
        }
        AVCaptureDevice.requestAccess(for: .video) { ok in
            DispatchQueue.main.async {
                guard ok else { self.mesh?.notice = "Разреши Pulse доступ к камере в настройках iPhone"; return }
                guard self.isOn, self.startCamera() else { return }
                self.cameraOn = true
                self.localVideo = self.videoTrack
                self.tune()
                self.tellAll()
            }
        }
    }

    func flipCamera() {
        guard cameraOn else { return }
        front.toggle()
        capturer?.stopCapture { DispatchQueue.main.async { if self.cameraOn { _ = self.startCamera() } } }
    }

    private func startCamera() -> Bool {
        guard let (camera, format, fps) = CallCenter.camera(front: front, width: 640, height: 480) else { return false }
        capturer?.startCapture(with: camera, format: format, fps: min(24, fps))
        return true
    }

    // MARK: One connection

    final class Link: NSObject, RTCPeerConnectionDelegate {
        let dev: String, user: String, id: String, born = Date()
        private(set) var pc: RTCPeerConnection!
        var sender: RTCRtpSender?
        var live = false
        var pace = 0 // bits per second the picture was started with
        private(set) var ready = false
        private var early: [RTCIceCandidate] = []
        private weak var home: GroupCall?

        init?(_ home: GroupCall, _ dev: String, _ user: String, _ id: String, _ config: RTCConfiguration) {
            self.home = home
            self.dev = dev
            self.user = user
            self.id = id
            super.init()
            pc = CallCenter.factory.peerConnection(with: config, constraints: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: self)
            if pc == nil { return nil }
        }

        func take(_ candidate: RTCIceCandidate) {
            if ready { pc.add(candidate) { _ in } } else if early.count < 200 { early.append(candidate) }
        }
        func flush() {
            ready = true
            early.forEach { pc.add($0) { _ in } }
            early = []
        }
        func close() {
            pc.delegate = nil
            pc.close()
        }
        private func mine(_ work: @escaping (GroupCall) -> Void) {
            DispatchQueue.main.async { if let home = self.home, home.links[self.dev] === self { work(home) } }
        }

        func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {
            mine { home in if let video = stream.videoTracks.first { home.edit(self.dev) { $0.video = video } } }
        }
        func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
            mine { home in
                switch newState {
                case .connected, .completed:
                    self.live = true
                    home.edit(self.dev) { $0.live = true }
                case .disconnected: home.edit(self.dev) { $0.live = false }
                case .failed: home.drop(self)
                default: break
                }
            }
        }
        func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
            mine { home in
                home.send(CallSignal(t: "gice", sdp: candidate.sdp, mid: candidate.sdpMid, idx: candidate.sdpMLineIndex, dev: home.device, to: self.dev, p: self.id), to: self.user)
            }
        }
        func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
        func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
        func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
        func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
        func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
        func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}
    }
}

// MARK: - Screens

struct GroupCallView: View {
    @EnvironmentObject var mesh: MeshManager
    @ObservedObject var call = GroupCall.shared
    @ObservedObject private var sound = CallCenter.shared
    @State private var big: String?

    private struct Tile: Identifiable { let id: String, user: String, muted: Bool, live: Bool, video: RTCVideoTrack? }
    private var tiles: [Tile] {
        [Tile(id: GroupCall.me, user: mesh.myUsername, muted: call.isMuted, live: true, video: call.localVideo)]
            + call.seats.map { Tile(id: $0.id, user: $0.user, muted: $0.muted, live: $0.live, video: $0.camera ? $0.video : nil) }
    }

    var body: some View {
        let tone = mesh.tone(call.key)
        ZStack {
            Color(UIColor(hex: tone.hex).mixed(with: UIColor(hex: 0x1A191F), 0.72)).ignoresSafeArea()
            if call.stage == .incoming { incoming(tone) } else { room }
        }
        .foregroundColor(.white).buttonStyle(.plain)
    }

    private func incoming(_ tone: PersonTone) -> some View {
        VStack(spacing: 6) {
            Avatar(name: call.title, tone: tone, size: 118).padding(.top, 70).padding(.bottom, 24)
            Text(call.title).font(.system(size: 32, weight: .semibold)).lineLimit(1)
            Text("Звонок в группе").opacity(0.85)
            Text(call.seats.map { mesh.displayName($0.user) }.joined(separator: ", ")).opacity(0.85).lineLimit(2).multilineTextAlignment(.center)
            Spacer()
            HStack {
                button("phone.down.fill", "Отклонить", Color(UIColor(hex: 0xC8433A))) { call.leave() }
                button("phone.fill", "Ответить", Color(UIColor(hex: 0x2F8D55))) { call.answer() }
            }
        }
        .padding(.horizontal, 14).padding(.bottom, 34)
    }

    private var room: some View {
        let all = tiles, one = all.first { $0.id == big }, columns = all.count > 2 ? 2 : 1
        return VStack(spacing: 12) {
            ZStack {
                VStack(spacing: 2) {
                    Text(call.title).font(.system(size: 17, weight: .semibold)).lineLimit(1)
                    if call.seats.isEmpty { Text("Ждём остальных").font(.subheadline).opacity(0.85) } else { CallTimer(since: call.since, note: Self.people(all.count)).font(.subheadline).opacity(0.85) }
                }
                .padding(.horizontal, 52)
                HStack {
                    Button { call.minimised = true } label: { Image(systemName: "chevron.down").font(.system(size: 20, weight: .semibold)).frame(width: 48, height: 48).contentShape(Rectangle()) }.accessibilityLabel("Свернуть звонок")
                    Spacer()
                    if call.cameraOn { Button { call.flipCamera() } label: { Image(systemName: "arrow.triangle.2.circlepath.camera").font(.system(size: 18)).frame(width: 48, height: 48).contentShape(Rectangle()) }.accessibilityLabel("Перевернуть камеру") }
                }
            }
            if let one = one { tile(one, all.count) } else {
                VStack(spacing: 8) {
                    ForEach(Array(stride(from: 0, to: all.count, by: columns)), id: \.self) { start in
                        HStack(spacing: 8) { ForEach(all[start..<min(start + columns, all.count)]) { tile($0, all.count) } }
                    }
                }
            }
            HStack(alignment: .top) {
                button(call.isMuted ? "mic.slash.fill" : "mic.fill", call.isMuted ? "Включить микрофон" : "Выключить микрофон", on: call.isMuted) { call.toggleMute() }
                button("speaker.wave.2.fill", "Громкая связь", on: sound.isLoud) { sound.toggleLoud() }
                button("video.fill", "Камера", on: call.cameraOn) { call.toggleCamera() }
                button("phone.down.fill", "Выйти из звонка", Color(UIColor(hex: 0xC8433A))) { call.leave() }
            }
            .frame(maxWidth: 300)
        }
        .padding(.horizontal, 12).padding(.top, 4).padding(.bottom, 12)
    }

    private func tile(_ seat: Tile, _ count: Int) -> some View {
        let mine = seat.id == GroupCall.me, name = mine ? "Ты" : mesh.displayName(seat.user), loud = call.speaking.contains(seat.id)
        return Button { withAnimation(.easeOut(duration: 0.2)) { big = big == nil ? seat.id : nil } } label: {
            ZStack {
                Color.white.opacity(0.1)
                if let video = seat.video { VideoSurface(track: video, fill: true) } else {
                    Avatar(name: mine ? mesh.myName : name, tone: mine ? mesh.myTone : mesh.tone(seat.user), photo: mine ? mesh.myAvatarPhotoData : mesh.profiles[seat.user]?.avatarImageData, size: count > 4 ? 56 : 76)
                        .opacity(seat.live ? 1 : 0.5)
                }
            }
            .overlay(alignment: .bottomLeading) {
                HStack(spacing: 6) {
                    Text(seat.live ? name : "\(name), соединяем…").font(.system(size: 14, weight: .semibold)).lineLimit(1)
                    if seat.muted { Image(systemName: "mic.slash.fill").font(.system(size: 12)) }
                }
                .padding(.horizontal, 10).frame(height: 28).background(Color.black.opacity(seat.video == nil ? 0 : 0.4), in: Capsule()).padding(6)
            }
            .clipShape(RoundedRectangle(cornerRadius: 24, style: .continuous))
            .overlay { RoundedRectangle(cornerRadius: 24, style: .continuous).strokeBorder(Color(UIColor(hex: 0x8FD6A8)), lineWidth: loud ? 3 : 0) }
            .contentShape(Rectangle())
        }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(name + (seat.muted ? ", микрофон выключен" : "") + (loud ? ", говорит" : ""))
        .accessibilityHint(big == nil ? "Увеличить" : "Показать всех").accessibilityAddTraits(.isButton)
    }

    private func button(_ icon: String, _ title: String, _ color: Color? = nil, on: Bool = false, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            Image(systemName: icon).font(.system(size: 21)).foregroundColor(on ? Color(UIColor(hex: 0x242226)) : .white)
                .frame(width: 56, height: 56).background(on ? Color.white : color ?? Color.white.opacity(0.2), in: Circle()).frame(maxWidth: .infinity)
        }
        .accessibilityLabel(title).accessibilityAddTraits(on ? .isSelected : [])
    }

    static func people(_ n: Int) -> String { "\(n) " + ((2...4).contains(n % 10) && !(12...14).contains(n % 100) ? "человека" : "человек") }
}

/// Stands in the chat of a group while others talk
struct GroupCallBar: View {
    @EnvironmentObject var mesh: MeshManager
    @ObservedObject var call = GroupCall.shared
    let key: String
    let tone: PersonTone

    var body: some View {
        let seats = call.running[key] ?? []
        if !seats.isEmpty, !(call.isOn && call.key == key) {
            Button { call.join(key) } label: {
                HStack(spacing: 12) {
                    VStack(alignment: .leading, spacing: 1) {
                        Text("Идёт звонок").font(.system(size: 15, weight: .semibold))
                        Text(names(seats.map(\.user))).font(.system(size: 13)).lineLimit(1)
                    }
                    Spacer(minLength: 0)
                    Text("Войти").font(.system(size: 15, weight: .semibold)).foregroundColor(Color(UIColor(hex: 0x242226))).padding(.horizontal, 16).frame(height: 40).background(Color.white, in: Capsule())
                }
                .foregroundColor(.white).padding(.leading, 18).padding(.trailing, 6).frame(height: 52).background(tone.fill, in: Capsule())
            }
            .buttonStyle(.plain).padding(.horizontal, 12).padding(.bottom, 6).accessibilityElement(children: .combine)
        }
    }

    private func names(_ users: [String]) -> String {
        var seen = Set<String>()
        let all = users.filter { seen.insert($0).inserted }
        return all.prefix(2).map(mesh.displayName).joined(separator: ", ") + (all.count > 2 ? " и ещё \(all.count - 2)" : "")
    }
}
