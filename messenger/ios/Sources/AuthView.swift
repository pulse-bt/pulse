import SwiftUI

struct AuthView: View {
    @EnvironmentObject var auth: AuthManager
    @EnvironmentObject var mesh: MeshManager
    @State private var registering = false
    @State private var codeStep = false
    @State private var email = ""
    @State private var password = ""
    @State private var code = ""
    @State private var username = ""
    @State private var name = ""

    private var cleanEmail: String { email.trimmingCharacters(in: .whitespaces).lowercased() }
    private var cleanUser: String { OnlineRelayManager.clean(username) }
    private var ready: Bool {
        if codeStep { return code.count == 6 }
        return cleanEmail.contains("@") && password.count >= 6
            && (!registering || cleanUser.range(of: "^[a-z0-9_]{4,24}$", options: .regularExpression) != nil)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 14) {
                Text(codeStep ? "Код из письма" : registering ? "Новый аккаунт" : "С возвращением")
                    .font(.largeTitle.weight(.semibold)).foregroundColor(.ink)
                Text(codeStep ? "Отправили 6 цифр на \(cleanEmail)" : registering ? "Почта нужна только для входа, другие её не видят" : "Войди, чтобы продолжить переписку")
                    .foregroundColor(.quiet).padding(.bottom, 10)

                if codeStep {
                    TextField("000000", text: Binding(get: { code }, set: { code = String($0.filter(\.isNumber).prefix(6)) }))
                        .font(.system(size: 30, weight: .semibold, design: .monospaced)).multilineTextAlignment(.center)
                        .keyboardType(.numberPad).textContentType(.oneTimeCode).modifier(FieldStyle())
                } else {
                    TextField("Почта", text: $email).keyboardType(.emailAddress).textContentType(.username)
                        .textInputAutocapitalization(.never).autocorrectionDisabled().modifier(FieldStyle())
                    SecureField("Пароль, от 6 символов", text: $password).textContentType(registering ? .newPassword : .password).modifier(FieldStyle())
                    if registering {
                        TextField("@username, от 4 символов: a-z, 0-9, _", text: $username)
                            .textInputAutocapitalization(.never).autocorrectionDisabled().modifier(FieldStyle())
                        TextField("Имя", text: $name).textContentType(.name).modifier(FieldStyle())
                    }
                }

                if !auth.statusMessage.isEmpty { Text(auth.statusMessage).font(.footnote).foregroundColor(.danger) }

                Button(action: submit) {
                    Group {
                        if auth.isLoading { ProgressView().tint(.white) }
                        else { Text(codeStep ? "Подтвердить" : registering ? "Получить код" : "Войти").font(.headline) }
                    }
                    .foregroundColor(.white).frame(maxWidth: .infinity).frame(height: 54)
                    .background(Color.brandFill.opacity(ready ? 1 : 0.45), in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                }
                .disabled(!ready || auth.isLoading).padding(.top, 6)

                HStack {
                    if codeStep {
                        Button("Назад") { codeStep = false; code = ""; auth.statusMessage = "" }
                        Spacer()
                        Button("Отправить ещё раз") { auth.sendVerificationCode(email: cleanEmail) }.disabled(auth.isLoading)
                    } else {
                        Button(registering ? "Уже есть аккаунт" : "Создать аккаунт") { registering.toggle(); auth.statusMessage = "" }
                        Spacer()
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
        if codeStep {
            auth.register(email: cleanEmail, password: password, code: code, username: cleanUser, displayName: name.isEmpty ? cleanUser : name, publicKey: mesh.crypto.publicKeyBase64, onSuccess: signedIn)
        } else if registering {
            auth.sendVerificationCode(email: cleanEmail) { codeStep = true }
        } else {
            auth.login(email: cleanEmail, password: password, publicKey: mesh.crypto.publicKeyBase64, onSuccess: signedIn)
        }
    }

    private func signedIn(_ user: String, _ display: String, _ bio: String, _ avatar: String) {
        mesh.switchAccount(username: user)
        mesh.myName = display.isEmpty ? user : display
        mesh.myBio = bio
        mesh.myAvatar = avatar
        mesh.onlineRelay.fetchUserProfile(username: user) { profile in
            guard let profile = profile, mesh.myUsername == user else { return }
            mesh.myColor = profile.color ?? ""
            mesh.myAvatarPhotoData = profile.avatarImageData
        }
    }
}
