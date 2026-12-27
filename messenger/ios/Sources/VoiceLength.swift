import AVFoundation

/// Real length of voice messages from apps that do not send it
enum VoiceLength {
    private static var known: [String: Double] = [:]
    static func of(_ data: Data, id: String) -> Double {
        if let hit = known[id] { return hit }
        let length = (try? AVAudioPlayer(data: data))?.duration ?? 0
        known[id] = length
        return length
    }
}
