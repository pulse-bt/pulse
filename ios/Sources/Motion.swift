import Lottie
import SwiftUI
import UIKit

private struct GapKey: EnvironmentKey { static let defaultValue = Color.paper }
private struct SnapshotKey: EnvironmentKey { static let defaultValue = false }
extension EnvironmentValues {
    /// What lies behind an icon: its cut-out parts take this colour
    var gap: Color { get { self[GapKey.self] } set { self[GapKey.self] = newValue } }
    /// A picture of the view is being taken. Only plain SwiftUI gets into it, so the system icon stands in
    var snapshot: Bool { get { self[SnapshotKey.self] } set { self[SnapshotKey.self] = newValue } }
}

extension Animation {
    /// The one curve of the interface: quick start, soft stop, no overshoot
    static func soft(_ seconds: Double = 0.3) -> Animation { .timingCurve(0.22, 1, 0.36, 1, duration: seconds) }
}

/// The vector animations of the interface, drawn for Pulse. The files are shared with Android (assets/motion).
enum Motion {
    /// Reactions that have a drawing of their own
    static let reactions = ["❤️": "love", "👍": "yes", "😂": "haha", "😮": "wow2", "😢": "sad2", "🔥": "hot"]
    private static var texts: [String: String] = [:]
    private static var ready: [String: LottieAnimation] = [:]
    private static var reacted: [String: Date] = [:]

    private static func rgb(_ color: UIColor) -> String {
        var r: CGFloat = 0, g: CGFloat = 0, b: CGFloat = 0, a: CGFloat = 0
        color.getRed(&r, green: &g, blue: &b, alpha: &a)
        return String(format: "[%.3f,%.3f,%.3f,1]", locale: Locale(identifier: "en_US_POSIX"), Double(r), Double(g), Double(b))
    }

    static func key(_ name: String, _ tint: UIColor?, _ gap: UIColor) -> String { tint.map { "\(name) \(rgb($0)) \(rgb(gap))" } ?? name }

    /// Without `tint` the drawing keeps its own colours
    static func load(_ name: String, _ tint: UIColor?, _ gap: UIColor) -> LottieAnimation? {
        let key = key(name, tint, gap)
        if let hit = ready[key] { return hit }
        if texts[name] == nil { texts[name] = Bundle.main.url(forResource: name, withExtension: "json").flatMap { try? String(contentsOf: $0, encoding: .utf8) } }
        guard var text = texts[name] else { return nil }
        if let tint = tint { // both at once, otherwise a white tint would be replaced again
            text = text.replacingOccurrences(of: "[1.0,1.0,1.0,1]", with: "@gap")
                .replacingOccurrences(of: "[0.141,0.133,0.149,1]", with: rgb(tint)).replacingOccurrences(of: "@gap", with: rgb(gap))
        }
        guard let film = try? LottieAnimation.from(data: Data(text.utf8)) else { return nil }
        if ready.count > 150 { ready.removeAll() }
        ready[key] = film
        return film
    }

    static func react(_ id: String, _ who: String, _ emoji: String) { reacted["\(id) \(who) \(emoji)"] = Date() }
    /// Put a moment ago: only then it moves
    static func isFresh(_ id: String, _ who: String, _ emoji: String) -> Bool { reacted["\(id) \(who) \(emoji)"].map { $0.timeIntervalSinceNow > -2 } ?? false }
}

/// One vector icon. `system` stands in for it in pictures of a view.
struct MotionIcon: View {
    enum Play: Equatable {
        case turn(Bool)                      // two states; a quick second tap turns it back from where it is
        case once(Int)                       // plays each time the number grows
        case loop
        case status(DeliveryStatus)          // clock, tick, tick in a circle, filled circle
        case load(CGFloat?, done: Bool)      // an arrow, a ring that fills, a tick
    }
    let name: String
    let play: Play
    var tint: Color? = nil
    var size: CGFloat = 23
    var from: Bool? = nil // the state a turning icon first appears in
    var system = "circle"
    @Environment(\.gap) private var gap
    @Environment(\.snapshot) private var snapshot

    var body: some View {
        Group {
            if snapshot { Image(systemName: system).font(.system(size: size * 0.75, weight: .medium)).foregroundColor(tint ?? .ink) }
            else { Film(name: name, play: play, tint: tint, gap: gap, from: from).allowsHitTesting(false) }
        }
        .frame(width: size, height: size)
    }
}

private struct Film: UIViewRepresentable {
    let name: String
    let play: MotionIcon.Play
    let tint: Color?
    let gap: Color
    let from: Bool?

    final class Memory { var key = ""; var play: MotionIcon.Play? }
    func makeCoordinator() -> Memory { Memory() }

    func makeUIView(context: Context) -> UIView {
        let box = UIView()
        // Core Animation cannot say which frame it is at, and turning back needs that
        let film = LottieAnimationView(animation: nil, configuration: LottieConfiguration(renderingEngine: .mainThread))
        film.contentMode = .scaleAspectFit
        film.backgroundBehavior = .pauseAndRestore
        film.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        film.frame = box.bounds
        box.addSubview(film)
        return box
    }

    func updateUIView(_ box: UIView, context: Context) {
        guard let film = box.subviews.first as? LottieAnimationView else { return }
        let look = UITraitCollection(userInterfaceStyle: context.environment.colorScheme == .dark ? .dark : .light)
        let ink = tint.map { UIColor($0).resolvedColor(with: look) }, back = UIColor(gap).resolvedColor(with: look)
        let memory = context.coordinator, key = Motion.key(name, ink, back)
        let first = memory.play == nil, repainted = memory.key != key
        if repainted {
            let frame = film.currentFrame
            film.animation = Motion.load(name, ink, back)
            memory.key = key
            if !first { film.currentFrame = frame }
        }
        guard let end = film.animation.map({ $0.endFrame - 1 }), memory.play != play || repainted else { return }
        let old = memory.play
        memory.play = play
        run(film, old: old, end: end)
    }

    private func run(_ film: LottieAnimationView, old: MotionIcon.Play?, end: CGFloat) {
        let calm = Pref.isCalm
        func go(_ start: CGFloat, _ to: CGFloat) {
            if calm || start == to { film.stop(); film.currentFrame = to } else { film.play(fromFrame: start, toFrame: to, loopMode: .playOnce) }
        }
        let now = film.isAnimationPlaying ? film.realtimeAnimationFrame : film.currentFrame
        switch play {
        case .turn(let on):
            let start = old == nil ? ((from ?? on) ? end : 0) : now
            go(start, on ? end : 0)
        case .once(let turn):
            var before = 0
            if case .once(let was)? = old { before = was }
            if turn > before { go(0, end) } else if !film.isAnimationPlaying { film.currentFrame = end }
        case .loop:
            if calm { film.currentFrame = 0 } else { film.play(fromFrame: 0, toFrame: end, loopMode: .loop) }
        case .status(let status):
            let rest: CGFloat = status == .read ? 107 : status == .delivered ? 91 : status == .sent ? 75 : 0
            if status == .sending { if calm { film.currentFrame = 0 } else { film.play(fromFrame: 0, toFrame: 59, loopMode: .loop) } }
            else { go(old == nil ? rest : max(60, now), rest) }
        case .load(let part, let done):
            if done { go(old == nil ? 91 : 74, 91) } else if let part = part { film.stop(); film.currentFrame = 14 + 60 * min(1, max(0, part)) } else { go(old == nil ? 0 : now, 0) }
        }
    }
}

/// The round glass button with a moving icon in it
struct GlassMotion: View {
    let name: String
    let play: MotionIcon.Play
    var tint: Color? = nil
    var from: Bool? = nil
    var body: some View {
        MotionIcon(name: name, play: play, tint: tint ?? .ink, from: from).frame(width: 44, height: 44).contentShape(Circle()).glass(Circle(), tint: tint)
    }
}
