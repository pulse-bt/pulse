import CoreImage
import ImageIO
import PhotosUI
import SwiftUI
import Vision

/// Stickers people make themselves: a small PNG with a transparent ground. Shared with Android (StickerMaker.kt).
enum StickerArt {
    enum Shape: String, CaseIterable {
        case drop = "Капля", circle = "Круг", square = "Квадрат", whole = "Целиком"
    }
    static let side: CGFloat = 320
    static let limit = 600_000

    /// The other side makes the picture, so nothing about it is trusted
    static func isSafe(_ data: Data) -> Bool {
        guard (1...limit).contains(data.count), let source = CGImageSourceCreateWithData(data as CFData, nil),
              let info = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let w = info[kCGImagePropertyPixelWidth] as? Int, let h = info[kCGImagePropertyPixelHeight] as? Int else { return false }
        return (1...1024).contains(w) && (1...1024).contains(h)
    }

    /// Upright and not bigger than needed
    static func load(_ data: Data) -> UIImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                  kCGImageSourceCreateThumbnailFromImageAlways: true, kCGImageSourceCreateThumbnailWithTransform: true, kCGImageSourceThumbnailMaxPixelSize: 1024
              ] as [CFString: Any] as CFDictionary) else { return nil }
        return UIImage(cgImage: image)
    }

    private static func size(_ picture: UIImage, _ shape: Shape, _ zoom: CGFloat) -> CGSize {
        let wide = 1 / max(1, picture.size.width), high = 1 / max(1, picture.size.height)
        let by = zoom * (shape == .whole ? min(wide, high) : max(wide, high))
        return CGSize(width: picture.size.width * by, height: picture.size.height * by)
    }

    /// How far the picture may move, in parts of the side: inside a shape there is never an empty edge
    static func settle(_ at: CGSize, _ picture: UIImage, _ shape: Shape, _ zoom: CGFloat) -> CGSize {
        let full = size(picture, shape, zoom)
        let reach = shape == .whole ? CGSize(width: 0.5, height: 0.5) : CGSize(width: max(0, (full.width - 1) / 2), height: max(0, (full.height - 1) / 2))
        return CGSize(width: min(reach.width, max(-reach.width, at.width)), height: min(reach.height, max(-reach.height, at.height)))
    }

    static func draw(_ picture: UIImage, _ shape: Shape, zoom: CGFloat, at: CGSize) -> UIImage {
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = false
        return UIGraphicsImageRenderer(size: CGSize(width: side, height: side), format: format).image { context in
            let full = size(picture, shape, zoom), unit = side / 100
            let place = CGRect(x: (0.5 + at.width - full.width / 2) * side, y: (0.5 + at.height - full.height / 2) * side, width: full.width * side, height: full.height * side)
            let edge: UIBezierPath
            switch shape {
            case .whole: return picture.draw(in: place)
            case .circle: edge = UIBezierPath(ovalIn: CGRect(x: 4 * unit, y: 4 * unit, width: 92 * unit, height: 92 * unit))
            case .square: edge = UIBezierPath(roundedRect: CGRect(x: 5 * unit, y: 5 * unit, width: 90 * unit, height: 90 * unit), cornerRadius: 20 * unit)
            case .drop:
                edge = UIBezierPath(cgPath: SVGPath.parse(Sticker.shape).cgPath)
                edge.apply(CGAffineTransform(translationX: -50, y: -52).concatenating(CGAffineTransform(scaleX: 1.2 * unit, y: 1.2 * unit)).concatenating(CGAffineTransform(translationX: side / 2, y: side / 2)))
            }
            context.cgContext.saveGState()
            edge.addClip()
            picture.draw(in: place)
            context.cgContext.restoreGState()
            UIColor.white.setStroke()
            edge.lineWidth = 4 * unit
            edge.stroke()
        }
    }

    /// The person or thing in front, without the background. All of it happens on the phone
    @available(iOS 17.0, *)
    static func cutOut(_ picture: UIImage) async -> UIImage? {
        guard let image = picture.cgImage else { return nil }
        return await Task.detached(priority: .userInitiated) {
            let handler = VNImageRequestHandler(cgImage: image), request = VNGenerateForegroundInstanceMaskRequest()
            guard (try? handler.perform([request])) != nil, let found = request.results?.first, !found.allInstances.isEmpty,
                  let pixels = try? found.generateMaskedImage(ofInstances: found.allInstances, from: handler, croppedToInstancesExtent: true) else { return nil }
            let cut = CIImage(cvPixelBuffer: pixels)
            return CIContext().createCGImage(cut, from: cut.extent).map { UIImage(cgImage: $0) }
        }.value
    }
}

struct StickerMaker: View {
    @EnvironmentObject var mesh: MeshManager
    @Environment(\.dismiss) private var dismiss
    @State var picture: UIImage?
    @State private var item: PhotosPickerItem?
    @State private var shape = StickerArt.Shape.drop
    @State private var zoom: CGFloat = 1
    @State private var at = CGSize.zero
    @State private var pull = CGSize.zero
    @State private var pinch: CGFloat = 1
    @State private var cutting = false
    @State private var problem = ""
    private let side: CGFloat = 260

    private var nowZoom: CGFloat { min(5, max(1, zoom * pinch)) }
    private func place(_ picture: UIImage) -> CGSize {
        StickerArt.settle(CGSize(width: at.width + pull.width / side, height: at.height + pull.height / side), picture, shape, nowZoom)
    }

    var body: some View {
        NavigationStack {
            ScrollView {
                VStack(spacing: 18) {
                    if let picture = picture {
                        Image(uiImage: StickerArt.draw(picture, shape, zoom: nowZoom, at: place(picture))).resizable().frame(width: side, height: side)
                            .contentShape(Rectangle())
                            .gesture(
                                DragGesture().onChanged { pull = $0.translation }.onEnded { _ in at = place(picture); pull = .zero }
                                    .simultaneously(with: MagnificationGesture().onChanged { pinch = $0 }.onEnded { _ in zoom = nowZoom; pinch = 1; at = place(picture) })
                            )
                            .accessibilityLabel("Стикер. Двигай и увеличивай пальцами")
                        Text("Двигай и увеличивай пальцами").font(.subheadline).foregroundColor(.quiet)
                        Picker("Форма", selection: $shape) { ForEach(StickerArt.Shape.allCases, id: \.self) { Text($0.rawValue).tag($0) } }
                            .pickerStyle(.segmented)
                        if #available(iOS 17.0, *) { WideButton(title: "Вырезать фон", soft: true, busy: cutting) { cut(picture) } }
                        if !problem.isEmpty { Text(problem).font(.footnote).foregroundColor(.quiet) }
                    }
                    PhotosPicker(selection: $item, matching: .images) {
                        Label(picture == nil ? "Выбрать фото" : "Другое фото", systemImage: "photo").foregroundColor(.brand)
                            .frame(maxWidth: .infinity, minHeight: picture == nil ? 180 : 48)
                            .background(picture == nil ? Color.card : .clear, in: RoundedRectangle(cornerRadius: 24, style: .continuous))
                    }
                }
                .padding(18)
            }
            .background(Color.paper.ignoresSafeArea()).navigationTitle("Новый стикер").navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Отмена") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Добавить") {
                        if let picture = picture, let png = StickerArt.draw(picture, shape, zoom: nowZoom, at: place(picture)).pngData() { mesh.addSticker(png) }
                        dismiss()
                    }
                    .disabled(picture == nil || cutting)
                }
            }
            .onChange(of: shape) { _ in if let picture = picture { at = place(picture) } }
            .onChange(of: item) { item in
                guard let item = item else { return }
                Task { @MainActor in
                    let data = try? await item.loadTransferable(type: Data.self)
                    if let new = data.flatMap(StickerArt.load) { show(new) } else { problem = "Не удалось открыть фото" }
                }
            }
        }
    }

    private func show(_ new: UIImage) {
        picture = new
        zoom = 1
        at = .zero
        problem = ""
    }

    @available(iOS 17.0, *)
    private func cut(_ from: UIImage) {
        cutting = true
        Task { @MainActor in
            if let new = await StickerArt.cutOut(from) { show(new); shape = .whole } else { problem = "Не нашли, что вырезать. Попробуй другое фото" }
            cutting = false
        }
    }
}

struct OwnSticker: View {
    let data: Data?
    var body: some View {
        Group {
            if let image = data.flatMap(AvatarCache.image) { Image(uiImage: image).resizable().scaledToFit() } else { Text("Стикер").foregroundColor(.quiet) }
        }
        .accessibilityLabel("Свой стикер")
    }
}

extension MeshManager {
    var stickerFolder: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("stickers_\(myUsername.lowercased())", isDirectory: true)
    }

    func loadStickers() {
        let files = myUsername.isEmpty ? [] : (try? FileManager.default.contentsOfDirectory(at: stickerFolder, includingPropertiesForKeys: [.creationDateKey])) ?? []
        func made(_ file: URL) -> Date { (try? file.resourceValues(forKeys: [.creationDateKey]).creationDate) ?? .distantPast }
        ownStickers = files.map { ($0, made($0)) }.sorted { $0.1 > $1.1 }.map(\.0)
    }

    func addSticker(_ png: Data) {
        let file = stickerFolder.appendingPathComponent(UUID().uuidString + ".png")
        do {
            try FileManager.default.createDirectory(at: stickerFolder, withIntermediateDirectories: true)
            try png.write(to: file, options: .atomic)
            ownStickers.insert(file, at: 0)
        } catch { notice = "На телефоне не хватает места" }
    }

    func removeSticker(_ file: URL) {
        ownStickers.removeAll { $0 == file }
        try? FileManager.default.removeItem(at: file)
    }

    func sendSticker(_ file: URL, in chatId: String, ttl: TTLOption, replyTo: ChatMessage?) {
        guard let data = try? Data(contentsOf: file) else { return notice = "Стикер не открывается" }
        var msg = onlineMessage(chatId, text: "Стикер", image: data, ttl: ttl)
        msg.kind = "sticker"
        msg.replyToId = replyTo?.id
        msg.replyText = replyTo.map { String(Marks.plain($0.text).prefix(120)) }
        appendMessage(msg)
        transmit(msg)
    }
}
