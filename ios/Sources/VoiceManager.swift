import Foundation
import AVFoundation
import UIKit
import UserNotifications

struct VoiceClip {
    let data: Data
    let duration: Double
    let waveform: [Int]
}

final class VoiceAndNotifyManager: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published var isRecording = false
    @Published var recordingSeconds: Int = 0
    @Published var playingMessageId: String? { didSet { if (oldValue == nil) != (playingMessageId == nil) { UIDevice.current.isProximityMonitoringEnabled = playingMessageId != nil } } }
    /// A stopped recording that can be heard before it is sent
    @Published private(set) var draft: VoiceClip?
    static let draftId = "draft"
    /// The voice message after this one, it starts by itself
    var next: ((String) -> (id: String, audio: Data)?)?
    @Published var speed = max(1, UserDefaults.standard.double(forKey: "pulse_voice_speed"))

    private var recorder: AVAudioRecorder?
    private var player: AVAudioPlayer?
    private var currentRecordingURL: URL?
    private var recTimer: Timer?
    private var levels: [Float] = []

    override init() {
        super.init()
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
        NotificationCenter.default.addObserver(forName: UIDevice.proximityStateDidChangeNotification, object: nil, queue: .main) { [weak self] _ in self?.earChanged() }
    }

    /// At the ear the voice goes to the small speaker, as in a call
    private func earChanged() {
        guard let player = player, playingMessageId != nil, !CallCenter.shared.isBusy, !GroupCall.shared.isBusy else { return }
        let session = AVAudioSession.sharedInstance()
        let near = UIDevice.current.proximityState
        if near, session.currentRoute.outputs.contains(where: { $0.portType != .builtInSpeaker }) { return } // headphones
        try? session.setCategory(near ? .playAndRecord : .playback, mode: .default)
        try? session.setActive(true)
        player.play()
    }

    /// The account the notifications belong to
    var owner: () -> (slot: String, name: String) = { ("", "") }

    func sendLocalNotification(title: String, body: String, sound: Bool = true, chat: String? = nil) {
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = sound ? .default : nil
        if Slot.all.count > 1 { content.subtitle = "@\(owner().name)" }
        if let chat = chat {
            content.threadIdentifier = "\(owner().slot)|\(chat)"
            content.userInfo = ["chat": chat, "slot": owner().slot]
            content.categoryIdentifier = PushManager.category
        }
        let req = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }

    /// How much has been played, 0...1
    var position: Double { player.map { $0.duration > 0 ? $0.currentTime / $0.duration : 0 } ?? 0 }
    func seek(_ part: Double) { if let player = player { player.currentTime = min(0.99, max(0, part)) * player.duration } }

    /// Stops listening but keeps the recording, so it can be played
    func hearDraft() {
        if draft == nil {
            recTimer?.invalidate()
            recTimer = nil
            let duration = recorder?.currentTime ?? 0
            recorder?.stop()
            guard let url = currentRecordingURL, duration > 0, let data = try? Data(contentsOf: url) else { return }
            draft = VoiceClip(data: data, duration: duration, waveform: Self.waveform(levels))
        }
        if let clip = draft { playAudio(clip.data, messageId: Self.draftId) }
    }

    private func dropDraft() {
        if playingMessageId == Self.draftId { stopPlaying() }
        draft = nil
    }

    func startRecording() {
        stopPlaying()
        draft = nil
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playAndRecord, mode: .default, options: [.defaultToSpeaker])
            try session.setActive(true)
            let url = FileManager.default.temporaryDirectory.appendingPathComponent("voice_\(UUID().uuidString).m4a")
            let settings: [String: Any] = [
                AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
                AVSampleRateKey: 16000,
                AVNumberOfChannelsKey: 1,
                AVEncoderAudioQualityKey: AVAudioQuality.medium.rawValue
            ]
            recorder = try AVAudioRecorder(url: url, settings: settings)
            recorder?.isMeteringEnabled = true
            recorder?.record()
            levels = []
            currentRecordingURL = url
            DispatchQueue.main.async {
                self.isRecording = true
                self.recordingSeconds = 0
                self.recTimer?.invalidate()
                self.recTimer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
                    guard let self = self, let rec = self.recorder else { return }
                    rec.updateMeters()
                    self.levels.append(rec.averagePower(forChannel: 0))
                    let seconds = Int(rec.currentTime)
                    if seconds != self.recordingSeconds { self.recordingSeconds = seconds }
                    if seconds >= 1800 { // 30 minutes: stop listening, the clip can still be sent
                        self.recTimer?.invalidate()
                        rec.pause()
                    }
                }
            }
        } catch {
            isRecording = false
        }
    }

    func cancelRecording() {
        dropDraft()
        recTimer?.invalidate()
        recTimer = nil
        recorder?.stop()
        isRecording = false
        recordingSeconds = 0
        if let url = currentRecordingURL {
            try? FileManager.default.removeItem(at: url)
        }
        currentRecordingURL = nil
    }

    func stopRecording(onFinished: @escaping (VoiceClip) -> Void) {
        recTimer?.invalidate()
        recTimer = nil
        let duration = draft?.duration ?? recorder?.currentTime ?? 0
        dropDraft()
        recorder?.stop()
        isRecording = false
        recordingSeconds = 0
        guard let url = currentRecordingURL else { return }
        currentRecordingURL = nil
        if let data = try? Data(contentsOf: url), duration > 0 {
            onFinished(VoiceClip(data: data, duration: duration, waveform: Self.waveform(levels)))
        }
        try? FileManager.default.removeItem(at: url)
    }

    /// 32 bars from the measured loudness, 0...100
    private static func waveform(_ levels: [Float]) -> [Int] {
        guard !levels.isEmpty else { return [] }
        return (0..<32).map { bar in
            let from = bar * levels.count / 32
            let to = max(from + 1, (bar + 1) * levels.count / 32)
            let peak = levels[from..<min(to, levels.count)].max() ?? -50
            return Int(max(0, min(1, (peak + 50) / 45)) * 100)
        }
    }

    /// 1, 1.5, 2 and back. Stays for the next messages
    func nextSpeed() {
        speed = speed == 1 ? 1.5 : speed == 1.5 ? 2 : 1
        UserDefaults.standard.set(speed, forKey: "pulse_voice_speed")
        player?.rate = Float(speed)
    }

    func stopPlaying() {
        player?.stop()
        playingMessageId = nil
    }

    func playAudio(_ data: Data, messageId: String) {
        if playingMessageId == messageId {
            player?.stop()
            playingMessageId = nil
            return
        }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .default)
            try session.setActive(true)
            player = try AVAudioPlayer(data: data)
            player?.delegate = self
            player?.enableRate = true
            player?.rate = Float(speed)
            player?.play()
            playingMessageId = messageId
        } catch {
            playingMessageId = nil
        }
    }

    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        DispatchQueue.main.async {
            guard player === self.player, let ended = self.playingMessageId else { return }
            self.playingMessageId = nil
            if let more = self.next?(ended) { self.playAudio(more.audio, messageId: more.id) }
        }
    }
}
