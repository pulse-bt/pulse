import Foundation
import Network

struct ProxyServer: Codable, Identifiable, Hashable {
    enum Kind: String, Codable, CaseIterable {
        case socks5, http, https
        var title: String { self == .socks5 ? "SOCKS5" : rawValue.uppercased() }
    }
    var id = UUID().uuidString
    var kind = Kind.socks5
    var host = ""
    var port = 1080
    var user = ""
    var password = ""

    var isValid: Bool {
        (1...65535).contains(port) && host.range(of: "^[A-Za-z0-9.:-]{1,253}$", options: .regularExpression) != nil
    }
}

/// Every request of the app goes through `session`, so an enabled proxy covers all of it.
/// When the proxy does not answer, requests fail: the app never falls back to a direct connection.
final class Net: ObservableObject {
    static let shared = Net()
    /// Only since iOS 17 the system sends WebSockets through a proxy and lets us forbid the fallback
    static var canProxy: Bool { if #available(iOS 17.0, *) { return true } else { return false } }

    struct Settings: Codable, Equatable {
        var on = false
        var chosen: String?
        var list: [ProxyServer] = []
    }

    @Published private(set) var settings: Settings
    /// The connection has to be opened again with the new settings
    var onChange: (() -> Void)?
    private let lock = NSLock()
    private var current: URLSession

    var session: URLSession {
        lock.lock()
        defer { lock.unlock() }
        return current
    }

    var active: ProxyServer? { Self.active(settings) }

    private init() {
        // The passwords of the proxies are in there, so it lives in the keychain
        let saved = KeychainHelper.load(key: "pulse_proxy").flatMap { try? JSONDecoder().decode(Settings.self, from: Data($0.utf8)) } ?? Settings()
        settings = saved
        current = Self.make(Self.active(saved))
    }

    func update(_ change: (inout Settings) -> Void) {
        var next = settings
        change(&next)
        if !next.list.contains(where: { $0.id == next.chosen }) { next.chosen = next.list.first?.id }
        if next.chosen == nil { next.on = false }
        guard next != settings else { return }
        let before = active
        settings = next
        if let data = try? JSONEncoder().encode(next) { KeychainHelper.save(String(decoding: data, as: UTF8.self), key: "pulse_proxy") }
        guard before != active else { return }
        let fresh = Self.make(active)
        lock.lock()
        let old = current
        current = fresh
        lock.unlock()
        old.invalidateAndCancel()
        onChange?()
    }

    private static func active(_ s: Settings) -> ProxyServer? {
        s.on && canProxy ? s.list.first { $0.id == s.chosen && $0.isValid } : nil
    }

    static func make(_ proxy: ProxyServer?) -> URLSession {
        let config = URLSessionConfiguration.default
        config.urlCache = nil
        if #available(iOS 17.0, *), let proxy = proxy, let port = NWEndpoint.Port(rawValue: UInt16(proxy.port)) {
            let end = NWEndpoint.hostPort(host: NWEndpoint.Host(proxy.host), port: port)
            var route = proxy.kind == .socks5
                ? ProxyConfiguration(socksv5Proxy: end)
                : ProxyConfiguration(httpCONNECTProxy: end, tlsOptions: proxy.kind == .https ? NWProtocolTLS.Options() : nil)
            if !proxy.user.isEmpty { route.applyCredential(username: proxy.user, password: proxy.password) }
            route.allowFailover = false
            config.proxyConfigurations = [route]
        }
        return URLSession(configuration: config)
    }

    /// Milliseconds to our server through this proxy, nil when it does not work
    static func check(_ proxy: ProxyServer) async -> Int? {
        guard canProxy, proxy.isValid, let url = URL(string: "\(OnlineRelayManager.httpBase)/health") else { return nil }
        let session = make(proxy)
        defer { session.invalidateAndCancel() }
        let start = Date()
        guard let (_, response) = try? await session.data(for: URLRequest(url: url, timeoutInterval: 10)),
              (response as? HTTPURLResponse)?.statusCode == 200 else { return nil }
        return Int(Date().timeIntervalSince(start) * 1000)
    }
}

struct Answer {
    let code: Int // 0 without a connection
    let json: Any?
    var dict: [String: Any] { json as? [String: Any] ?? [:] }
    var ok: Bool { code == 200 }
    var error: String? { ok ? nil : dict["error"] as? String ?? (code == 0 ? "Нет связи с сервером" : "Не получилось, попробуй ещё раз") }
    var banned: Bool { dict["banned"] as? Bool == true }
}

enum API {
    /// Without a token of its own a request goes out as the account on the screen
    static func call(_ method: String, _ path: String, _ body: [String: Any]? = nil, token own: String? = nil) async -> Answer {
        guard let url = URL(string: OnlineRelayManager.httpBase + path) else { return Answer(code: 0, json: nil) }
        var req = URLRequest(url: url, timeoutInterval: 30)
        req.httpMethod = method
        if let token = own ?? Slot.token(Slot.current), !token.isEmpty { req.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization") }
        if let body = body {
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
            req.httpBody = try? JSONSerialization.data(withJSONObject: body)
        }
        guard let (data, response) = try? await Net.shared.session.data(for: req) else { return Answer(code: 0, json: nil) }
        return Answer(code: (response as? HTTPURLResponse)?.statusCode ?? 0, json: try? JSONSerialization.jsonObject(with: data))
    }
}
