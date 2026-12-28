import SwiftUI

struct AuthView: View {
    @EnvironmentObject var auth: AuthManager
    @EnvironmentObject var mesh: MeshManager
    @State private var registering = false
    @State private var codeStep = false
    @State private var resetting = false
    @State private var done = ""
    @State private var email = ""
    @State private var password = ""
    @State private var code = ""
    @State private var username = ""
    @State private var name = ""

    private var cleanEmail: String { email.trimmingCharacters(in: .whitespaces).lowercased() }
    private var cleanUser: String { OnlineRelayManager.clean(username) }
    private var ready: Bool {
        if codeStep { return code.count == 6 && (!resetting || password.count >= 6) }
        if resetting { return cleanEmail.contains("@") }
        return cleanEmail.contains("@") && password.count >= 6
            && (!registering || cleanUser.range(of: "^[a-z0-9_]{4,24}$", options: .regularExpression) != nil)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(codeStep ? "Код из письма" : resetting ? "Новый пароль" : registering ? "Новый аккаунт" : "С возвращением")
                    .font(.largeTitle.weight(.semibold)).foregroundColor(.ink)
                Text(codeStep ? (resetting ? "Если такой аккаунт есть, 6 цифр уже на \(cleanEmail)" : "Отправили 6 цифр на \(cleanEmail)") : resetting ? "Пришлём код на почту аккаунта. Все устройства выйдут, а старая копия чатов на сервере перестанет открываться" : registering ? "Почта нужна только для входа, другие её не видят" : "Войди, чтобы продолжить переписку")
                    .foregroundColor(.quiet).padding(.bottom, 10)

                if codeStep {
                    TextField("000000", text: Binding(get: { code }, set: { code = String($0.filter(\.isNumber).prefix(6)) }))
                        .font(.system(size: 30, weight: .semibold, design: .monospaced)).multilineTextAlignment(.center)
                        .keyboardType(.numberPad).textContentType(.oneTimeCode).modifier(FieldStyle())
                    if resetting { SecureField("Новый пароль, от 6 символов", text: $password).textContentType(.newPassword).modifier(FieldStyle()) }
                } else {
                    TextField("Почта", text: $email).keyboardType(.emailAddress).textContentType(.username)
                        .textInputAutocapitalization(.never).autocorrectionDisabled().modifier(FieldStyle())
                    if !resetting { SecureField("Пароль, от 6 символов", text: $password).textContentType(registering ? .newPassword : .password).modifier(FieldStyle()) }
                    if registering {
                        TextField("@username, от 4 символов: a-z, 0-9, _", text: $username)
                            .textInputAutocapitalization(.never).autocorrectionDisabled().modifier(FieldStyle())
                        TextField("Имя", text: $name).textContentType(.name).modifier(FieldStyle())
                    }
                }

                if !auth.statusMessage.isEmpty { Text(auth.statusMessage).font(.footnote).foregroundColor(.danger) }

                if !done.isEmpty { Text(done).font(.footnote).foregroundColor(.online) }
                Button(action: submit) {
                    Group {
                        if auth.isLoading { ProgressView().tint(.white) }
                        else { Text(codeStep ? (resetting ? "Сменить пароль" : "Подтвердить") : resetting ? "Прислать код" : registering ? "Получить код" : "Войти").font(.headline) }
                    }
                    .foregroundColor(.white).frame(maxWidth: .infinity).frame(height: 54)
                    .background(Color.brandFill.opacity(ready ? 1 : 0.45), in: RoundedRectangle(cornerRadius: 20, style: .continuous))
                }
                .disabled(!ready || auth.isLoading).padding(.top, 6)

                HStack {
                    if codeStep {
                        Button("Назад") { codeStep = false; code = ""; auth.statusMessage = "" }
                        Spacer()
                        Button("Отправить ещё раз") { auth.sendVerificationCode(email: cleanEmail, reset: resetting) }.disabled(auth.isLoading)
                    } else {
                        if resetting {
                            Button("Назад") { resetting = false; auth.statusMessage = "" }
                            Spacer()
                        } else {
                            Button(registering ? "Уже есть аккаунт" : "Создать аккаунт") { registering.toggle(); auth.statusMessage = "" }
                            Spacer()
                            if !registering { Button("Забыли пароль?") { resetting = true; password = ""; done = ""; auth.statusMessage = "" } }
                        }
                    }
                }
                .foregroundColor(.brand).frame(minHeight: 44)
            }
            .buttonStyle(.plain)
            .padding(.horizontal, 24).padding(.top, 72)
        }
        .scrollDismissesKeyboard(.interactively)
        .background(Color.paper.ignoresSafeArea())
        .animation(.snappy, value: registering)
        .animation(.snappy, value: codeStep)
    }

    private func submit() {
        done = ""
        if resetting {
            guard codeStep else { return auth.sendVerificationCode(email: cleanEmail, reset: true) { codeStep = true } }
            auth.resetPassword(email: cleanEmail, code: code, password: password) {
                codeStep = false
                resetting = false
                code = ""
                password = ""
                done = "Пароль изменён, войди с новым"
            }
        } else if codeStep {
            auth.register(email: cleanEmail, password: password, code: code, username: cleanUser, displayName: name.isEmpty ? cleanUser : name, crypto: mesh.crypto, onSuccess: signedIn)
        } else if registering {
            auth.sendVerificationCode(email: cleanEmail) { codeStep = true }
        } else {
            auth.login(email: cleanEmail, password: password, crypto: mesh.crypto, onSuccess: signedIn)
        }
    }

    private func signedIn(_ me: SignedIn) {
        let user = me.username
        mesh.switchAccount(username: user)
        mesh.myName = me.name.isEmpty ? user : me.name
        mesh.myBio = me.bio
        mesh.myAvatar = me.avatar
        mesh.onlineRelay.fetchUserProfile(username: user) { profile in
            guard let profile = profile, mesh.myUsername == user else { return }
            mesh.myColor = profile.color ?? ""
            mesh.myAvatarPhotoData = profile.avatarImageData
        }
    }
}
