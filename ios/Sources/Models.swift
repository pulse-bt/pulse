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

    var id: Int { rawValue }

    var label: String {
        switch self {
        case .off: return "Выкл"
        case .tenSeconds: return "10 сек"
        case .oneMinute: return "1 мин"
        case .fiveMinutes: return "5 мин"
        }
    }
}

struct ChatMessage: Identifiable, Hashable, Codable {
    let id: String
    let chatId: String
    let senderId: String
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
}
