import SwiftUI

/// Only an admin gets `account_id` from the server, and every action here is checked there again.
struct AdminCard: View {
    @EnvironmentObject var mesh: MeshManager
    let profile: RemoteUserProfile
    let onBanned: () -> Void
    @State private var copied = false
    @State private var alias = ""
    @State private var busy = false
    @State private var error: String?
    @State private var confirming = false

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Видно только админу").font(.subheadline.weight(.semibold)).foregroundColor(.quiet).padding(.leading, 6)
            CardGroup {
                Button {
                    UIPasteboard.general.string = profile.account_id
                    copied = true
                } label: {
                    VStack(alignment: .leading, spacing: 2) {
                        Text(copied ? "Скопировано" : "Айди аккаунта").font(.footnote).foregroundColor(.quiet)
                        Text(profile.account_id ?? "").font(.system(size: 13, design: .monospaced)).foregroundColor(.ink).lineLimit(1).minimumScaleFactor(0.6)
                    }
                    .frame(maxWidth: .infinity, alignment: .leading).padding(.horizontal, 18).padding(.vertical, 10).contentShape(Rectangle())
                }
                ForEach(Badge.grantable) { badge in
                    Toggle(isOn: Binding(get: { profile.allBadges.contains(badge) }, set: { run("PUT", "/api/badges", ["username": profile.username, "badge": badge.rawValue, "on": $0]) })) {
                        HStack(spacing: 14) { BadgeView(badge: badge, size: 26); Text(badge.title).foregroundColor(.ink) }
                    }
                    .tint(Color.brandFill).padding(.horizontal, 18).frame(minHeight: 50)
                }
                HStack(spacing: 14) {
                    Image(systemName: "at").frame(width: 24).foregroundColor(.ink)
                    TextField("Выдать доп. юз", text: $alias).textInputAutocapitalization(.never).autocorrectionDisabled().foregroundColor(.ink)
                    if !alias.isEmpty { Button("Выдать") { run("PUT", "/api/aliases", ["username": profile.username, "alias": alias, "on": true]) { alias = "" } }.foregroundColor(.brand) }
                }
                .padding(.horizontal, 18).frame(minHeight: 50)
                ForEach(profile.extra_usernames ?? [], id: \.self) { name in
                    HStack {
                        Text("@\(name)").foregroundColor(.ink).padding(.leading, 38)
                        Spacer()
                        Button("Забрать") { run("PUT", "/api/aliases", ["username": profile.username, "alias": name, "on": false]) }.foregroundColor(.danger).frame(minHeight: 44)
                    }
                    .padding(.horizontal, 18)
                }
                if !profile.verified {
                    Button { confirming = true } label: { CardRow(title: "Заблокировать аккаунт", icon: "person.crop.circle.badge.xmark", color: .danger) }
                }
            }
            .disabled(busy)
            if let error = error { Text(error).font(.footnote).foregroundColor(.danger).padding(.horizontal, 18) }
        }
        .confirmationDialog("Заблокировать @\(profile.username)? Человек сразу вылетит из аккаунта на всех устройствах, его почта больше не подойдёт, а все его юзы станут свободны.", isPresented: $confirming, titleVisibility: .visible) {
            Button("Заблокировать аккаунт", role: .destructive) {
                run("PUT", "/api/bans", ["username": profile.username, "id": profile.account_id ?? ""], onBanned)
            }
        }
    }

    private func run(_ method: String, _ path: String, _ body: [String: Any], _ then: @escaping () -> Void = {}) {
        busy = true
        Task {
            let answer = await API.call(method, path, body)
            busy = false
            error = answer.error
            guard answer.ok else { return }
            then()
            mesh.withPeer(profile.username, refresh: true) { _ in }
        }
    }
}

struct BansView: View {
    @State private var list: [[String: Any]]?
    @State private var note: String?

    var body: some View {
        Page(title: "Блокировки") {
            if let list = list {
                if list.isEmpty { Text("Никто не заблокирован").foregroundColor(.quiet).padding(.horizontal, 6) } else {
                    CardGroup {
                        ForEach(list.indices, id: \.self) { i in
                            HStack {
                                Text("@\(list[i]["username"] as? String ?? "")").foregroundColor(.ink)
                                Spacer()
                                Button("Вернуть") {
                                    Task {
                                        let answer = await API.call("DELETE", "/api/bans", ["id": list[i]["id"] as? String ?? ""])
                                        note = answer.error ?? "Теперь это @\(answer.dict["username"] as? String ?? ""). Доп. юзы и старое имя, если их заняли, не вернутся"
                                        await load()
                                    }
                                }
                                .foregroundColor(.brand).frame(minHeight: 44)
                            }
                            .padding(.horizontal, 18).frame(minHeight: 52)
                        }
                    }
                }
            }
            if let note = note { Text(note).font(.footnote).foregroundColor(.quiet).padding(.horizontal, 18) }
        }
        .task { await load() }
    }

    private func load() async {
        let answer = await API.call("GET", "/api/bans")
        if let items = answer.json as? [[String: Any]] { list = items } else { note = answer.error }
    }
}
