import SwiftUI

/// Badges confirmed by the server. "owner" follows admin access given on the server itself and cannot be granted here.
enum Badge: String, CaseIterable, Identifiable {
    case owner, real, beta, first, help
    var id: String { rawValue }
    static let grantable: [Badge] = [.real, .beta, .first, .help]

    var title: String {
        switch self {
        case .owner: return "Создатель"
        case .real: return "Проверенный"
        case .beta: return "Бета-тестер"
        case .first: return "Один из первых"
        case .help: return "Помощник"
        }
    }

    var about: String {
        switch self {
        case .owner: return "Человек, который сделал Pulse. Такой бейджик один."
        case .real: return "Pulse подтвердил, что это действительно тот человек, чьё имя стоит в профиле."
        case .beta: return "Ставит версии раньше всех и находит ошибки до того, как их увидят остальные."
        case .first: return "Пришёл в Pulse, когда здесь ещё почти никого не было."
        case .help: return "Помогает другим разобраться с Pulse и отвечает на вопросы."
        }
    }

    var color: Color {
        switch self {
        case .owner: return Color(UIColor(hex: 0x5A66B0))
        case .real: return Color(UIColor(hex: 0x2F739A))
        case .beta: return Color(UIColor(hex: 0xA85B2C))
        case .first: return Color(UIColor(hex: 0x856517))
        case .help: return Color(UIColor(hex: 0x3F7D5E))
        }
    }

    fileprivate static func seal(_ petals: Int, _ radius: Double, _ depth: Double) -> Path {
        Path { path in
            let steps = petals * 12
            for i in 0...steps {
                let a = Double(i) / Double(steps) * 2 * .pi - .pi / 2
                let r = radius + depth * cos(a * Double(petals) + .pi / 2 * Double(petals))
                let point = CGPoint(x: 32 + r * cos(a), y: 32 + r * sin(a))
                if i == 0 { path.move(to: point) } else { path.addLine(to: point) }
            }
            path.closeSubpath()
        }
    }
}

struct BadgeView: View {
    let badge: Badge
    var size: CGFloat = 18

    var body: some View {
        Canvas { context, bounds in
            context.scaleBy(x: bounds.width / 64, y: bounds.height / 64)
            let color = GraphicsContext.Shading.color(badge.color), white = GraphicsContext.Shading.color(.white)
            func style(_ width: CGFloat) -> StrokeStyle { StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round) }
            func draw(_ text: String, _ width: CGFloat = 5) { context.stroke(SVGPath.parse(text), with: white, style: style(width)) }
            switch badge {
            case .owner:
                context.fill(SVGPath.parse("M32 58C14 45 5 35 5 22.5 5 13 12 6 20.5 6 25.5 6 29.5 8.5 32 12.5 34.5 8.5 38.5 6 43.5 6 52 6 59 13 59 22.5 59 35 50 45 32 58Z"), with: color)
                draw("M14 29h9l5-10 7 20 5-10h10")
            case .real:
                context.fill(Badge.seal(8, 26, 3), with: color)
                draw("M21 33l8 8 15-17")
            case .beta:
                let body = SVGPath.parse("M32 8L53 20v24L32 56 11 44V20Z")
                context.fill(body, with: color)
                context.stroke(body, with: color, style: style(8))
                draw("M27 17h10M29 17v11L20 43q-1.5 4 3 4h18q4.5 0 3-4L35 28V17")
                context.fill(SVGPath.parse("M26 37h12l4 7H22Z"), with: white)
            case .first:
                context.fill(Badge.seal(12, 25, 4), with: color)
                context.fill(SVGPath.parse("M19 38c0-7.2 5.8-13 13-13s13 5.8 13 13Z"), with: white)
                draw("M15 44h34M32 15v4M17 21l3 3M47 21l-3 3", 4)
            case .help:
                context.fill(Path(roundedRect: CGRect(x: 5, y: 5, width: 54, height: 54), cornerRadius: 19), with: color)
                context.stroke(Path(ellipseIn: CGRect(x: 17, y: 17, width: 30, height: 30)), with: white, lineWidth: 9)
                context.stroke(SVGPath.parse("M19 19l7 7M45 19l-7 7M19 45l7-7M45 45l-7-7"), with: color, lineWidth: 5)
            }
        }
        .frame(width: size, height: size)
        .accessibilityElement()
        .accessibilityLabel(badge.title)
    }
}

extension RemoteUserProfile {
    /// Next to the name
    var shownBadge: Badge? { badge.flatMap(Badge.init) }
    var allBadges: [Badge] { (badges ?? []).compactMap(Badge.init) }
}

struct BadgeCard: View {
    @Environment(\.dismiss) private var dismiss
    let badge: Badge

    var body: some View {
        VStack(spacing: 12) {
            BadgeView(badge: badge, size: 112).padding(.top, 34)
            Text(badge.title).font(.title2.weight(.semibold)).foregroundColor(.ink)
            Text(badge.about).foregroundColor(.quiet).multilineTextAlignment(.center)
            Label("Настоящий, подтвердил сервер Pulse", systemImage: "checkmark").font(.footnote.weight(.medium)).foregroundColor(.online)
                .padding(.horizontal, 16).frame(minHeight: 40).background(Color.online.opacity(0.13), in: Capsule())
            WideButton(title: "Закрыть", soft: true) { dismiss() }.padding(.top, 6)
        }
        .padding(.horizontal, 22).frame(maxHeight: .infinity, alignment: .top)
        .background(Color.paper.ignoresSafeArea())
        .presentationDetents([.height(400)])
        .presentationDragIndicator(.visible)
    }
}

struct WideButton: View {
    let title: String
    var soft = false
    var danger = false
    var busy = false
    let run: () -> Void

    var body: some View {
        Button(action: run) {
            Group { if busy { ProgressView().tint(soft ? .brand : .white) } else { Text(title).font(.headline) } }
                .foregroundColor(danger && soft ? .danger : soft ? .brand : .white).frame(maxWidth: .infinity).frame(minHeight: 54)
                .background(soft ? Color.card : danger ? Color(UIColor(hex: 0xB3382F)) : Color.brandFill, in: RoundedRectangle(cornerRadius: 20, style: .continuous))
        }
        .buttonStyle(.plain).disabled(busy)
    }
}
