import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var appState: AppState

    @State private var email = ""
    @State private var password = ""
    @State private var addonURL = ""
    @State private var statusMessage: String?
    @State private var isWorking = false

    var body: some View {
        Form {
            Section("Tài khoản Stremio") {
                if appState.authStatus.loggedIn {
                    HStack {
                        Image(systemName: "person.crop.circle.fill")
                            .foregroundColor(.green)
                        VStack(alignment: .leading) {
                            Text(appState.authStatus.email ?? "Đã đăng nhập")
                                .font(.subheadline.weight(.semibold))
                            Text("Đồng bộ add-on và tiến độ xem")
                                .font(.caption2)
                                .foregroundColor(JTTheme.textSecondary)
                        }
                    }
                    Button(role: .destructive) {
                        Task { await appState.logout() }
                    } label: {
                        Text("Đăng xuất")
                    }
                } else {
                    TextField("Email Stremio", text: $email)
                        .keyboardType(.emailAddress)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    SecureField("Mật khẩu", text: $password)
                    Button {
                        Task { await handleLogin() }
                    } label: {
                        HStack {
                            if isWorking { ProgressView().scaleEffect(0.8) }
                            Text("Đăng nhập")
                        }
                    }
                    .disabled(email.isEmpty || password.isEmpty || isWorking)
                }
            }

            Section("Add-ons (\(appState.addons.count))") {
                HStack {
                    TextField("Dán link manifest.json...", text: $addonURL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()
                    Button("Thêm") {
                        Task { await handleInstallAddon() }
                    }
                    .disabled(addonURL.trimmingCharacters(in: .whitespaces).isEmpty)
                }

                Button {
                    Task { await handleRefreshAddons() }
                } label: {
                    Label("Làm mới Add-ons", systemImage: "arrow.triangle.2.circlepath")
                }

                ForEach(appState.addons) { addon in
                    HStack {
                        VStack(alignment: .leading, spacing: 2) {
                            Text(addon.name)
                                .font(.subheadline.weight(.medium))
                            Text("v\(addon.version) · \(addon.description)")
                                .font(.caption2)
                                .foregroundColor(JTTheme.textSecondary)
                                .lineLimit(1)
                        }
                        Spacer()
                        Button(role: .destructive) {
                            Task {
                                try? await appState.removeAddon(transportUrl: addon.transportUrl)
                            }
                        } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                    }
                }
            }

            Section("Ngôn ngữ & Giao diện") {
                Picker("Ngôn ngữ", selection: Binding(
                    get: { appState.appLang },
                    set: { newLang in Task { await appState.setLanguage(newLang) } }
                )) {
                    Text("Tiếng Việt").tag("vi")
                    Text("English").tag("en")
                }
            }

            Section("Cập nhật & Phiên bản") {
                HStack {
                    Text("Phiên bản hiện tại")
                    Spacer()
                    Text("v\(AppUpdateChecker.currentVersion) (Rust Core)")
                        .foregroundColor(JTTheme.textSecondary)
                }
                Button {
                    Task { await checkUpdates() }
                } label: {
                    Label("Kiểm tra cập nhật", systemImage: "arrow.down.circle")
                }
                Button {
                    UIPasteboard.general.string = AppUpdateChecker.altSourceURL
                    statusMessage = "Đã sao chép AltStore/SideStore source.json"
                } label: {
                    Label("Sao chép nguồn AltStore/SideStore", systemImage: "doc.on.doc")
                }
            }

            if let msg = statusMessage {
                Section {
                    Text(msg)
                        .font(.caption)
                        .foregroundColor(.orange)
                }
            }
        }
        .scrollContentBackground(.hidden)
        .background(JTTheme.background.ignoresSafeArea())
        .navigationTitle("Cài đặt")
    }

    private func handleLogin() async {
        isWorking = true
        statusMessage = nil
        defer { isWorking = false }
        do {
            try await appState.login(email: email, password: password)
            password = ""
            statusMessage = "Đăng nhập thành công."
        } catch {
            statusMessage = "Lỗi đăng nhập: \(error.localizedDescription)"
        }
    }

    private func handleRefreshAddons() async {
        do {
            let count = try await appState.refreshAddons()
            statusMessage = "Đã làm mới \(count) add-ons."
        } catch {
            statusMessage = "Lỗi làm mới: \(error.localizedDescription)"
        }
    }

    private func handleInstallAddon() async {
        let url = addonURL
        do {
            try await appState.installAddon(url: url)
            addonURL = ""
            statusMessage = "Đã cài add-on mới."
        } catch {
            statusMessage = "Lỗi cài add-on: \(error.localizedDescription)"
        }
    }

    private func checkUpdates() async {
        if let upd = await AppUpdateChecker.checkLatest(force: true) {
            appState.availableUpdate = upd
        } else {
            statusMessage = "Bạn đang dùng bản mới nhất (v\(AppUpdateChecker.currentVersion))."
        }
    }
}
