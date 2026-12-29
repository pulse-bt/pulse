import AVFoundation
import Photos
import SwiftUI
import UIKit

// MARK: - Crumbling messages

/// Knows where the messages on the screen are, and turns a deleted one into dust of its own pixels.
@MainActor
final class Dust {
    static let shared = Dust()

    private struct Entry {
        weak var view: UIView?
        let picture: @MainActor () -> UIImage?
    }
    private var entries: [String: Entry] = [:]
    /// Circles that play right now: they crumble with the frame on the screen, not with the preview
    var players: [String: AVPlayer] = [:]

    func place(_ id: String, _ view: UIView, _ picture: @escaping @MainActor () -> UIImage?) {
        if entries.count > 300 { entries = entries.filter { $0.value.view != nil } }
        entries[id] = Entry(view: view, picture: picture)
    }

    /// In the window, or nil when the thing is not on the screen
    func frame(_ id: String) -> CGRect? {
        guard let view = entries[id]?.view, let window = view.window else { return nil }
        let rect = view.convert(view.bounds, to: window)
        return rect.intersects(window.bounds) && rect.width > 1 && rect.height > 1 ? rect : nil
    }

    func frameNow(_ id: String) -> UIImage? {
        guard let player = players[id], let asset = player.currentItem?.asset else { return nil }
        let images = AVAssetImageGenerator(asset: asset)
        images.appliesPreferredTrackTransform = true
        images.requestedTimeToleranceBefore = CMTime(value: 1, timescale: 10)
        images.requestedTimeToleranceAfter = CMTime(value: 1, timescale: 10)
        return (try? images.copyCGImage(at: player.currentTime(), actualTime: nil)).map { UIImage(cgImage: $0) }
    }

    /// Call before the message leaves the list, on the main thread
    @discardableResult
    nonisolated static func crumble(_ id: String) -> Bool { MainActor.assumeIsolated { shared.crumble(id) } }

    private func crumble(_ id: String) -> Bool {
        guard !Pref.isCalm, UIApplication.shared.applicationState == .active, let rect = frame(id), rect.height < 1200,
              let entry = entries[id], let window = entry.view?.window, let picture = entry.picture(),
              let dust = DustView(picture, at: rect) else { return false }
        entries[id] = nil
        window.addSubview(dust)
        dust.start()
        return true
    }
}

/// Reports where a view is, without drawing anything
struct Spot: UIViewRepresentable {
    let id: String
    var picture: @MainActor () -> UIImage? = { nil }
    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        view.isUserInteractionEnabled = false
        return view
    }
    func updateUIView(_ view: UIView, context: Context) { Dust.shared.place(id, view, picture) }
}

/// Moves 3 pt pieces of a picture. Works on raw pixels: thousands of layers would be too slow.
private final class DustView: UIView {
    private struct Piece { let x, y: Int; let dx, dy, wait: Float }
    private static let life: Float = 0.75
    private let scale = 2
    private let pad = 70 // points around the picture for the pieces to fly into
    private var pieces: [Piece] = []
    private var source: [UInt32] = []
    private var target: [UInt32] = []
    private let width: Int, height: Int, wide: Int, tall: Int
    private let side: Int
    private var link: CADisplayLink?
    private var began: CFTimeInterval = 0

    init?(_ picture: UIImage, at rect: CGRect) {
        width = Int(rect.width.rounded(.up)) * scale
        height = Int(rect.height.rounded(.up)) * scale
        wide = width + pad * 2 * scale
        tall = height + pad * 2 * scale
        side = 3 * scale
        super.init(frame: CGRect(x: rect.minX - CGFloat(pad), y: rect.minY - CGFloat(pad), width: CGFloat(wide / scale), height: CGFloat(tall / scale)))
        isUserInteractionEnabled = false
        accessibilityElementsHidden = true
        guard width > 0, height > 0, let image = picture.cgImage else { return nil }
        source = [UInt32](repeating: 0, count: width * height)
        target = [UInt32](repeating: 0, count: wide * tall)
        let drawn = source.withUnsafeMutableBytes { bytes -> Bool in
            guard let context = Self.context(bytes.baseAddress, width, height) else { return false }
            context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
            return true
        }
        guard drawn else { return nil }
        for y in stride(from: 0, to: height, by: side) {
            for x in stride(from: 0, to: width, by: side) where source[min(y + side / 2, height - 1) * width + min(x + side / 2, width - 1)] >> 24 > 8 {
                pieces.append(Piece(
                    x: x, y: y, dx: (Float.random(in: 0...1) - 0.15) * 80 * Float(scale), dy: (Float.random(in: 0...1) - 0.8) * 90 * Float(scale),
                    wait: Float(x) / Float(width) * 0.4 + Float.random(in: 0...0.08)
                ))
            }
        }
        draw(at: 0)
    }
    required init?(coder: NSCoder) { nil }

    private static func context(_ data: UnsafeMutableRawPointer?, _ width: Int, _ height: Int) -> CGContext? {
        CGContext(data: data, width: width, height: height, bitsPerComponent: 8, bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
                  bitmapInfo: CGImageAlphaInfo.premultipliedFirst.rawValue | CGBitmapInfo.byteOrder32Little.rawValue)
    }

    func start() {
        began = CACurrentMediaTime()
        link = CADisplayLink(target: self, selector: #selector(tick))
        link?.add(to: .main, forMode: .common)
    }

    @objc private func tick() {
        let time = Float(CACurrentMediaTime() - began)
        guard time < 1.25, window != nil else {
            link?.invalidate()
            link = nil
            removeFromSuperview()
            return
        }
        draw(at: time)
    }

    private func draw(at time: Float) {
        let (width, height, wide, tall, side, offset) = (width, height, wide, tall, side, pad * scale)
        source.withUnsafeBufferPointer { from in
            target.withUnsafeMutableBufferPointer { to in
                to.update(repeating: 0)
                for piece in pieces {
                    let q = max(0, time - piece.wait)
                    if q > Self.life { continue }
                    let u = q / Self.life
                    let size = max(1, Int(Float(side) * (1 - u * 0.6)))
                    let alpha = UInt32((1 - u * u) * 256)
                    let left = offset + piece.x + Int(piece.dx * q * (1 + q)), top = offset + piece.y + Int(piece.dy * q * (1 + q))
                    if left < 0 || top < 0 || left + size > wide || top + size > tall { continue }
                    for y in 0..<size {
                        let sy = piece.y + y * side / size
                        if sy >= height { break }
                        for x in 0..<size {
                            let sx = piece.x + x * side / size
                            if sx >= width { break }
                            let pixel = from[sy * width + sx]
                            if pixel == 0 { continue }
                            // Two channels at a time
                            let low = ((pixel & 0x00FF00FF) * alpha >> 8) & 0x00FF00FF
                            let high = ((pixel >> 8 & 0x00FF00FF) * alpha) & 0xFF00FF00
                            to[(top + y) * wide + left + x] = low | high
                        }
                    }
                }
            }
        }
        layer.contents = target.withUnsafeMutableBytes { Self.context($0.baseAddress, wide, tall)?.makeImage() }
    }
}

// MARK: - Arriving messages

/// A message sent just now flies up from the input field, an incoming one grows from its corner
struct Arrive: ViewModifier {
    let msg: ChatMessage
    @State private var here: Bool

    init(msg: ChatMessage) {
        self.msg = msg
        _here = State(initialValue: Pref.isCalm || Date().timeIntervalSince(msg.timestamp) > 0.8)
    }

    func body(content: Content) -> some View {
        content
            .scaleEffect(here ? 1 : 0.82, anchor: msg.isFromMe ? .bottomTrailing : .bottomLeading)
            .offset(y: here ? 0 : msg.isFromMe ? 70 : 18)
            .opacity(here ? 1 : 0)
            .onAppear { if !here { withAnimation(.soft(0.32)) { here = true } } }
    }
}

// MARK: - Drawn animations

/// Runs a drawing from 0 to 1, once or in a loop
struct Sprite: View {
    let seconds: Double
    var loops = false
    var rest: Double = 1 // what to show when animations are off
    let draw: (GraphicsContext, Double) -> Void
    @State private var began = Date()

    var body: some View {
        if Pref.isCalm {
            canvas(rest)
        } else {
            TimelineView(.animation) { time in
                let passed = time.date.timeIntervalSince(began) / seconds
                canvas(loops ? passed.truncatingRemainder(dividingBy: 1) : min(1, max(0, passed)))
            }
        }
    }
    private func canvas(_ t: Double) -> some View {
        Canvas { context, size in
            var context = context
            context.scaleBy(x: size.width / 100, y: size.height / 100)
            draw(context, t)
        }
        .accessibilityHidden(true)
    }
}

private func wave(_ x: Double) -> Double { sin(x * 2 * .pi) }
private func disc(_ x: Double, _ y: Double, _ rx: Double, _ ry: Double) -> Path { Path(ellipseIn: CGRect(x: x - rx, y: y - ry, width: rx * 2, height: ry * 2)) }

/// Eight drops around a heart, once
struct HeartBurst: View {
    private static let heart = SVGPath.parse("M50 74C22 56 24 30 38 30c8 0 12 8 12 8s4-8 12-8c14 0 16 26-12 44Z")
    private static let colors = [0xD8627F, 0xE9A23B, 0x7A58B5].map { Color(UIColor(hex: $0)) }

    var body: some View {
        Sprite(seconds: 0.64) { context, t in
            for k in 0..<8 {
                let angle = Double(k) * .pi / 4 + 0.3, far = 12 + 34 * t.squareRoot(), r = 5 * (1 - t)
                context.fill(disc(50 + cos(angle) * far, 50 + sin(angle) * far, r, r), with: .color(Self.colors[k % 3]))
            }
            let size = (t < 0.4 ? t * 2.4 : 1.1 * (1 - t) / 0.6) * 0.7
            var middle = context
            middle.translateBy(x: 50, y: 50)
            middle.scaleBy(x: max(0.001, size), y: max(0.001, size))
            middle.translateBy(x: -50, y: -50)
            middle.fill(Self.heart, with: .color(Self.colors[0]))
        }
        .frame(width: 120, height: 120).allowsHitTesting(false)
    }
}

/// Three drops bouncing one after another
struct TypingDrops: View {
    let tone: PersonTone
    var body: some View {
        Sprite(seconds: 0.9, loops: true, rest: 0.75) { context, t in
            for k in 0..<3 {
                let y = max(0, wave(t - Double(k) * 0.16))
                context.fill(disc(26 + Double(k) * 24, 54 - y * 16, 8 - y, 8 + y * 1.5), with: .color(tone.text))
            }
        }
        .frame(width: 46, height: 46).padding(.horizontal, 8)
        .background(Color.card, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        .accessibilityElement().accessibilityLabel("Печатает")
    }
}

/// The figure in an empty chat
struct Waving: View {
    private static let shape = SVGPath.parse("M50 20c22 0 32 14 32 34S70 88 50 88 18 74 18 54s10-34 32-34z")
    private static let ink = Color(UIColor(hex: 0x242226)), skin = Color(UIColor(hex: 0xE9A23B))

    var body: some View {
        Sprite(seconds: 1.5, loops: true, rest: 0) { context, t in
            let pen = StrokeStyle(lineWidth: 3.5, lineCap: .round)
            var all = context
            Self.turn(&all, wave(t) * 4, 50, 88)
            all.fill(Self.shape, with: .color(Self.skin))
            all.stroke(Self.shape, with: .color(.white), lineWidth: 4)
            all.stroke(SVGPath.parse(t > 0.42 && t < 0.52 ? "M36 50h8M56 50h8" : "M40 47v5M60 47v5"), with: .color(Self.ink), style: pen)
            all.stroke(SVGPath.parse("M40 63q10 10 20 0"), with: .color(Self.ink), style: pen)
            Self.turn(&all, wave(t * 2) * 22, 82, 56)
            all.stroke(SVGPath.parse("M80 56q9-10 7-22"), with: .color(Self.ink), style: StrokeStyle(lineWidth: 4, lineCap: .round))
            all.fill(disc(87, 32, 5, 5), with: .color(Self.skin))
            all.stroke(disc(87, 32, 5, 5), with: .color(Self.ink), lineWidth: 3)
        }
        .frame(width: 150, height: 150)
    }

    static func turn(_ context: inout GraphicsContext, _ degrees: Double, _ x: Double, _ y: Double) {
        context.translateBy(x: x, y: y)
        context.rotate(by: .degrees(degrees))
        context.translateBy(x: -x, y: -y)
    }
}

/// Plays once when a file has arrived
struct DoneMark: View {
    var body: some View {
        Sprite(seconds: 0.62) { context, t in
            let r = t < 0.5 ? 28 + 36 * t : 46 - 8 * (t - 0.5)
            context.fill(disc(50, 50, r, r), with: .color(Color(UIColor(hex: 0x2F7D50))))
            let part = max(0, (t - 0.25) / 0.75)
            if part > 0 {
                context.stroke(SVGPath.parse("M31 51l13 13 25-27").trimmedPath(from: 0, to: part), with: .color(.white), style: StrokeStyle(lineWidth: 8, lineCap: .round, lineJoin: .round))
            }
        }
    }
}

// MARK: - Links in texts

enum Links {
    private final class Box { let text: AttributedString; init(_ text: AttributedString) { self.text = text } }
    private static let cache = NSCache<NSString, Box>()
    private static let detector = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue)
    private static let tag = try? NSRegularExpression(pattern: "(?<![\\p{L}\\p{N}_#/&])#[\\p{L}\\p{N}_]{2,40}")
    private static let mention = try? NSRegularExpression(pattern: "(?<![A-Za-z0-9_@./])@([A-Za-z0-9_]{4,32})")

    /// Web addresses and @names become links, the signs of `Marks` become a look. Everything else stays exactly as written.
    static func text(_ source: String, open: Bool = false) -> AttributedString {
        let key = (open ? "1" : "0") + source as NSString
        if let hit = cache.object(forKey: key) { return hit.text }
        let (text, parts) = Marks.read(source, open: open)
        let result = NSMutableAttributedString(string: text)
        let all = NSRange(location: 0, length: (text as NSString).length)
        func mark(_ range: NSRange, _ url: URL) {
            result.addAttributes([.link: url, .underlineStyle: NSUnderlineStyle.single.rawValue], range: range)
        }
        detector?.enumerateMatches(in: text, range: all) { match, _, _ in
            guard let match = match, let url = match.url, ["http", "https", "mailto"].contains(url.scheme?.lowercased() ?? "") else { return }
            mark(match.range, url)
        }
        mention?.enumerateMatches(in: text, range: all) { match, _, _ in
            guard let match = match, result.attribute(.link, at: match.range.location, effectiveRange: nil) == nil,
                  let url = URL(string: "pulse-user:" + (text as NSString).substring(with: match.range(at: 1)).lowercased()) else { return }
            mark(match.range, url)
        }
        tag?.enumerateMatches(in: text, range: all) { match, _, _ in // the chat searches for it
            guard let match = match, result.attribute(.link, at: match.range.location, effectiveRange: nil) == nil,
                  let name = (text as NSString).substring(with: match.range).dropFirst().addingPercentEncoding(withAllowedCharacters: .alphanumerics),
                  let url = URL(string: "pulse-tag:" + name) else { return }
            mark(match.range, url)
        }
        var ready = AttributedString(result)
        for part in parts {
            guard let range = Range(part.range, in: ready) else { continue }
            switch part.kind {
            case .bold: ready[range].inlinePresentationIntent = .stronglyEmphasized
            case .italic: ready[range].inlinePresentationIntent = .emphasized
            case .struck: ready[range].inlinePresentationIntent = .strikethrough
            case .code: ready[range].inlinePresentationIntent = .code
            case .hidden: if !open { ready[range].link = URL(string: "pulse-hidden:") }
            }
        }
        cache.setObject(Box(ready), forKey: key)
        return ready
    }
}

/// **bold**, __italic__, ~~struck~~, `code`, ||hidden||. Older versions show the signs as they are
enum Marks {
    enum Kind: Int, CaseIterable {
        case bold, italic, struck, code, hidden
        var sign: String { ["**", "__", "~~", "`", "||"][rawValue] }
        var title: String { ["Жирным", "Курсивом", "Зачёркнутым", "Кодом", "Спойлером"][rawValue] }
        var icon: String { ["bold", "italic", "strikethrough", "chevron.left.forwardslash.chevron.right", "eye.slash"][rawValue] }
    }
    private static let rule = try? NSRegularExpression(pattern: "(?<![\\p{L}\\p{N}_/*~|`])(?:\\*\\*(\\S(?:.*?\\S)?)\\*\\*|__(\\S(?:.*?\\S)?)__|~~(\\S(?:.*?\\S)?)~~|`([^`]+)`|\\|\\|(\\S(?:.*?\\S)?)\\|\\|)(?![\\p{L}\\p{N}_])", options: .dotMatchesLineSeparators)

    static func read(_ text: String, open: Bool = false) -> (text: String, parts: [(range: NSRange, kind: Kind)]) {
        let source = text as NSString
        guard source.length <= 4_000, let hits = rule?.matches(in: text, range: NSRange(location: 0, length: source.length)), !hits.isEmpty else { return (text, []) }
        let out = NSMutableString()
        var parts: [(range: NSRange, kind: Kind)] = []
        var at = 0
        for hit in hits {
            guard let kind = Kind.allCases.first(where: { hit.range(at: $0.rawValue + 1).location != NSNotFound }) else { continue }
            out.append(source.substring(with: NSRange(location: at, length: hit.range.location - at)))
            var inside = source.substring(with: hit.range(at: kind.rawValue + 1))
            if kind == .hidden, !open { inside = String(inside.map { $0.isWhitespace ? $0 : "░" }) }
            parts.append((NSRange(location: out.length, length: (inside as NSString).length), kind))
            out.append(inside)
            at = hit.range.location + hit.range.length
        }
        out.append(source.substring(from: at))
        return (out as String, parts)
    }

    /// For lists and notifications, where hidden words stay hidden
    static func plain(_ text: String) -> String { read(text).text }

    static func put(_ text: String, _ kind: Kind) -> String {
        let clean = text.trimmingCharacters(in: .whitespacesAndNewlines)
        return clean.isEmpty ? clean : kind.sign + clean + kind.sign
    }
}

// MARK: - Saving to the phone

enum Gallery {
    static func save(_ image: UIImage, _ done: @escaping (String) -> Void) { write({ PHAssetChangeRequest.creationRequestForAsset(from: image) }, done) }
    static func save(movie: URL, _ done: @escaping (String) -> Void) { write({ PHAssetChangeRequest.creationRequestForAssetFromVideo(atFileURL: movie) }, done) }

    private static func write(_ change: @escaping () -> Void, _ done: @escaping (String) -> Void) {
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else {
                return DispatchQueue.main.async { done("Разреши Pulse сохранять в Фото в настройках iPhone") }
            }
            PHPhotoLibrary.shared().performChanges(change) { ok, _ in DispatchQueue.main.async { done(ok ? "Сохранено в Фото" : "Не удалось сохранить") } }
        }
    }
}

/// The system window "where to save"
struct ExportPicker: UIViewControllerRepresentable {
    let url: URL
    func makeUIViewController(context: Context) -> UIDocumentPickerViewController { UIDocumentPickerViewController(forExporting: [url], asCopy: true) }
    func updateUIViewController(_ controller: UIDocumentPickerViewController, context: Context) {}
}

struct FileSheet: View {
    @Environment(\.dismiss) private var dismiss
    let msg: ChatMessage
    let onSave: () -> Void
    let onOpen: () -> Void

    var body: some View {
        VStack(spacing: 18) {
            VStack(spacing: 4) {
                Text(msg.file?.safeName ?? "Файл").font(.headline).foregroundColor(.ink).lineLimit(2).truncationMode(.middle).multilineTextAlignment(.center)
                Text(msg.file?.sizeText ?? "").font(.subheadline).foregroundColor(.quiet)
            }
            .padding(.top, 26)
            CardGroup {
                Button { dismiss(); onSave() } label: { CardRow(title: "Сохранить на телефон", icon: "square.and.arrow.down") }
                Button { dismiss(); onOpen() } label: { CardRow(title: "Открыть", icon: "eye") }
                if let url = msg.localFile { ShareLink(item: url) { CardRow(title: "Поделиться", icon: "square.and.arrow.up") } }
            }
            Spacer(minLength: 0)
        }
        .buttonStyle(.plain).padding(.horizontal, 18).background(Color.paper.ignoresSafeArea()).presentationDetents([.height(300)])
    }
}
