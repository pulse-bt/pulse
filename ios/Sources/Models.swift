import Foundation
import SwiftUI

enum DeliveryStatus: String, Codable {
    case failed
    case sending
    case sent
    case delivered
    case read

    var rank: Int {
        switch self {
        case .failed: return 0
        case .sending: return 1
        case .sent: return 2
        case .delivered: return 3
        case .read: return 4
        }
    }
}

enum TTLOption: Int, CaseIterable, Identifiable, Codable {
    case off = 0
    case tenSeconds = 10
    case oneMinute = 60
    case fiveMinutes = 300
    case day = 86_400
    case week = 604_800
    case month = 2_592_000

    var id: Int { rawValue }

    var label: String {
        switch self {
        case .off: return "Выкл"
        case .tenSeconds: return "10 сек"
        case .oneMinute: return "1 мин"
        case .fiveMinutes: return "5 мин"
        case .day: return "1 день"
        case .week: return "7 дней"
        case .month: return "30 дней"
        }
    }
}

struct ChatMessage: Identifiable, Hashable, Codable {
    let id: String
    var chatId: String
    var senderId: String
    let senderName: String
    var text: String
    let imageData: Data?
    var audioData: Data? = nil
    let timestamp: Date
    let isFromMe: Bool
    var status: DeliveryStatus
    let ttlSeconds: Int
    var expiresAt: Date?
    // Optional, so history saved by older versions still loads
    var replyToId: String? = nil
    var replyText: String? = nil
    var forwardedFrom: String? = nil
    var edited: Bool? = nil
    var reactions: [String: String]? = nil
    var duration: Double? = nil
    var waveform: [Int]? = nil
    var kind: String? = nil      // video, circle, file, sticker; nil for text, photos and voice
    var file: MediaInfo? = nil
    var preview: Data? = nil     // small JPEG
    var sticker: Int? = nil
    var ready: Bool? = nil       // mine: uploaded, theirs: downloaded
    var lost: Bool? = nil        // the server no longer keeps the file
    var keep: Bool? = nil        // others still need the file on the server
    var options: [String]? = nil // a poll
    var votes: [String: Int]? = nil
    var hush: Bool? = nil        // arrives without a sound
    var album: String? = nil     // photos sent together have the same one
}

struct ChatRoom: Identifiable, Hashable, Codable {
    let id: String
    var title: String
    var avatar: String
    var isGroup: Bool
    var memberIds: [String]
    var lastMessageText: String
    var lastMessageDate: Date
    var supportsPhotos: Bool
    var unread: Int? = nil
    var pinned: Bool? = nil
    var draft: String? = nil
    var admins: [String]? = nil  // online groups; memberIds holds the usernames
    var left: Bool? = nil
    var pinnedId: String? = nil  // a message
    var archived: Bool? = nil
    var asks: Bool? = nil        // a stranger who was not let in yet
}

extension ChatMessage {
    /// The text under a photo. Older versions of Pulse show only the photo
    var caption: String? { imageData != nil && kind == nil && !text.isEmpty && text != "Фото" ? text : nil }

    /// One to three emoji and nothing else are shown large
    var isLargeEmoji: Bool {
        guard isText, replyText == nil, forwardedFrom == nil, (1...3).contains(text.count) else { return false }
        return text.unicodeScalars.allSatisfy { [0xFE0F, 0x200D, 0x20E3].contains($0.value) || $0.value >= 0x1F000 || (0x2300...0x23FF).contains($0.value) || (0x2600...0x27BF).contains($0.value) || (0x2B00...0x2BFF).contains($0.value) }
    }
}
