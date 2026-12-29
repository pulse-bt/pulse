import PhotosUI
import SwiftUI

/// The background of a chat. `color` empty: the colour of the person. `photo` is a file name. Same values as Android.
struct Wall: Equatable {
    var kind = "tone", color = "", dim = 20, photo = ""
    static let kinds = [("tone", "Цвет"), ("clean", "Чистый"), ("dots", "Точки"), ("waves", "Волны"), ("checks", "Клетка"), ("faces", "Рожицы"), ("photo", "Своё фото")]

    init() {}
    init?(_ text: String) {
        let parts = text.split(separator: "|", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 4 else { return nil }
        kind = parts[0]; color = parts[1]; dim = min(70, max(0, Int(parts[2]) ?? 20)); photo = parts[3]
    }
    var text: String { "\(kind)|\(color)|\(dim)|\(photo)" }
}

/// Kept only on this phone. The person on the other side does not see it.
final class Walls: ObservableObject {
    /// Of the account on the screen
    static var shared: Walls { of(Slot.current) }
    private static var every: [String: Walls] = [:]
    static func of(_ slot: String) -> Walls {
        if let old = every[slot] { return old }
        let new = Walls(slot)
        every[slot] = new
        return new
    }
    private static let key = "pulse_walls"
    private let slot: String
    private var store: UserDefaults { Slot.defaults(slot) }
    @Published private var all: [String: String]
    private init(_ slot: String) {
        self.slot = slot
        all = Slot.defaults(slot).dictionary(forKey: Walls.key) as? [String: String] ?? [:]
    }
    private var pictures: [String: UIImage] = [:]

    private var folder: URL {
        let url = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent(slot.isEmpty ? "walls" : "walls_\(slot)", isDirectory: true)
        try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        return url
    }

    /// `chat` nil: the background of all chats without one of their own
    func own(_ chat: String?) -> Wall? { all[chat ?? "*"].flatMap(Wall.init) }
    func of(_ chat: String?) -> Wall { own(chat) ?? own(nil) ?? Wall() }

    func set(_ wall: Wall?, _ chat: String?) {
        all[chat ?? "*"] = wall?.text
        store.set(all, forKey: Self.key)
        // Photos nobody uses any more
        let used = Set(all.values.compactMap { Wall($0)?.photo })
        for file in (try? FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)) ?? [] where !used.contains(file.lastPathComponent) {
            pictures[file.lastPathComponent] = nil
            try? FileManager.default.removeItem(at: file)
        }
    }

    func picture(_ name: String) -> UIImage? {
        if let hit = pictures[name] { return hit }
        guard !name.isEmpty, let image = UIImage(contentsOfFile: folder.appendingPathComponent(name).path) else { return nil }
        pictures[name] = image
        return image
    }

    func keep(_ data: Data) -> String? {
        guard let image = UIImage(data: data) else { return nil }
        let scale = min(1, 1600 / max(image.size.width, image.size.height))
        let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        let small = UIGraphicsImageRenderer(size: size, format: format).image { _ in image.draw(in: CGRect(origin: .zero, size: size)) }
        let name = UUID().uuidString + ".jpg"
        guard let jpeg = small.jpegData(compressionQuality: 0.8), (try? jpeg.write(to: folder.appendingPathComponent(name), options: .completeFileProtectionUntilFirstUserAuthentication)) != nil else { return nil }
        return name
    }

    func erase() {
        all = [:]
        pictures = [:]
        store.removeObject(forKey: Self.key)
        try? FileManager.default.removeItem(at: folder)
    }

    /// A person took another name
    func move(_ old: String, _ new: String) {
        guard let wall = own(old) else { return }
        if own(new) == nil { set(wall, new) }
        set(nil, old)
    }
}

struct WallView: View {
    let wall: Wall
    let tone: PersonTone
    @ObservedObject private var walls = Walls.shared
    @Environment(\.colorScheme) private var scheme

    private var color: Color { wall.color.isEmpty ? tone.fill : PersonTone(username: "", custom: wall.color).fill }

    var body: some View {
        ZStack {
            Color.paper
            if wall.kind == "photo" {
                if let image = walls.picture(wall.photo) { Color.clear.overlay { Image(uiImage: image).resizable().scaledToFill() }.clipped() }
                Color.paper.opacity(Double(wall.dim) / 100)
            } else if wall.kind != "clean" {
                color.opacity(wall.kind == "tone" && wall.color.isEmpty ? 0.05 : 0.09)
                Canvas { context, size in Self.pattern(wall.kind, &context, size, color.opacity(scheme == .dark ? 0.22 : 0.15), faint: color.opacity(scheme == .dark ? 0.11 : 0.075)) }
            }
        }
        .accessibilityHidden(true)
    }

    private static func pattern(_ kind: String, _ context: inout GraphicsContext, _ size: CGSize, _ color: Color, faint: Color) {
        let line = StrokeStyle(lineWidth: 1.6, lineCap: .round)
        func cells(_ step: CGFloat, _ draw: (Int, Int) -> Void) {
            for row in 0...Int(size.height / step) + 1 { for col in 0...Int(size.width / step) + 1 { draw(row, col) } }
        }
        switch kind {
        case "dots":
            cells(26) { row, col in
                let x = CGFloat(col) * 26 + (row % 2 == 0 ? 6.5 : 19.5), y = CGFloat(row) * 26 + 13
                context.fill(Path(ellipseIn: CGRect(x: x - 2.2, y: y - 2.2, width: 4.4, height: 4.4)), with: .color(color))
            }
        case "waves":
            let step: CGFloat = 30
            for row in 0...Int(size.height / step) + 1 {
                let y = CGFloat(row) * step
                var path = Path(), x = -step
                path.move(to: CGPoint(x: x, y: y))
                while x < size.width + step {
                    path.addQuadCurve(to: CGPoint(x: x + step, y: y), control: CGPoint(x: x + step / 2, y: y - step / 2))
                    path.addQuadCurve(to: CGPoint(x: x + step * 2, y: y), control: CGPoint(x: x + step * 1.5, y: y + step / 2))
                    x += step * 2
                }
                context.stroke(path, with: .color(color), style: line)
            }
        case "checks":
            cells(34) { row, col in
                if (row + col) % 2 == 0 { context.fill(Path(CGRect(x: CGFloat(col) * 34, y: CGFloat(row) * 34, width: 34, height: 34)), with: .color(faint)) }
            }
        case "faces": // the outline of the Pulse stickers
            let step: CGFloat = 78, r: CGFloat = 17, eye: CGFloat = 5.4
            cells(step) { row, col in
                var one = context
                one.translateBy(x: CGFloat(col) * step + (row % 2 == 0 ? step * 0.2 : step * 0.7), y: CGFloat(row) * step + step * 0.4)
                one.rotate(by: .degrees(Double((row * 5 + col * 3) % 7 - 3) * 6))
                one.stroke(Path(roundedRect: CGRect(x: -r, y: -r, width: r * 2, height: r * 2), cornerRadius: r * 0.85, style: .continuous), with: .color(color), style: line)
                for side in [-1, 1] as [CGFloat] {
                    if (row + col) % 3 == 0 {
                        var shut = Path()
                        shut.move(to: CGPoint(x: side * eye * 0.6, y: -eye / 2)); shut.addLine(to: CGPoint(x: side * eye * 1.6, y: -eye / 2))
                        one.stroke(shut, with: .color(color), style: line)
                    } else {
                        one.fill(Path(ellipseIn: CGRect(x: side * eye - 1.6, y: -eye / 2 - 1.6, width: 3.2, height: 3.2)), with: .color(color))
                    }
                }
                var smile = Path()
                smile.addArc(center: CGPoint(x: 0, y: eye * 0.6), radius: eye, startAngle: .degrees(20), endAngle: .degrees(160), clockwise: false)
                one.stroke(smile, with: .color(color), style: line)
            }
        default: break
        }
    }
}

struct WallSheet: View {
    let chat: String?
    let tone: PersonTone
    @ObservedObject private var walls = Walls.shared
    @Environment(\.dismiss) private var dismiss
    @State private var picking = false
    @State private var picked: PhotosPickerItem?
    @State private var failed = false

    private var wall: Wall { walls.of(chat) }
    private func put(_ edit: (inout Wall) -> Void) { var next = wall; edit(&next); walls.set(next, chat) }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(chat == nil ? "Фон всех чатов" : "Фон этого чата").font(.title2.weight(.semibold)).foregroundColor(.ink)
                    Text("Виден только тебе").font(.footnote).foregroundColor(.quiet)
                }
                .padding(.top, 28)
                LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 10), count: 3), spacing: 12) {
                    ForEach(Wall.kinds, id: \.0) { kind, name in tile(kind, name) }
                }
                if wall.kind == "photo" {
                    Text("Приглушить фото").foregroundColor(.ink)
                    Slider(value: Binding(get: { Double(wall.dim) }, set: { value in put { $0.dim = Int(value) } }), in: 0...70).tint(.brandFill)
                } else if wall.kind != "clean" {
                    Text("Цвет").foregroundColor(.ink)
                    LazyVGrid(columns: Array(repeating: GridItem(.flexible()), count: 4), spacing: 10) {
                        ForEach(PersonTone.palette, id: \.self) { hex in
                            let on = wall.color == PersonTone.string(hex)
                            Button { put { $0.color = PersonTone.string(hex) } } label: {
                                Circle().fill(Color(UIColor(hex: hex))).frame(width: 40, height: 40).padding(4)
                                    .overlay { if on { Circle().stroke(Color(UIColor(hex: hex)), lineWidth: 2) } }
                            }
                            .accessibilityLabel("Цвет \((PersonTone.palette.firstIndex(of: hex) ?? 0) + 1)").accessibilityAddTraits(on ? .isSelected : [])
                        }
                    }
                    if !wall.color.isEmpty { WideButton(title: "Цвет собеседника", soft: true) { put { $0.color = "" } } }
                }
                if walls.own(chat) != nil { WideButton(title: chat == nil ? "Вернуть обычный" : "Как в остальных чатах", soft: true) { walls.set(nil, chat) } }
                WideButton(title: "Готово") { dismiss() }
            }
            .buttonStyle(.plain).padding(.horizontal, 20).padding(.bottom, 30)
        }
        .background(Color.paper.ignoresSafeArea())
        .photosPicker(isPresented: $picking, selection: $picked, matching: .images)
        .onChange(of: picked) { item in
            guard let item = item else { return }
            picked = nil
            Task { @MainActor in
                if let data = try? await item.loadTransferable(type: Data.self), let name = walls.keep(data) { put { $0.kind = "photo"; $0.photo = name } } else { failed = true }
            }
        }
        .alert("Не удалось открыть фото", isPresented: $failed) { Button("Понятно") {} }
    }

    private func tile(_ kind: String, _ name: String) -> some View {
        let on = wall.kind == kind, shape = RoundedRectangle(cornerRadius: 20, style: .continuous)
        var sample = wall
        sample.kind = kind
        return Button { if kind == "photo" { picking = true } else { put { $0.kind = kind } } } label: {
            VStack(spacing: 6) {
                ZStack {
                    if kind == "photo" && !on {
                        Color.card
                        Image(systemName: "photo").foregroundColor(.quiet)
                    } else {
                        WallView(wall: sample, tone: tone)
                        VStack(spacing: 6) {
                            Capsule().fill(Color.card).frame(width: 52, height: 20).frame(maxWidth: .infinity, alignment: .leading)
                            Capsule().fill(tone.fill).frame(width: 44, height: 20).frame(maxWidth: .infinity, alignment: .trailing)
                        }
                        .padding(10)
                    }
                }
                .frame(height: 116).clipShape(shape).overlay { shape.stroke(on ? Color.brand : Color.ink.opacity(0.12), lineWidth: on ? 2 : 0.5) }
                Text(name).font(.footnote).foregroundColor(on ? .brand : .ink)
            }
            .contentShape(Rectangle())
        }
        .accessibilityAddTraits(on ? .isSelected : [])
    }
}
