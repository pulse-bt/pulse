import CryptoKit
import AVFoundation
import CallKit
import SwiftUI
import WebRTC

/// What the two phones say to each other during a call. Travels sealed with the key of the chat and is never stored.
/// Shared with Android (Calls.kt).
struct CallSignal: Codable {
    var t: String // offer, ring, answer, taken, ice, cam, end
    var sdp: String? = nil
    var mid: String? = nil
    var idx: Int32? = nil
    var dev: String? = nil   // which device of the person speaks
    var on: Bool? = nil
    var why: String? = nil   // end: busy, off, declined
    var at: Double? = nil    // offer: when it was made, seconds
    // A call of a group, see GroupCalls.swift
    var g: String? = nil     // the group, without "#"
    var to: String? = nil    // the device this is meant for
    var p: String? = nil     // the attempt to connect
    var cam: Bool? = nil
    var mute: Bool? = nil
    var ring: Bool? = nil
    var since: Double? = nil
}

/// Keeps Pulse running in the background, only when the person switched it on in the settings.
/// Without an Apple developer account there are no VoIP pushes, so a silent sound is the only way to stay reachable.
final class CallKeeper {
    static let shared = CallKeeper()
    private var player: AVAudioPlayer?
    private var watching = false

    func refresh() {
        if !watching {
            watching = true
            UIDevice.current.isBatteryMonitoringEnabled = true
            for name in [UIDevice.batteryLevelDidChangeNotification, UIDevice.batteryStateDidChangeNotification, UIApplication.didEnterBackgroundNotification,
                         UIApplication.didBecomeActiveNotification, AVAudioSession.interruptionNotification] {
                NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in self?.update() }
            }
        }
        update()
    }

    private var wanted: Bool {
        guard Pref.on(Pref.calls), Pref.on(Pref.background), Slot.all.contains(where: { Slot.token($0) != nil }),
              UIApplication.shared.applicationState != .active, CallCenter.shared.stage == .idle, !GroupCall.shared.isBusy else { return false }
        let device = UIDevice.current
        let low = device.batteryState == .unplugged && device.batteryLevel >= 0 && device.batteryLevel < 0.2
        return !(Pref.on(Pref.lowBattery) && low)
    }

    func update() {
        guard wanted else {
            if player != nil {
                player?.stop()
                player = nil
                if CallCenter.shared.stage == .idle, !GroupCall.shared.isBusy { try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation) }
            }
            return
        }
        if player?.isPlaying == true { return }
        // Mixes with the music of other apps and does not interrupt it
        try? AVAudioSession.sharedInstance().setCategory(.playback, options: .mixWithOthers)
        try? AVAudioSession.sharedInstance().setActive(true)
        player = try? AVAudioPlayer(data: Tone.wav(seconds: 10) { _ in 0 })
        player?.numberOfLoops = -1
        player?.play()
    }
}

enum Tone {
    static func wav(seconds: Double, rate: Int = 8000, _ sample: (Double) -> Double) -> Data {
        let count = Int(seconds * Double(rate))
        var data = Data()
        func add<T: FixedWidthInteger>(_ value: T) { withUnsafeBytes(of: value.littleEndian) { data.append(contentsOf: $0) } }
        data.append(Data("RIFF".utf8)); add(UInt32(36 + count * 2)); data.append(Data("WAVEfmt ".utf8))
        add(UInt32(16)); add(UInt16(1)); add(UInt16(1)); add(UInt32(rate)); add(UInt32(rate * 2)); add(UInt16(2)); add(UInt16(16))
        data.append(Data("data".utf8)); add(UInt32(count * 2))
        for i in 0..<count { add(Int16(max(-1, min(1, sample(Double(i) / Double(rate)))) * 32767)) }
        return data
    }

    /// The usual dial tone: 425 Hz, one second of sound, four of silence
    static let dial = wav(seconds: 5) { t in
        t >= 1 ? 0 : sin(2 * .pi * 425 * t) * 0.12 * min(1, min(t, 1 - t) / 0.03)
    }
}

final class CallCenter: NSObject, ObservableObject {
    static let shared = CallCenter()

    enum Stage: Equatable { case idle, calling, ringing, incoming, connecting, live, ended(String) }

    @Published private(set) var stage = Stage.idle
    @Published private(set) var user = ""
    @Published private(set) var since: Date?
    @Published private(set) var marks = "" // see `marks(_:_:)`
    @Published var minimised = false
    @Published private(set) var isMuted = false
    @Published private(set) var isLoud = false
    @Published private(set) var cameraOn = false
    @Published private(set) var peerCameraOn = false
    @Published private(set) var weak = false
    @Published private(set) var localVideo: RTCVideoTrack?
    @Published private(set) var remoteVideo: RTCVideoTrack?
    /// CallKit draws the incoming call itself; our own screen is needed only where it is missing
    @Published private(set) var systemShowsIncoming = false

    /// The account this call belongs to. It may differ from the one on the screen
    private(set) weak var mesh: MeshManager? { willSet { if newValue !== mesh { objectWillChange.send() } } }
    /// The account on the screen
    weak var shown: MeshManager?
    private let device = UUID().uuidString
    private var call = ""
    private var outgoing = false
    private var reached = false
    private var peerDevice: String?
    private var offer: CallSignal?
    private var waitingIce: [RTCIceCandidate] = []
    private var remoteSet = false
    private var finished: [String] = []
    private var timeout: DispatchWorkItem?
    private var tone: AVAudioPlayer?

    static let factory: RTCPeerConnectionFactory = {
        RTCInitializeSSL()
        return RTCPeerConnectionFactory(encoderFactory: RTCDefaultVideoEncoderFactory(), decoderFactory: RTCDefaultVideoDecoderFactory())
    }()
    private var pc: RTCPeerConnection?
    private var audioTrack: RTCAudioTrack?
    private var videoTrack: RTCVideoTrack?
    private var videoSender: RTCRtpSender?
    private var capturer: RTCCameraVideoCapturer?
    private var front = true

    #if targetEnvironment(simulator)
    let usesCallKit = false
    #else
    let usesCallKit = true
    #endif
    private(set) lazy var provider: CXProvider = {
        let config = CXProviderConfiguration()
        config.supportsVideo = true
        config.maximumCallsPerCallGroup = 1
        config.maximumCallGroups = 1
        config.includesCallsInRecents = false
        config.supportedHandleTypes = [.generic]
        let provider = CXProvider(configuration: config)
        provider.setDelegate(self, queue: .main)
        return provider
    }()
    let controller = CXCallController()
    private var uuid = UUID()

    var isBusy: Bool { if case .ended = stage { return false } else { return stage != .idle } }

    func setup(_ mesh: MeshManager) {
        self.mesh = mesh
        shown = mesh
        RTCAudioSession.sharedInstance().useManualAudio = usesCallKit
        listen(mesh)
        if usesCallKit { _ = provider }
    }

    func listen(_ mesh: MeshManager) {
        mesh.onlineRelay.onCall = { [weak self, weak mesh] from, call, payload in if let mesh = mesh { self?.received(mesh, from, call, payload) } }
        mesh.onlineRelay.onCallState = { [weak self, weak mesh] call, reached in if let self = self, mesh === self.mesh { self.state(call, reached) } }
    }

    // MARK: Starting and answering

    func start(_ user: String) {
        guard !isBusy, let mesh = shown ?? mesh else { return }
        self.mesh = mesh
        guard !GroupCall.shared.isBusy else { return mesh.notice = "Сначала заверши текущий звонок" }
        guard !mesh.isBlocked(user) else { return mesh.notice = "Контакт заблокирован. Сначала разблокируй" }
        guard mesh.onlineRelay.isConnected else { return mesh.notice = "Нет связи с сервером" }
        if (mesh.profiles[user]?.proto ?? 0) < 3 { return mesh.notice = "У собеседника старая версия Pulse, она не умеет звонить" }
        mesh.voiceAndNotify.stopPlaying()
        askMicrophone { [self] in
            guard !isBusy else { return }
            begin(user, call: UUID().uuidString, outgoing: true, .calling)
            if usesCallKit {
                let action = CXStartCallAction(call: uuid, handle: CXHandle(type: .generic, value: user))
                action.contactIdentifier = name
                controller.request(CXTransaction(action: action)) { error in
                    if error != nil { DispatchQueue.main.async { self.finish("Не удалось начать звонок", tell: false) } }
                }
            } else {
                activateAudio()
                makeOffer()
            }
            expire(after: 45) { $0.finish("Не отвечает") }
        }
    }

    func answer() {
        guard stage == .incoming else { return }
        if usesCallKit { controller.request(CXTransaction(action: CXAnswerCallAction(call: uuid))) { _ in } } else { accept() }
    }

    func hangUp() {
        guard isBusy else { return }
        if usesCallKit {
            controller.request(CXTransaction(action: CXEndCallAction(call: uuid))) { error in
                if error != nil { DispatchQueue.main.async { self.finish("Звонок завершён") } }
            }
        } else { finish("Звонок завершён") }
    }

    private var name: String { mesh?.profiles[user]?.shownName ?? "@\(user)" }

    private func begin(_ user: String, call: String, outgoing: Bool, _ stage: Stage) {
        clean()
        self.user = user
        self.call = call
        self.outgoing = outgoing
        uuid = UUID()
        minimised = false
        self.stage = stage
        CallKeeper.shared.update()
    }

    func askMicrophone(_ then: @escaping () -> Void) {
        AVAudioSession.sharedInstance().requestRecordPermission { ok in
            DispatchQueue.main.async { if ok { then() } else { self.mesh?.notice = "Разреши Pulse доступ к микрофону в настройках iPhone" } }
        }
    }

    private func expire(after seconds: Double, _ run: @escaping (CallCenter) -> Void) {
        timeout?.cancel()
        let id = call
        let work = DispatchWorkItem { [weak self] in if let self = self, self.call == id, self.stage != .live { run(self) } }
        timeout = work
        DispatchQueue.main.asyncAfter(deadline: .now() + seconds, execute: work)
    }

    // MARK: Signals

    func send(_ signal: CallSignal, to user: String? = nil, call: String? = nil, as own: MeshManager? = nil) {
        guard let mesh = own ?? mesh, let json = try? JSONEncoder().encode(signal) else { return }
        let user = user ?? self.user, call = call ?? self.call
        mesh.withPeer(user) { ready in
            guard ready, let sealed = mesh.crypto.encryptOnline(json, peerId: user) else { return }
            mesh.onlineRelay.sendCall(to: user, call: call, payload: "E2E2:" + sealed.base64EncodedString())
        }
    }

    private func received(_ mesh: MeshManager, _ from: String, _ call: String, _ payload: String) {
        guard !mesh.isBlocked(from), let cipher = Data(base64Encoded: String(payload.dropFirst(5))) else { return }
        func open() -> CallSignal? { mesh.crypto.decryptOnline(cipher, peerId: from).flatMap { try? JSONDecoder().decode(CallSignal.self, from: $0) } }
        mesh.withPeer(from) { [weak self] _ in
            if mesh.isBlocked(from) { return }
            if let signal = open() { self?.handle(mesh, signal, from, call); return }
            mesh.withPeer(from, refresh: true) { _ in if !mesh.isBlocked(from), let signal = open() { self?.handle(mesh, signal, from, call) } }
        }
    }

    private func state(_ call: String, _ reached: Bool) {
        guard call == self.call, stage == .calling, !self.reached else { return }
        // The server answers for each signal; only the offer matters here
        if reached { self.reached = true } else { finish("Сейчас не в сети") }
    }

    /// A signal for one account must never touch, or be answered by, a call of another
    private func handle(_ own: MeshManager, _ signal: CallSignal, _ from: String, _ call: String) {
        if signal.g != nil { // calls of a group ring only for the account on the screen
            if own === shown { GroupCall.shared.handle(signal, from) }
            return
        }
        if own === mesh { return handle(signal, from, call) }
        if isBusy {
            if signal.t == "offer" { send(CallSignal(t: "end", dev: device, why: "busy"), to: from, call: call, as: own) }
            return
        }
        mesh = own
        handle(signal, from, call)
    }

    private func handle(_ signal: CallSignal, _ from: String, _ call: String) {
        if signal.t == "offer" { return incoming(signal, from, call) }
        guard call == self.call, from == user, isBusy else { return }
        switch signal.t {
        case "ring":
            if stage == .calling { stage = .ringing }
        case "answer":
            guard outgoing, peerDevice == nil, let sdp = signal.sdp else { return }
            peerDevice = signal.dev ?? ""
            send(CallSignal(t: "taken", dev: peerDevice))
            stopTone()
            stage = .connecting
            expire(after: 25) { $0.finish("Не удалось соединиться") }
            pc?.setRemoteDescription(RTCSessionDescription(type: .answer, sdp: sdp)) { error in
                DispatchQueue.main.async { if error != nil { self.finish("Не удалось соединиться") } else { self.flushIce() } }
            }
        case "taken":
            if !outgoing, signal.dev != device { finish("Ответили на другом устройстве", tell: false) }
        case "ice":
            guard let sdp = signal.sdp else { return }
            if outgoing, let peer = peerDevice, let dev = signal.dev, dev != peer { return }
            let candidate = RTCIceCandidate(sdp: sdp, sdpMLineIndex: signal.idx ?? 0, sdpMid: signal.mid)
            if remoteSet { pc?.add(candidate) { _ in } } else if waitingIce.count < 200 { waitingIce.append(candidate) }
        case "cam":
            peerCameraOn = signal.on == true
        case "end":
            // One of several devices declining ends the call; "busy" and "off" only when nobody has answered
            if peerDevice != nil && signal.dev != peerDevice { return }
            let reasons = ["busy": "Занято", "off": "Не принимает звонки", "declined": "Звонок отклонён"]
            finish(reasons[signal.why ?? ""] ?? "Звонок завершён", tell: false)
        default: break
        }
    }

    private func incoming(_ signal: CallSignal, _ from: String, _ call: String) {
        guard let mesh = mesh, !finished.contains(call), call != self.call, signal.sdp != nil else { return }
        if let at = signal.at, abs(Date().timeIntervalSince1970 - at) > 90 { return } // an old recorded offer
        func refuse(_ why: String) { send(CallSignal(t: "end", dev: device, why: why), to: from, call: call) }
        let who = mesh.own.string(forKey: Pref.who) ?? "chats"
        let known = (mesh.messagesByChat[MeshManager.onlinePrefix + from] ?? []).contains { $0.isFromMe }
        guard Pref.on(Pref.calls, mesh.slot), who == "all" || who == "chats" && known else { return refuse("off") }
        if GroupCall.shared.isBusy { return refuse("busy") }
        if isBusy {
            // Both pressed "call" at once: the smaller id wins on both phones
            guard outgoing, from == user, peerDevice == nil, call < self.call else { return refuse("busy") }
            clean()
            if usesCallKit { provider.reportCall(with: uuid, endedAt: nil, reason: .unanswered) }
        }
        begin(from, call: call, outgoing: false, .incoming)
        offer = signal
        send(CallSignal(t: "ring", dev: device))
        expire(after: 50) { $0.finish("Пропущенный звонок", tell: false) }
        guard usesCallKit else { return ringInApp() }
        let update = CXCallUpdate()
        update.remoteHandle = CXHandle(type: .generic, value: "@\(from)")
        update.localizedCallerName = name
        update.hasVideo = false
        update.supportsHolding = false
        update.supportsGrouping = false
        update.supportsUngrouping = false
        update.supportsDTMF = false
        systemShowsIncoming = true
        provider.reportNewIncomingCall(with: uuid, update: update) { error in
            DispatchQueue.main.async { if error != nil { self.systemShowsIncoming = false; self.ringInApp() } }
        }
    }

    private func ringInApp() {
        if mesh?.soundEnabled == true { mesh?.voiceAndNotify.sendLocalNotification(title: name, body: "Звонит тебе") }
    }

    private func accept() {
        guard stage == .incoming, let sdp = offer?.sdp else { return }
        stage = .connecting
        systemShowsIncoming = false
        expire(after: 25) { $0.finish("Не удалось соединиться") }
        askMicrophone { [self] in
            guard stage == .connecting else { return }
            if !usesCallKit { activateAudio() }
            connect { pc in
                pc.setRemoteDescription(RTCSessionDescription(type: .offer, sdp: sdp)) { error in
                    DispatchQueue.main.async {
                        guard error == nil, self.pc === pc else { return self.finish("Не удалось соединиться") }
                        self.addTracks()
                        self.flushIce()
                        pc.answer(for: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)) { sdp, _ in self.publish(sdp, "answer", pc) }
                    }
                }
            }
        }
    }

    private static let pictures = "🐳 🦊 🐼 🐸 🦁 🐙 🦋 🐢 🐝 🦄 🐧 🦉 🐬 🦔 🐌 🦀 🍋 🍒 🍉 🍓 🍍 🥝 🍇 🥕 🌽 🍄 🥐 🧀 🍩 🍪 🍦 🎂 🚀 🚲 🚂 🚁 🛶 🎈 🎁 🎸 🎺 🥁 🎯 🎲 🧩 🏀 🎾 🏆 🌵 🌻 🌙 🌈 🌊 🔔 🔑 💎 🔭 🧲 💡 📎 🧭 ⏰ 🧦 🎩".components(separatedBy: " ")

    /// Four pictures made from the keys of both sides. The same on both phones: nobody stands in between
    static func marks(_ one: String?, _ two: String?) -> String {
        let prints = [one, two].compactMap { sdp -> String? in
            guard let sdp = sdp, let hit = sdp.range(of: "a=fingerprint:\\S+ [0-9A-Fa-f:]+", options: .regularExpression) else { return nil }
            return sdp[hit].components(separatedBy: " ").last?.uppercased()
        }.sorted()
        guard prints.count == 2 else { return "" }
        let hash = Array(SHA256.hash(data: Data(prints.joined(separator: "|").utf8)))
        return (0..<4).map { pictures[Int(hash[$0]) % 64] }.joined(separator: " ")
    }

    private func makeOffer() {
        connect { pc in
            self.addTracks()
            pc.offer(for: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil)) { sdp, _ in self.publish(sdp, "offer", pc) }
        }
    }

    private func publish(_ sdp: RTCSessionDescription?, _ kind: String, _ pc: RTCPeerConnection) {
        DispatchQueue.main.async {
            guard self.pc === pc else { return }
            guard let sdp = sdp else { return self.finish("Не удалось соединиться") }
            // The candidates start right after this, so the description has to leave first
            self.send(CallSignal(t: kind, sdp: sdp.sdp, dev: self.device, at: kind == "offer" ? Date().timeIntervalSince1970 : nil))
            pc.setLocalDescription(sdp) { error in
                DispatchQueue.main.async {
                    if error != nil { return self.finish("Не удалось соединиться") }
                    if !self.cameraOn { self.videoSender?.track = nil } // nothing is sent until the camera is on
                }
            }
        }
    }

    private func flushIce() {
        remoteSet = true
        waitingIce.forEach { pc?.add($0) { _ in } }
        waitingIce = []
    }

    // MARK: Connection

    private func connect(_ then: @escaping (RTCPeerConnection) -> Void) {
        let id = call
        Task { @MainActor in
            let config = await Self.configuration()
            guard id == call, isBusy, pc == nil else { return }
            guard let config = config else { return finish("Скрыть IP сейчас нельзя: сервер для звонков не отвечает") }
            guard let fresh = Self.factory.peerConnection(with: config, constraints: RTCMediaConstraints(mandatoryConstraints: nil, optionalConstraints: nil), delegate: self) else {
                return finish("Не удалось соединиться")
            }
            pc = fresh
            then(fresh)
        }
    }

    /// Nothing when the address has to stay hidden and our relay does not answer
    @MainActor static func configuration() async -> RTCConfiguration? {
        let answer = await API.call("GET", "/api/turn", token: (shared.isBusy ? shared.mesh : shared.shown)?.token)
        let servers = (answer.dict["servers"] as? [[String: Any]] ?? []).compactMap { item -> RTCIceServer? in
            guard let urls = item["urls"] as? [String] else { return nil }
            return RTCIceServer(urlStrings: urls, username: item["username"] as? String, credential: item["credential"] as? String)
        }
        // WebRTC cannot use our proxy, so with a proxy the other side at least never sees this address
        let relayOnly = Pref.on(Pref.hideIP) || Net.shared.active != nil
        if relayOnly, !servers.contains(where: { $0.username != nil }) { return nil }
        let config = RTCConfiguration()
        config.iceServers = servers
        config.sdpSemantics = .unifiedPlan
        config.iceTransportPolicy = relayOnly ? .relay : .all
        config.continualGatheringPolicy = .gatherContinually
        // After a weak moment catch up instead of staying seconds behind
        config.audioJitterBufferMaxPackets = 50
        config.audioJitterBufferFastAccelerate = true
        return config
    }

    private func addTracks() {
        let audio = Self.factory.audioTrack(with: Self.factory.audioSource(with: nil), trackId: "audio")
        audio.isEnabled = !isMuted
        audioTrack = audio
        pc?.add(audio, streamIds: ["pulse"])
        let source = Self.factory.videoSource()
        let video = Self.factory.videoTrack(with: source, trackId: "video")
        videoTrack = video
        capturer = RTCCameraVideoCapturer(delegate: source)
        videoSender = pc?.add(video, streamIds: ["pulse"])
    }

    // MARK: Controls

    func toggleMute() {
        guard usesCallKit else { return setMuted(!isMuted) }
        controller.request(CXTransaction(action: CXSetMutedCallAction(call: uuid, muted: !isMuted))) { error in
            if error != nil { DispatchQueue.main.async { self.setMuted(!self.isMuted) } }
        }
    }
    private func setMuted(_ on: Bool) {
        isMuted = on
        audioTrack?.isEnabled = !on
    }

    func toggleLoud() { setLoud(!isLoud) }
    func setLoud(_ on: Bool) {
        isLoud = on
        let session = RTCAudioSession.sharedInstance()
        session.lockForConfiguration()
        try? session.overrideOutputAudioPort(on ? .speaker : .none)
        session.unlockForConfiguration()
    }

    func toggleCamera() {
        if cameraOn {
            capturer?.stopCapture()
            videoSender?.track = nil
            _ = pc?.setBweMinBitrateBps(30_000, currentBitrateBps: nil, maxBitrateBps: 4_000_000)
            cameraOn = false
            localVideo = nil
            send(CallSignal(t: "cam", on: false))
            return
        }
        AVCaptureDevice.requestAccess(for: .video) { ok in
            DispatchQueue.main.async {
                guard ok else { self.mesh?.notice = "Разреши Pulse доступ к камере в настройках iPhone"; return }
                guard self.isBusy, let track = self.videoTrack, self.startCamera() else { return }
                self.videoSender?.track = track
                self.sharpen()
                self.cameraOn = true
                self.localVideo = track
                self.setLoud(true)
                self.send(CallSignal(t: "cam", on: true))
            }
        }
    }

    /// Without this the picture starts at 300 kbit/s and gets sharp only slowly. Now it starts at full quality and keeps its size:
    /// when the network is weak, there are fewer frames, not a blurred picture
    private func sharpen() {
        _ = pc?.setBweMinBitrateBps(500_000, currentBitrateBps: 2_500_000, maxBitrateBps: 4_000_000)
        guard let sender = videoSender else { return }
        let now = sender.parameters
        now.degradationPreference = NSNumber(value: RTCDegradationPreference.maintainResolution.rawValue)
        now.encodings.forEach { $0.minBitrateBps = 500_000; $0.maxBitrateBps = 3_500_000; $0.maxFramerate = 30 }
        sender.parameters = now
    }

    func flipCamera() {
        guard cameraOn else { return }
        front.toggle()
        capturer?.stopCapture { DispatchQueue.main.async { _ = self.startCamera() } }
    }

    private func startCamera() -> Bool {
        guard let (camera, format, fps) = Self.camera(front: front, width: 1280, height: 720) else { return false }
        capturer?.startCapture(with: camera, format: format, fps: fps)
        return true
    }
    static func camera(front: Bool, width: Int32, height: Int32) -> (AVCaptureDevice, AVCaptureDevice.Format, Int)? {
        func distance(_ format: AVCaptureDevice.Format) -> Int32 {
            let size = CMVideoFormatDescriptionGetDimensions(format.formatDescription)
            return abs(size.width - width) + abs(size.height - height)
        }
        let devices = RTCCameraVideoCapturer.captureDevices()
        guard let camera = devices.first(where: { $0.position == (front ? .front : .back) }) ?? devices.first,
              let format = RTCCameraVideoCapturer.supportedFormats(for: camera).min(by: { distance($0) < distance($1) }) else { return nil }
        return (camera, format, Int(min(30, format.videoSupportedFrameRateRanges.map(\.maxFrameRate).max() ?? 30)))
    }

    // MARK: Sound

    func activateAudio() {
        let session = RTCAudioSession.sharedInstance()
        session.lockForConfiguration()
        try? session.setCategory(AVAudioSession.Category.playAndRecord, mode: .voiceChat, options: [.allowBluetooth])
        if !usesCallKit { try? session.setActive(true) }
        session.unlockForConfiguration()
        session.isAudioEnabled = true
        if outgoing { startTone() }
    }

    private func startTone() {
        guard stage == .calling || stage == .ringing, tone == nil else { return }
        tone = try? AVAudioPlayer(data: Tone.dial)
        tone?.numberOfLoops = -1
        tone?.play()
    }
    private func stopTone() { tone?.stop(); tone = nil }

    // MARK: End

    private func finish(_ text: String, tell: Bool = true) {
        guard isBusy else { return }
        let seconds = since.map { Date().timeIntervalSince($0) } ?? 0
        if tell { send(CallSignal(t: "end", dev: device, why: stage == .incoming ? "declined" : nil)) }
        // The caller writes the call into the chat of both, so a phone that was off also learns about it
        if outgoing { mesh?.logCall(user, seconds: seconds) }
        finished = Array((finished + [call]).suffix(50))
        if usesCallKit { provider.reportCall(with: uuid, endedAt: nil, reason: .remoteEnded) }
        clean()
        stage = .ended(text)
        let id = call
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.8) {
            if self.call == id, case .ended = self.stage { self.stage = .idle; self.minimised = false; CallKeeper.shared.update() }
        }
    }

    private func clean() {
        timeout?.cancel()
        stopTone()
        capturer?.stopCapture()
        capturer = nil
        pc?.delegate = nil
        pc?.close()
        pc = nil
        audioTrack = nil
        videoTrack = nil
        videoSender = nil
        localVideo = nil
        remoteVideo = nil
        waitingIce = []
        remoteSet = false
        offer = nil
        peerDevice = nil
        reached = false
        since = nil
        isMuted = false
        isLoud = false
        cameraOn = false
        peerCameraOn = false
        weak = false
        front = true
        systemShowsIncoming = false
        if !usesCallKit { RTCAudioSession.sharedInstance().isAudioEnabled = false }
    }
}

extension CallCenter: CXProviderDelegate {
    func providerDidReset(_ provider: CXProvider) { finish("Звонок завершён"); GroupCall.shared.end() }
    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        if GroupCall.shared.isBusy, action.callUUID == GroupCall.shared.uuid {
            provider.reportOutgoingCall(with: action.callUUID, connectedAt: Date())
            return action.fulfill()
        }
        guard action.callUUID == uuid else { return action.fail() }
        let update = CXCallUpdate()
        update.localizedCallerName = name
        provider.reportCall(with: uuid, updated: update)
        makeOffer()
        action.fulfill()
    }
    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        if GroupCall.shared.isBusy, action.callUUID == GroupCall.shared.uuid { GroupCall.shared.accept(); return action.fulfill() }
        guard action.callUUID == uuid else { return action.fail() }
        accept()
        action.fulfill()
    }
    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        if GroupCall.shared.isBusy, action.callUUID == GroupCall.shared.uuid { GroupCall.shared.end() } else if action.callUUID == uuid { finish("Звонок завершён") }
        action.fulfill()
    }
    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        if GroupCall.shared.isOn { GroupCall.shared.setMuted(action.isMuted) } else { setMuted(action.isMuted) }
        action.fulfill()
    }
    func provider(_ provider: CXProvider, didActivate audioSession: AVAudioSession) {
        RTCAudioSession.sharedInstance().audioSessionDidActivate(audioSession)
        activateAudio()
        if isLoud { setLoud(true) }
    }
    func provider(_ provider: CXProvider, didDeactivate audioSession: AVAudioSession) {
        RTCAudioSession.sharedInstance().audioSessionDidDeactivate(audioSession)
        RTCAudioSession.sharedInstance().isAudioEnabled = false
        CallKeeper.shared.update()
    }
}

extension CallCenter: RTCPeerConnectionDelegate {
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange stateChanged: RTCSignalingState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didAdd stream: RTCMediaStream) {
        DispatchQueue.main.async { if peerConnection === self.pc, let video = stream.videoTracks.first { self.remoteVideo = video } }
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove stream: RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection: RTCPeerConnection) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceConnectionState) {
        DispatchQueue.main.async {
            guard peerConnection === self.pc, self.isBusy else { return }
            switch newState {
            case .connected, .completed:
                self.weak = false
                guard self.stage != .live else { return }
                self.timeout?.cancel()
                self.stage = .live
                self.since = Date()
                self.marks = Self.marks(peerConnection.localDescription?.sdp, peerConnection.remoteDescription?.sdp)
                if self.usesCallKit, self.outgoing { self.provider.reportOutgoingCall(with: self.uuid, connectedAt: Date()) }
                if self.cameraOn { self.send(CallSignal(t: "cam", on: true)) }
            case .disconnected: self.weak = true
            case .failed: self.finish(self.stage == .live ? "Связь прервалась" : "Не удалось соединиться")
            default: break
            }
        }
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didChange newState: RTCIceGatheringState) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didGenerate candidate: RTCIceCandidate) {
        DispatchQueue.main.async {
            guard peerConnection === self.pc else { return }
            self.send(CallSignal(t: "ice", sdp: candidate.sdp, mid: candidate.sdpMid, idx: candidate.sdpMLineIndex, dev: self.device))
        }
    }
    func peerConnection(_ peerConnection: RTCPeerConnection, didRemove candidates: [RTCIceCandidate]) {}
    func peerConnection(_ peerConnection: RTCPeerConnection, didOpen dataChannel: RTCDataChannel) {}
}

// MARK: - Screen

struct CallView: View {
    @EnvironmentObject var mesh: MeshManager
    @ObservedObject var call = CallCenter.shared

    private var status: String {
        switch call.stage {
        case .calling: return "Вызываем…"
        case .ringing: return "Звоним…"
        case .incoming: return "Звонок Pulse"
        case .connecting: return "Соединяем…"
        case .ended(let text): return text
        default: return ""
        }
    }

    @State private var shown = true
    @State private var corner = Alignment.topTrailing
    @State private var move = CGSize.zero

    private var video: Bool { call.peerCameraOn && call.remoteVideo != nil }
    /// With a picture of the other person nothing stays in front of it for long
    private var panel: Bool { shown || !video }

    var body: some View {
        let profile = mesh.profiles[call.user], tone = mesh.tone(call.user)
        ZStack {
            Color(UIColor(hex: tone.hex).mixed(with: UIColor(hex: 0x1A191F), 0.72)).ignoresSafeArea()
            if video, let track = call.remoteVideo {
                VideoSurface(track: track, fill: true).ignoresSafeArea()
                Color.clear.contentShape(Rectangle()).ignoresSafeArea().onTapGesture { withAnimation(.easeOut(duration: 0.2)) { shown.toggle() } }
                    .accessibilityLabel(shown ? "Убрать кнопки" : "Показать кнопки").accessibilityAddTraits(.isButton)
                if panel {
                    VStack {
                        LinearGradient(colors: [.black.opacity(0.5), .clear], startPoint: .top, endPoint: .bottom).frame(height: 130)
                        Spacer()
                        LinearGradient(colors: [.clear, .black.opacity(0.55)], startPoint: .top, endPoint: .bottom).frame(height: 170)
                    }
                    .ignoresSafeArea().allowsHitTesting(false)
                }
            }
            if panel {
                VStack(spacing: video ? 0 : 6) {
                    if !video {
                        Avatar(name: profile?.shownName ?? call.user, tone: tone, photo: profile?.avatarImageData, size: 118)
                            .background { Waves(on: call.isBusy) }.padding(.top, 70).padding(.bottom, 24)
                    }
                    Text(profile?.shownName ?? "@\(call.user)").font(.system(size: video ? 17 : 32, weight: .semibold)).lineLimit(1).padding(.horizontal, video ? 52 : 0)
                    Group { if let since = call.since { CallTimer(since: since, note: video ? nil : "зашифрован") } else { Text(status) } }
                        .font(video ? .subheadline : .body).opacity(0.85)
                    if !video, call.since != nil, !call.marks.isEmpty {
                        Text(call.marks).font(.system(size: 24)).padding(.top, 10)
                        Text("Сравните голосом: одинаковые, значит никто не подслушивает").font(.footnote).multilineTextAlignment(.center).opacity(0.85).frame(maxWidth: 280)
                    }
                    if call.weak { Text("Плохая связь").font(video ? .footnote : .subheadline).opacity(0.85) }
                    if call.isMuted && !video { note("Микрофон выключен, тебя не слышно") }
                    Spacer().allowsHitTesting(false)
                    controls.frame(maxWidth: video ? 300 : 600)
                }
                .padding(.top, video ? 4 : 0).padding(.horizontal, 14).padding(.bottom, video ? 12 : 34)
                .transition(.opacity)
            }
            if let track = call.localVideo { mine(track) }
            if panel && call.stage != .incoming {
                Button { call.minimised = true } label: { Image(systemName: "chevron.down").font(.system(size: 20, weight: .semibold)).frame(width: 48, height: 48).contentShape(Rectangle()) }
                    .accessibilityLabel("Свернуть звонок").frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading).padding(.leading, 10)
            }
        }
        .foregroundColor(.white).buttonStyle(.plain)
        .statusBarHidden(!panel)
        .task(id: "\(video) \(shown) \(call.isMuted) \(call.isLoud) \(call.cameraOn)") {
            guard video else { return shown = true }
            guard shown, !UIAccessibility.isVoiceOverRunning, (try? await Task.sleep(nanoseconds: 4_000_000_000)) != nil else { return }
            withAnimation(.easeOut(duration: 0.3)) { shown = false }
        }
    }

    /// My own camera. It moves to any corner, a tap turns the camera around
    private func mine(_ track: RTCVideoTrack) -> some View {
        let top = corner.vertical == .top, right = corner.horizontal == .trailing
        return VideoSurface(track: track, fill: true).frame(width: video ? 90 : 108, height: video ? 126 : 152).clipShape(RoundedRectangle(cornerRadius: 20, style: .continuous))
            .contentShape(Rectangle())
            .onTapGesture { call.flipCamera() }.accessibilityLabel("Моя камера. Нажми, чтобы перевернуть")
            .offset(move)
            .gesture(DragGesture(minimumDistance: 8).onChanged { move = $0.translation }.onEnded { drag in
                let far = drag.predictedEndTranslation
                withAnimation(.soft(0.35)) {
                    corner = Alignment(horizontal: far.width > 80 ? .trailing : far.width < -80 ? .leading : corner.horizontal,
                                       vertical: far.height > 80 ? .bottom : far.height < -80 ? .top : corner.vertical)
                    move = .zero
                }
            })
            .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: corner).padding(.horizontal, 16)
            .padding(.top, top && panel ? (video || !right ? 56 : 12) : 12).padding(.bottom, !top && panel ? (video ? 84 : 150) : 12)
    }

    private func note(_ text: String) -> some View {
        Text(text).font(.subheadline).padding(.horizontal, 18).frame(minHeight: 40).background(Color.white.opacity(0.14), in: Capsule()).padding(.top, 14)
    }

    @ViewBuilder private var controls: some View {
        if call.stage == .incoming {
            HStack {
                round("phone.down.fill", "Отклонить", Color(UIColor(hex: 0xC8433A))) { call.hangUp() }
                round("phone.fill", "Ответить", Color(UIColor(hex: 0x2F8D55))) { call.answer() }
            }
        } else if call.isBusy {
            HStack(alignment: .top) {
                round(call.isMuted ? "mic.slash.fill" : "mic.fill", call.isMuted ? "Включить микрофон" : "Выключить микрофон", on: call.isMuted) { call.toggleMute() }
                round("speaker.wave.2.fill", "Громкая связь", on: call.isLoud) { call.toggleLoud() }
                round("video.fill", "Камера", on: call.cameraOn) { call.toggleCamera() }.disabled(call.stage != .live).opacity(call.stage == .live ? 1 : 0.5)
                round("phone.down.fill", "Завершить", Color(UIColor(hex: 0xC8433A))) { call.hangUp() }
            }
        }
    }

    /// Over a picture the buttons are smaller and need no words
    private func round(_ icon: String, _ title: String, _ color: Color? = nil, on: Bool = false, _ run: @escaping () -> Void) -> some View {
        Button(action: run) {
            VStack(spacing: 8) {
                Image(systemName: icon).font(.system(size: video ? 21 : 24)).foregroundColor(on ? Color(UIColor(hex: 0x242226)) : .white)
                    .frame(width: video ? 54 : 64, height: video ? 54 : 64).background(on ? Color.white : color ?? Color.white.opacity(video ? 0.26 : 0.17), in: Circle())
                if !video { Text(title).font(.footnote).multilineTextAlignment(.center).lineLimit(2) }
            }
            .frame(maxWidth: .infinity)
        }
        .accessibilityLabel(title).accessibilityAddTraits(on ? .isSelected : [])
    }
}

struct CallTimer: View {
    let since: Date
    var note: String? = nil
    var body: some View {
        TimelineView(.periodic(from: since, by: 1)) { context in
            let s = max(0, Int(context.date.timeIntervalSince(since)))
            Text(String(format: "%02d:%02d", s / 60, s % 60) + (note.map { ", \($0)" } ?? "")).monospacedDigit()
        }
    }
}

/// The only animation of a call
private struct Waves: View {
    let on: Bool
    var body: some View {
        if on && !Pref.isCalm {
            TimelineView(.animation) { context in
                let t = context.date.timeIntervalSinceReferenceDate / 2.4
                ZStack {
                    ForEach(0..<3, id: \.self) { i in
                        let part = (t + Double(i) / 3).truncatingRemainder(dividingBy: 1)
                        Circle().fill(Color.white.opacity(0.16 * (1 - part))).scaleEffect(1 + part * 0.75)
                    }
                }
            }
        }
    }
}

/// The bar of a running call stands above the screens, never on top of them
struct MainView: View {
    var body: some View {
        VStack(spacing: 0) {
            CallBar()
            RootView()
        }
        .background(Color.paper.ignoresSafeArea())
    }
}

struct CallBar: View {
    @ObservedObject var call = CallCenter.shared
    @ObservedObject private var group = GroupCall.shared
    var body: some View {
        let many = group.isOn && group.minimised
        if many || call.isBusy && call.minimised {
            Button { withAnimation(.snappy) { if many { group.minimised = false } else { call.minimised = false } } } label: {
                HStack(spacing: 10) {
                    Image(systemName: (many ? group.isMuted : call.isMuted) ? "mic.slash.fill" : "phone.fill")
                    Text("Вернуться к звонку")
                    Spacer()
                    if let since = many ? group.since : call.since { CallTimer(since: since).fontWeight(.semibold) }
                }
                .foregroundColor(.white).padding(.horizontal, 18).frame(height: 46).background(Color(UIColor(hex: 0x2F7D50)), in: Capsule())
            }
            .buttonStyle(.plain).padding(.horizontal, 12).padding(.vertical, 4)
        }
    }
}

struct VideoSurface: UIViewRepresentable {
    let track: RTCVideoTrack
    let fill: Bool

    final class Holder { var track: RTCVideoTrack? }
    func makeCoordinator() -> Holder { Holder() }
    func makeUIView(context: Context) -> RTCMTLVideoView {
        let view = RTCMTLVideoView()
        view.videoContentMode = fill ? .scaleAspectFill : .scaleAspectFit
        return view
    }
    func updateUIView(_ view: RTCMTLVideoView, context: Context) {
        guard context.coordinator.track !== track else { return }
        context.coordinator.track?.remove(view)
        track.add(view)
        context.coordinator.track = track
    }
    static func dismantleUIView(_ view: RTCMTLVideoView, coordinator: Holder) { coordinator.track?.remove(view) }
}
