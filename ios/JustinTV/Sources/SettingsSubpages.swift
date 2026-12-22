import SwiftUI
import UIKit

// MARK: - 1. Account & Sync

struct AccountSettingsPage: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings

    @State private var email = ""
    @State private var password = ""
    @State private var isWorking = false
    @State private var statusMessage: String?

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Tài khoản Stremio") {
                if appState.authStatus.loggedIn {
                    HStack(spacing: 12) {
                        Image(systemName: "checkmark.seal.fill")
                            .font(.title2)
                            .foregroundColor(.green)
                        VStack(alignment: .leading, spacing: 2) {
                            Text(appState.authStatus.email ?? "Đã đăng nhập")
                                .font(.subheadline.weight(.bold))
                            Text("Đồng bộ add-on, thư viện và tiến độ xem")
                                .font(.caption2)
                                .foregroundColor(palette.textSecondary)
                        }
                    }
                    Button {
                        Task {
                            isWorking = true
                            appState.notifyPlaybackOrLibraryChanged()
                            await appState.loadAddons()
                            statusMessage = "Đã đồng bộ tài khoản, add-ons và thư viện."
                            isWorking = false
                        }
                    } label: {
                        Label("Đồng bộ tài khoản & Thư viện ngay", systemImage: "arrow.triangle.2.circlepath")
                    }
                    .disabled(isWorking)

                    Button(role: .destructive) {
                        Task {
                            await appState.logout()
                            statusMessage = "Đã đăng xuất tài khoản Stremio."
                        }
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

            if let msg = statusMessage {
                Section {
                    Text(msg)
                        .font(.caption)
                        .foregroundColor(.orange)
                }
            }
        }
        .scrollContentBackground(.hidden)
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Tài khoản & Đồng bộ")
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
}

// MARK: - 2. Appearance & Theme (Nuvio 8 Themes)

struct AppearanceSettingsPage: View {
    @EnvironmentObject private var settings: AppSettings

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Bảng màu chủ đề Justin") {
                LazyVGrid(columns: [GridItem(.adaptive(minimum: 72), spacing: 12)], spacing: 14) {
                    ForEach(NuvioThemePreset.allCases) { preset in
                        let selected = settings.themePreset == preset
                        Button {
                            UIImpactFeedbackGenerator(style: .light).impactOccurred()
                            withAnimation(.easeInOut(duration: 0.2)) {
                                settings.themePreset = preset
                            }
                        } label: {
                            VStack(spacing: 6) {
                                ZStack {
                                    Circle()
                                        .fill(preset.basePalette.accentGradient)
                                        .frame(width: 44, height: 44)
                                    if selected {
                                        Circle()
                                            .stroke(.white, lineWidth: 2.5)
                                            .frame(width: 52, height: 52)
                                        Image(systemName: "checkmark")
                                            .font(.caption.weight(.black))
                                            .foregroundColor(preset.basePalette.onAccent)
                                    }
                                }
                                Text(preset.displayName)
                                    .font(.system(size: 10, weight: selected ? .bold : .medium))
                                    .foregroundColor(selected ? .white : palette.textSecondary)
                                    .lineLimit(1)
                            }
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(.vertical, 6)

                // Live mini preview card
                HStack(spacing: 12) {
                    RoundedRectangle(cornerRadius: CGFloat(settings.posterCornerRadius))
                        .fill(palette.surfaceElevated)
                        .frame(width: 46, height: 68)
                        .overlay(
                            Image(systemName: "film.fill")
                                .foregroundColor(palette.accent)
                        )
                    VStack(alignment: .leading, spacing: 6) {
                        Text("Xem trước chủ đề \(settings.themePreset.displayName)")
                            .font(.caption.weight(.bold))
                            .foregroundColor(.white)
                        Text("Nút nhấn & thanh tiến độ dùng màu nhấn mới")
                            .font(.caption2)
                            .foregroundColor(palette.textSecondary)
                        Capsule()
                            .fill(palette.accentGradient)
                            .frame(width: 120, height: 4)
                    }
                    Spacer()
                }
                .padding(10)
                .background(palette.background)
                .clipShape(RoundedRectangle(cornerRadius: 12))

                Toggle("Nền đen tuyệt đối (OLED Pure Black)", isOn: $settings.usePureBlackBackground)
            }

            Section("Điều hướng & Trang chủ") {
                Picker("Kiểu thanh điều hướng", selection: $settings.navBarStyle) {
                    ForEach(NavBarStyle.allCases) { s in
                        Text(s.label).tag(s)
                    }
                }
                Toggle("Banner Hero Carousel toàn màn hình", isOn: $settings.showHeroCarousel)
                Toggle("Tiếp tục xem dạng thẻ ngang 16:9", isOn: $settings.useLandscapeContinueWatching)
            }

            Section("Tùy chỉnh thẻ Poster") {
                Picker("Kích thước Poster", selection: $settings.posterSize) {
                    ForEach(PosterSizePreset.allCases) { sz in
                        Text(sz.label).tag(sz)
                    }
                }
                .pickerStyle(.segmented)

                Picker("Bo góc thẻ", selection: $settings.posterCornerRadius) {
                    Text("Gọn (8pt)").tag(8.0)
                    Text("Chuẩn (12pt)").tag(12.0)
                    Text("Tròn (16pt)").tag(16.0)
                }
                .pickerStyle(.segmented)

                Toggle("Hiện tên phim dưới Poster", isOn: $settings.showPosterTitles)
                Toggle("Hiện điểm IMDb trên Poster", isOn: $settings.showRatingBadges)
            }
        }
        .scrollContentBackground(.hidden)
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Giao diện & Chủ đề")
    }
}

// MARK: - 3. Player & Gestures

struct PlayerSettingsPage: View {
    @EnvironmentObject private var settings: AppSettings

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Mặc định khi phát") {
                Picker("Tỉ lệ khung hình mặc định", selection: $settings.defaultResizeMode) {
                    ForEach(MPVResizeMode.allCases) { m in
                        Text(m.label).tag(m)
                    }
                }
                Picker("Tốc độ phát mặc định", selection: $settings.defaultPlaybackSpeed) {
                    ForEach([0.75, 1.0, 1.25, 1.5, 2.0], id: \.self) { spd in
                        Text(spd == 1.0 ? "1.0x (Chuẩn)" : String(format: "%.2gx", spd)).tag(spd)
                    }
                }
                Picker("Bước tua nhanh / lùi", selection: $settings.seekStepSeconds) {
                    ForEach([5, 10, 15, 30], id: \.self) { sec in
                        Text("\(sec) giây").tag(sec)
                    }
                }
                Picker("Tự ẩn thanh điều khiển sau", selection: $settings.autoHideControlsSeconds) {
                    ForEach([3.0, 4.0, 6.0, 8.0], id: \.self) { sec in
                        Text("\(Int(sec)) giây").tag(sec)
                    }
                }
            }

            Section("Cử chỉ cảm ứng Justin") {
                Toggle("Vuốt dọc chỉnh sáng / âm lượng", isOn: $settings.touchGesturesEnabled)
                Toggle("Nhấn giữ màn hình để tua nhanh", isOn: $settings.holdToSpeedEnabled)
                if settings.holdToSpeedEnabled {
                    Picker("Tốc độ khi nhấn giữ", selection: $settings.holdToSpeedValue) {
                        ForEach([1.5, 2.0, 2.5, 3.0], id: \.self) { spd in
                            Text(String(format: "%.1fx", spd)).tag(spd)
                        }
                    }
                }
            }

            Section("Tiện ích & Tự động") {
                Toggle("Tự xoay ngang khi mở phim", isOn: $settings.autoLandscapePlayer)
                Toggle("Giữ màn hình luôn sáng khi xem", isOn: $settings.keepScreenAwake)
                Toggle("Hiện thông số chất lượng & P2P", isOn: $settings.showStreamBadgesInPlayer)
                Toggle("Hiện thời gian còn lại (-mm:ss)", isOn: $settings.showRemainingTime)
                Toggle("Tự bỏ qua Intro (mở đầu)", isOn: $settings.autoSkipIntro)
                Toggle("Tự bỏ qua Outro (kết thúc)", isOn: $settings.autoSkipOutro)
                Toggle("Hiện thẻ Tập tiếp theo cuối tập", isOn: $settings.autoPlayNextEpisode)
            }
        }
        .scrollContentBackground(.hidden)
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Trình phát & Cử chỉ")
    }
}

// MARK: - 4. Video, HDR & Audio (MPVKit)

struct VideoAudioSettingsPage: View {
    @EnvironmentObject private var settings: AppSettings

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Video & HDR (MPVKit / MoltenVK)") {
                Toggle("Giải mã phần cứng (VideoToolbox)", isOn: $settings.hardwareDecoding)
                Picker("Tone Mapping HDR", selection: $settings.hdrToneMapping) {
                    ForEach(HDRToneMappingMode.allCases) { m in
                        Text(m.label).tag(m)
                    }
                }
                Toggle("HDR Peak Detection", isOn: $settings.hdrComputePeak)
                Toggle("Khử sọc màu (Deband)", isOn: $settings.debandEnabled)
            }

            Section("Cân chỉnh hình ảnh (EQ mặc định)") {
                eqRow("Độ sáng", value: $settings.videoBrightness, accent: palette.accent)
                eqRow("Độ tương phản", value: $settings.videoContrast, accent: palette.accent)
                eqRow("Độ bão hòa", value: $settings.videoSaturation, accent: palette.accent)
                eqRow("Gamma", value: $settings.videoGamma, accent: palette.accent)

                Button("Đặt lại cân chỉnh hình ảnh") {
                    settings.resetVideoEQ()
                }
                .foregroundColor(palette.accent)
            }

            Section("Âm thanh") {
                Picker("Ngôn ngữ âm thanh ưu tiên", selection: $settings.preferredAudioLang) {
                    Text("Gốc (mặc định phim)").tag("original")
                    Text("Tiếng Việt").tag("vi")
                    Text("English").tag("en")
                    Text("日本語 (Nhật)").tag("ja")
                    Text("한국어 (Hàn)").tag("ko")
                }

                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text("Khuếch đại âm lượng mặc định")
                        Spacer()
                        Text("\(Int(settings.audioVolumeBoost))%")
                            .foregroundColor(palette.textSecondary)
                    }
                    .font(.subheadline)
                    Slider(value: $settings.audioVolumeBoost, in: 100...150, step: 5)
                        .tint(palette.accent)
                }

                VStack(alignment: .leading, spacing: 4) {
                    HStack {
                        Text("Độ trễ âm thanh mặc định")
                        Spacer()
                        Text(String(format: "%+.1fs", settings.audioDelaySec))
                            .foregroundColor(palette.textSecondary)
                    }
                    .font(.subheadline)
                    Slider(value: $settings.audioDelaySec, in: -2.0...2.0, step: 0.1)
                        .tint(palette.accent)
                }
            }
        }
        .scrollContentBackground(.hidden)
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Video, HDR & Âm thanh")
    }

    private func eqRow(_ title: String, value: Binding<Double>, accent: Color) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(title).font(.subheadline)
                Spacer()
                Text(String(format: "%+.0f", value.wrappedValue))
                    .font(.caption.monospacedDigit())
                    .foregroundColor(settings.palette.textSecondary)
            }
            Slider(value: value, in: -50...50, step: 1)
                .tint(accent)
        }
    }
}

// MARK: - 5. Subtitles & Live Preview

struct SubtitleAppearancePage: View {
    @EnvironmentObject private var settings: AppSettings
    @State private var showApiKey = false
    @State private var isTestingAI = false
    @State private var aiTestSample: String?
    @State private var aiTestError: String?

    private let colorChoices: [(String, String)] = [
        ("Trắng", "#FFFFFF"),
        ("Vàng", "#FFD54F"),
        ("Xanh", "#4DE3FF"),
        ("Lá", "#7BF08D")
    ]

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Xem trước phụ đề trực tiếp") {
                ZStack(alignment: .bottom) {
                    LinearGradient(
                        colors: [Color(hex: "#16202E"), Color(hex: "#0A0C10")],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                    .frame(height: 120)
                    .clipShape(RoundedRectangle(cornerRadius: 12))

                    VStack(spacing: 3) {
                        let primaryLine = settings.swapDualSubOrder && settings.enableDualSub
                            ? "Hello, this is the secondary subtitle line."
                            : "Xin chào, đây là phụ đề tiếng Việt!"
                        let secondaryLine = settings.swapDualSubOrder
                            ? "Xin chào, đây là phụ đề tiếng Việt!"
                            : "Hello, this is the secondary subtitle line."
                        Text(primaryLine)
                            .font(.system(size: min(settings.subFontSize, 24), weight: settings.subBold ? .semibold : .regular))
                            .foregroundColor(Color(hex: settings.subTextColorHex))
                            .multilineTextAlignment(.center)
                            .shadow(color: settings.subShadowEnabled ? .black : .clear, radius: 3, x: 0, y: 1)
                        if settings.enableDualSub {
                            Text(secondaryLine)
                                .font(.system(size: max(11, min(settings.subFontSize, 24) - 4), weight: .regular))
                                .foregroundColor(Color(hex: settings.subSecondaryColorHex))
                                .multilineTextAlignment(.center)
                                .shadow(color: settings.subShadowEnabled ? .black : .clear, radius: 3, x: 0, y: 1)
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                    .background(Color.black.opacity(settings.subBackgroundOpacity))
                    .clipShape(RoundedRectangle(cornerRadius: 8))
                    .padding(.bottom, 14)
                }
            }

            Section("Ngôn ngữ & Dual Sub tự động") {
                Picker("Ngôn ngữ phụ đề chính (Dòng 1)", selection: $settings.preferredSubLang) {
                    Text("Tiếng Việt").tag("vi")
                    Text("English").tag("en")
                    Text("한국어 (Hàn)").tag("ko")
                    Text("日本語 (Nhật)").tag("ja")
                    Text("中文 (Trung)").tag("zh")
                    Text("Tắt mặc định").tag("off")
                }
                Toggle("Phụ đề song ngữ (Dual Sub)", isOn: $settings.enableDualSub)
                if settings.enableDualSub {
                    Picker("Ngôn ngữ phụ Dual Sub (Dòng 2)", selection: $settings.preferredSecondarySubLang) {
                        Text("Tự động (Ưu tiên English)").tag("auto")
                        Text("English").tag("en")
                        Text("Tiếng Việt").tag("vi")
                        Text("한국어 (Hàn)").tag("ko")
                        Text("日本語 (Nhật)").tag("ja")
                        Text("中文 (Trung)").tag("zh")
                        Text("Không tự chọn").tag("off")
                    }
                    Toggle("Đảo vị trí dòng trên / dưới (Dual Sub)", isOn: $settings.swapDualSubOrder)
                }
                Toggle("Tự dịch AI khi thiếu sub Việt", isOn: $settings.enableAISubTranslate)
            }

            Section {
                HStack(spacing: 8) {
                    Circle()
                        .fill(settings.isContextAIReady ? Color.green : Color.orange)
                        .frame(width: 8, height: 8)
                    Text(
                        settings.isContextAIReady
                            ? "AI ngữ cảnh sẵn sàng (\(settings.aiSubProvider.label))"
                            : "Chưa có API Key — đang dùng Google Translate (tôi/bạn)"
                    )
                    .font(.caption)
                    .foregroundColor(settings.isContextAIReady ? .green : .orange)
                }

                Picker("Bộ dịch AI", selection: $settings.aiSubProvider) {
                    ForEach(AISubProvider.allCases) { provider in
                        Text(provider.label).tag(provider)
                    }
                }

                if settings.aiSubProvider.requiresKey {
                    HStack(spacing: 8) {
                        Group {
                            if showApiKey {
                                TextField("Dán API Key...", text: $settings.aiSubApiKey)
                                    .autocapitalization(.none)
                                    .disableAutocorrection(true)
                            } else {
                                SecureField("Dán API Key...", text: $settings.aiSubApiKey)
                                    .autocapitalization(.none)
                                    .disableAutocorrection(true)
                            }
                        }
                        .font(.subheadline)

                        Button {
                            showApiKey.toggle()
                        } label: {
                            Image(systemName: showApiKey ? "eye.slash" : "eye")
                                .foregroundColor(.secondary)
                        }
                        .buttonStyle(.borderless)

                        Button("Dán") {
                            if let clip = UIPasteboard.general.string {
                                settings.aiSubApiKey = clip.trimmingCharacters(in: .whitespacesAndNewlines)
                            }
                        }
                        .font(.caption.weight(.semibold))
                        .foregroundColor(palette.accent)
                        .buttonStyle(.borderless)
                    }

                    Picker("Phong cách xưng hô", selection: $settings.aiSubStyle) {
                        ForEach(AISubStylePreset.allCases) { preset in
                            Text(preset.label).tag(preset)
                        }
                    }

                    VStack(alignment: .leading, spacing: 4) {
                        Text("Model (để trống để dùng mặc định)")
                            .font(.caption)
                            .foregroundColor(.secondary)
                        TextField(settings.aiSubProvider.defaultModel, text: $settings.aiSubModel)
                            .font(.subheadline)
                            .autocapitalization(.none)
                            .disableAutocorrection(true)
                    }

                    if settings.aiSubProvider == .custom {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Base URL (OpenAI-compatible)")
                                .font(.caption)
                                .foregroundColor(.secondary)
                            TextField("https://api.openai.com/v1", text: $settings.aiSubBaseURL)
                                .font(.subheadline)
                                .autocapitalization(.none)
                                .disableAutocorrection(true)
                                .keyboardType(.URL)
                        }
                    }

                    Button {
                        runAIContextTest()
                    } label: {
                        HStack {
                            if isTestingAI {
                                ProgressView()
                                    .scaleEffect(0.85)
                                Text("Đang kiểm tra AI ngữ cảnh...")
                            } else {
                                Image(systemName: "sparkles")
                                Text("Kiểm tra & Xem thử xưng hô")
                            }
                        }
                        .font(.subheadline.weight(.semibold))
                        .foregroundColor(palette.accent)
                    }
                    .disabled(isTestingAI || !settings.isContextAIReady)

                    if let sample = aiTestSample {
                        VStack(alignment: .leading, spacing: 4) {
                            Text("Bản dịch thử từ câu gốc tiếng Anh:")
                                .font(.caption.weight(.semibold))
                                .foregroundColor(.green)
                            Text(sample)
                                .font(.caption)
                                .foregroundColor(.primary)
                        }
                    }
                    if let err = aiTestError {
                        Text(err)
                            .font(.caption)
                            .foregroundColor(.red)
                    }

                    if let keyURL = URL(string: "https://aistudio.google.com/apikey") {
                        Link(destination: keyURL) {
                            Label("Lấy Gemini API Key miễn phí (30 giây)", systemImage: "arrow.up.right.square")
                                .font(.caption.weight(.medium))
                                .foregroundColor(palette.accent)
                        }
                    }
                }

                Button("Xóa cache phụ đề đã dịch", role: .destructive) {
                    settings.clearSubtitleCache()
                    aiTestSample = nil
                    aiTestError = nil
                }
            } header: {
                Text("Dịch AI Ngữ Cảnh (Xưng hô chuẩn phim)")
            } footer: {
                Text("AI sẽ đọc cả đoạn hội thoại liên tiếp để chọn đúng xưng hô (anh/em, tao/mày, con/bố, cậu/tớ...) thay vì dịch máy móc tôi/bạn. Key chỉ lưu trên máy của bạn.")
            }

            Section("Kiểu chữ & Vị trí") {
                VStack(alignment: .leading) {
                    Text("Cỡ chữ: \(Int(settings.subFontSize)) pt").font(.subheadline)
                    Slider(value: $settings.subFontSize, in: 13...32, step: 1)
                        .tint(palette.accent)
                }
                VStack(alignment: .leading) {
                    Text("Vị trí cách đáy: \(Int(settings.subBottomOffset)) pt").font(.subheadline)
                    Slider(value: $settings.subBottomOffset, in: 16...160, step: 4)
                        .tint(palette.accent)
                }
                VStack(alignment: .leading) {
                    Text("Độ mờ nền đen: \(Int(settings.subBackgroundOpacity * 100))%").font(.subheadline)
                    Slider(value: $settings.subBackgroundOpacity, in: 0...0.85, step: 0.05)
                        .tint(palette.accent)
                }
                Picker("Màu dòng chính", selection: $settings.subTextColorHex) {
                    ForEach(colorChoices, id: \.1) { name, hex in
                        Text(name).tag(hex)
                    }
                }
                .pickerStyle(.segmented)

                Picker("Màu dòng phụ (Dual Sub)", selection: $settings.subSecondaryColorHex) {
                    ForEach(colorChoices, id: \.1) { name, hex in
                        Text(name).tag(hex)
                    }
                }
                .pickerStyle(.segmented)

                Toggle("Chữ đậm (Bold)", isOn: $settings.subBold)
                Toggle("Đổ bóng viền chữ", isOn: $settings.subShadowEnabled)
            }

            Section("Đồng bộ thời gian") {
                VStack(alignment: .leading, spacing: 6) {
                    Text(String(format: "Độ trễ phụ đề mặc định: %+.1f giây", settings.subDelaySec))
                        .font(.subheadline)
                    Slider(value: $settings.subDelaySec, in: -10...10, step: 0.1)
                        .tint(palette.accent)
                }
            }
        }
        .scrollContentBackground(.hidden)
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Phụ đề & Song ngữ")
    }

    private func runAIContextTest() {
        isTestingAI = true
        aiTestSample = nil
        aiTestError = nil
        Task {
            do {
                let res = try await SubtitleEngine.testContextTranslator(
                    aiProvider: settings.aiSubProvider.rawValue,
                    aiApiKey: settings.aiSubApiKey,
                    aiModel: settings.aiSubModel,
                    aiBaseUrl: settings.aiSubBaseURL,
                    styleHint: settings.aiSubStyle.rawValue
                )
                if res.ok, let sample = res.sample {
                    let modelLabel = res.model ?? settings.effectiveAISubModel
                    aiTestSample = "[\(modelLabel)]\n\(sample)"
                } else {
                    aiTestError = res.error ?? "Không thể kiểm tra bộ dịch AI."
                }
            } catch {
                aiTestError = "Lỗi kết nối: \(error.localizedDescription)"
            }
            isTestingAI = false
        }
    }
}

// MARK: - 6. Streams & Add-ons

struct StreamsAddonsSettingsPage: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings

    @State private var addonURL = ""
    @State private var statusMessage: String?

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Tùy chọn nguồn phát (Best Match)") {
                Toggle("Tự chọn & phát nguồn ngon nhất (Best Match)", isOn: $settings.autoPlayBestStream)
                Picker("Chất lượng ưu tiên Best Match", selection: $settings.preferredMaxQuality) {
                    ForEach(PreferredQualityPreset.allCases) { preset in
                        Text(preset.label).tag(preset)
                    }
                }
                Toggle("Tự chuyển nguồn dự phòng khi lỗi", isOn: $settings.autoSwitchStreamOnError)
                Toggle("Ưu tiên nguồn Direct / HLS lên đầu", isOn: $settings.preferDirectStreams)
                Toggle("Ẩn Torrent 0 seed (không người chia sẻ)", isOn: $settings.hideLowSeedTorrents)
                Picker("Trình phát ngoài (nguồn Direct)", selection: $settings.externalPlayer) {
                    ForEach(ExternalPlayerApp.allCases) { app in
                        Text(app.label).tag(app)
                    }
                }
            }

            Section("Add-ons đã cài (\(appState.addons.count))") {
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
                                .foregroundColor(palette.textSecondary)
                                .lineLimit(1)
                        }
                        Spacer()
                        Button(role: .destructive) {
                            Task {
                                do {
                                    try await appState.removeAddon(transportUrl: addon.transportUrl)
                                    statusMessage = "Đã gỡ add-on \(addon.name)."
                                } catch {
                                    statusMessage = "Lỗi gỡ add-on: \(error.localizedDescription)"
                                }
                            }
                        } label: {
                            Image(systemName: "trash")
                        }
                        .buttonStyle(.borderless)
                    }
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
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Nguồn phát & Add-ons")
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
}

// MARK: - 7. System, Storage & Updates

struct SystemStorageSettingsPage: View {
    @EnvironmentObject private var appState: AppState
    @EnvironmentObject private var settings: AppSettings
    @EnvironmentObject private var downloads: OfflineDownloadManager

    @State private var cacheSizeText = ""
    @State private var subCacheSizeText = ""
    @State private var offlineSizeText = ""
    @State private var statusMessage: String?
    @State private var showResetConfirm = false
    @State private var showClearDownloadsConfirm = false

    var body: some View {
        let palette = settings.palette

        Form {
            Section("Ngôn ngữ ứng dụng") {
                Picker("Ngôn ngữ", selection: Binding(
                    get: { appState.appLang },
                    set: { newLang in Task { await appState.setLanguage(newLang) } }
                )) {
                    Text("Tiếng Việt").tag("vi")
                    Text("English").tag("en")
                }
            }

            Section("Bộ nhớ & Cache") {
                HStack {
                    Text("Dung lượng cache ảnh")
                    Spacer()
                    Text(cacheSizeText.isEmpty ? "0 KB" : cacheSizeText)
                        .foregroundColor(palette.textSecondary)
                }
                Button("Xóa cache ảnh (Poster / Backdrop)") {
                    settings.clearImageCache()
                    cacheSizeText = settings.formattedImageCacheSize()
                    statusMessage = "Đã xóa cache ảnh."
                }
                HStack {
                    Text("Dung lượng cache phụ đề AI")
                    Spacer()
                    Text(subCacheSizeText.isEmpty ? "0 KB" : subCacheSizeText)
                        .foregroundColor(palette.textSecondary)
                }
                Button("Xóa cache phụ đề AI đã dịch") {
                    settings.clearSubtitleCache()
                    subCacheSizeText = settings.formattedSubtitleCacheSize()
                    statusMessage = "Đã xóa cache phụ đề AI."
                }
                HStack {
                    Text("Phim đã tải offline")
                    Spacer()
                    Text(offlineSizeText.isEmpty ? "0 KB" : offlineSizeText)
                        .foregroundColor(palette.textSecondary)
                }
                Button("Xóa tất cả phim đã tải offline", role: .destructive) {
                    showClearDownloadsConfirm = true
                }
                Button("Xóa lịch sử tìm kiếm") {
                    settings.clearRecentSearches()
                    statusMessage = "Đã xóa lịch sử tìm kiếm."
                }
                Button("Đặt lại toàn bộ cài đặt về mặc định", role: .destructive) {
                    showResetConfirm = true
                }
            }

            Section("Cập nhật & Phiên bản") {
                HStack {
                    Text("Phiên bản hiện tại")
                    Spacer()
                    Text("v\(AppUpdateChecker.currentVersion) (MPVKit + Rust)")
                        .foregroundColor(palette.textSecondary)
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
        .background(palette.background.ignoresSafeArea())
        .navigationTitle("Hệ thống & Cập nhật")
        .onAppear {
            cacheSizeText = settings.formattedImageCacheSize()
            subCacheSizeText = settings.formattedSubtitleCacheSize()
            offlineSizeText = downloads.formattedTotalStorageSize()
        }
        .alert("Xóa tất cả phim đã tải?", isPresented: $showClearDownloadsConfirm) {
            Button("Hủy", role: .cancel) {}
            Button("Xóa hết", role: .destructive) {
                downloads.deleteAll()
                offlineSizeText = downloads.formattedTotalStorageSize()
                statusMessage = "Đã xóa toàn bộ phim đã tải offline."
            }
        } message: {
            Text("Toàn bộ video và phụ đề offline đã lưu trên iPhone sẽ bị xóa.")
        }
        .alert("Đặt lại cài đặt?", isPresented: $showResetConfirm) {
            Button("Hủy", role: .cancel) {}
            Button("Đặt lại", role: .destructive) {
                settings.resetAllToDefaults()
                statusMessage = "Đã đặt lại toàn bộ cài đặt về mặc định."
            }
        } message: {
            Text("Giao diện, tùy chỉnh trình phát, video EQ và phụ đề sẽ về mặc định. Tài khoản Stremio và Add-ons được giữ nguyên.")
        }
    }

    private func checkUpdates() async {
        statusMessage = "Đang kiểm tra cập nhật..."
        switch await AppUpdateChecker.checkLatestResult(force: true) {
        case .available(let upd):
            statusMessage = nil
            appState.availableUpdate = upd
        case .upToDate:
            statusMessage = "Bạn đang dùng bản mới nhất (v\(AppUpdateChecker.currentVersion))."
        case .failed(let err):
            statusMessage = "Không thể kiểm tra cập nhật: \(err)"
        }
    }
}
