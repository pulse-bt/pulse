import Foundation
import CryptoKit

final class CryptoHelper {
    private var privateKey: P256.KeyAgreement.PrivateKey
    private var peerKeys: [String: SymmetricKey] = [:]
    private var peerFingerprints: [String: String] = [:]

    private let own: String

    init(slot: String = "") {
        own = Slot.key("pulse_e2e_privkey", slot)
        if let saved = KeychainHelper.load(key: own),
           let raw = Data(base64Encoded: saved),
           let key = try? P256.KeyAgreement.PrivateKey(rawRepresentation: raw) {
            self.privateKey = key
        } else {
            let key = P256.KeyAgreement.PrivateKey()
            KeychainHelper.save(key.rawRepresentation.base64EncodedString(), key: own)
            self.privateKey = key
        }
    }

    // Several accounts can take turns on one phone, each with its own key
    private static func slot(_ account: String) -> String { "pulse_e2e_privkey:\(account.lowercased())" }

    private func replace(_ key: P256.KeyAgreement.PrivateKey) {
        privateKey = key
        peerKeys = [:]
        peerFingerprints = [:]
        KeychainHelper.save(key.rawRepresentation.base64EncodedString(), key: own)
    }

    func use(account: String) {
        guard let raw = KeychainHelper.load(key: Self.slot(account)).flatMap({ Data(base64Encoded: $0) }),
              let key = try? P256.KeyAgreement.PrivateKey(rawRepresentation: raw), raw != privateKey.rawRepresentation else { return }
        replace(key)
    }

    func remember(account: String) {
        if !account.isEmpty { KeychainHelper.save(privateKey.rawRepresentation.base64EncodedString(), key: Self.slot(account)) }
    }

    // A new device gets the account key from an old one. The server passes the box on but cannot open it
    private func linkKey(_ publicKey: String) -> SymmetricKey? {
        guard let raw = Data(base64Encoded: publicKey), let other = try? P256.KeyAgreement.PublicKey(x963Representation: raw),
              let secret = try? privateKey.sharedSecretFromKeyAgreement(with: other) else { return nil }
        return SymmetricKey(data: SHA256.hash(data: Data("pulse-link".utf8) + secret.withUnsafeBytes { Data($0) }))
    }

    /// Both screens show the same signs only when nobody swapped a key on the way
    func linkCode(_ publicKey: String) -> String? {
        linkKey(publicKey).map { key in
            SHA256.hash(data: key.withUnsafeBytes { Data($0) }).prefix(8).map { Self.fpEmojis[Int($0) % Self.fpEmojis.count] }.joined(separator: " ")
        }
    }

    func sealKey(for publicKey: String) -> String? {
        linkKey(publicKey).flatMap { try? AES.GCM.seal(privateKey.rawRepresentation, using: $0).combined }?.base64EncodedString()
    }

    func adopt(box: String, from publicKey: String) -> Bool {
        guard let data = Data(base64Encoded: box), let key = linkKey(publicKey), let sealed = try? AES.GCM.SealedBox(combined: data),
              let raw = try? AES.GCM.open(sealed, using: key), let mine = try? P256.KeyAgreement.PrivateKey(rawRepresentation: raw),
              mine.publicKey.x963Representation.base64EncodedString() == publicKey else { return false }
        replace(mine)
        return true
    }

    private static let fpEmojis = ["🦊","⚡️","🌊","🚀","🔐","🌙","🔥","🎧","👾","💎","🛰️","🛡️","🍀","🎯","🧩","⭐️"]

    /// 65-byte uncompressed X9.63 P-256 public key (0x04 || X || Y) — 100% compatible with Android EC P-256
    var publicKeyBase64: String {
        privateKey.publicKey.x963Representation.base64EncodedString()
    }

    func deriveSharedKey(peerId: String, remotePublicKeyBase64: String) -> Bool {
        guard let raw = Data(base64Encoded: remotePublicKeyBase64),
              let remotePub = try? P256.KeyAgreement.PublicKey(x963Representation: raw),
              let secret = try? privateKey.sharedSecretFromKeyAgreement(with: remotePub) else {
            return false
        }
        let keyBytes = secret.withUnsafeBytes { bytes in
            Array(SHA256.hash(data: Data(bytes)))
        }
        peerKeys[peerId] = SymmetricKey(data: keyBytes)
        peerFingerprints[peerId] = (0..<8).map { Self.fpEmojis[Int(keyBytes[$0]) % Self.fpEmojis.count] }.joined()
        return true
    }

    func fingerprint(for peerId: String) -> String? {
        peerFingerprints[peerId]
    }

    func hasECDHKey(for peerId: String) -> Bool {
        peerKeys[peerId] != nil
    }

    /// Online chats use only the key agreed with the peer. There is no fallback key.
    func encryptOnline(_ plaintext: Data, peerId: String) -> Data? {
        guard let key = peerKeys[peerId] else { return nil }
        return try? AES.GCM.seal(plaintext, using: key).combined
    }

    func decryptOnline(_ combined: Data, peerId: String) -> Data? {
        guard let key = peerKeys[peerId], let box = try? AES.GCM.SealedBox(combined: combined) else { return nil }
        return try? AES.GCM.open(box, using: key)
    }
}
