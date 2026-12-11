import SwiftUI
import UIKit

struct ContentView: View {
    @StateObject private var model = CameraModel()
    @State private var text = ""
    @State private var toast: String?
    @State private var toastToken = 0
    @FocusState private var fieldFocused: Bool
    @Environment(\.scenePhase) private var scenePhase

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()

            CameraPreview(model: model)
                .ignoresSafeArea()

            OverlayView(matches: model.displayed, debugLines: model.debugLines, uprightSize: model.uprightSize)
                .ignoresSafeArea()
                .allowsHitTesting(false)

            if model.debugOn && !model.debugInfo.isEmpty {
                VStack {
                    Spacer().frame(height: 110)
                    HStack {
                        Text(model.debugInfo)
                            .font(.system(size: 11, design: .monospaced))
                            .foregroundColor(.white)
                            .shadow(color: .black, radius: 2)
                        Spacer()
                    }
                    Spacer()
                }
                .padding(.horizontal, 12)
                .allowsHitTesting(false)
            }

            VStack(spacing: 0) {
                topBar
                Spacer()
                ZStack {
                    counter
                    HStack {
                        Spacer()
                        zoomButton
                    }
                    .padding(.trailing, 16)
                }
                .padding(.bottom, 16)
            }

            if let toast {
                VStack {
                    Spacer()
                    Text(toast)
                        .font(.system(size: 14))
                        .foregroundColor(.white)
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 16).padding(.vertical, 10)
                        .background(Capsule().fill(Color.black.opacity(0.8)))
                        .padding(.horizontal, 24)
                        .padding(.bottom, 90)
                }
                .allowsHitTesting(false)
                .transition(.opacity)
            }

            if model.cameraError || model.permission == .notDetermined || model.permission == .denied {
                permissionPanel
            }
        }
        .preferredColorScheme(.dark)
        .onAppear { model.checkPermission() }
        .onChange(of: scenePhase) { phase in
            switch phase {
            case .active: model.checkPermission()
            case .background: model.stop()
            default: break
            }
        }
        .onChange(of: text) { newValue in
            var digits = DigitMatcher.normalizeQuery(newValue)
            if digits.count > 14 { digits = String(digits.prefix(14)) }
            if digits != newValue { text = digits }
            model.setQuery(digits)
        }
    }

    // MARK: - Pieces

    private var topBar: some View {
        HStack(spacing: 10) {
            HStack {
                TextField(L("search_hint"), text: $text)
                    .keyboardType(.numberPad)
                    .disableAutocorrection(true)
                    .font(.system(size: 22))
                    .foregroundColor(.white)
                    .focused($fieldFocused)
                if !text.isEmpty {
                    Button { text = "" } label: {
                        Image(systemName: "xmark.circle.fill").foregroundColor(.white.opacity(0.7))
                    }
                    .accessibilityLabel(L("clear"))
                }
            }
            .padding(.horizontal, 16)
            .frame(height: 52)
            .background(RoundedRectangle(cornerRadius: 14).fill(Color.white.opacity(0.15)))
            .overlay(RoundedRectangle(cornerRadius: 14).stroke(Color.white.opacity(0.35), lineWidth: 1))

            if fieldFocused {
                Button(L("done")) { fieldFocused = false }
                    .font(.system(size: 16, weight: .semibold))
                    .foregroundColor(.white)
            }

            Button {
                if !model.toggleTorch() { showToast(L("no_torch")) }
            } label: {
                Text(model.torchOn ? L("torch_on") : L("torch_off"))
                    .font(.system(size: 10, weight: .semibold))
                    .foregroundColor(model.torchOn ? .black : .white)
                    .minimumScaleFactor(0.6)
                    .frame(width: 52, height: 52)
                    .background(Circle().fill(model.torchOn ? Color.yellow : Color.white.opacity(0.2)))
            }
            .accessibilityLabel(L("torch"))
        }
        .padding(12)
        .background(Color.black.opacity(0.6).ignoresSafeArea(edges: .top))
    }

    private var counterText: String {
        if model.query.isEmpty { return L("hint_type") }
        let n = model.displayed.count
        return n == 0 ? L("count_none") : String(format: L("count_found"), n)
    }

    private var counter: some View {
        Text(counterText)
            .font(.system(size: 16))
            .foregroundColor(.white)
            .padding(.horizontal, 18).padding(.vertical, 8)
            .background(Capsule().fill(model.displayed.isEmpty ? Color.black.opacity(0.6) : Color.red.opacity(0.85)))
            .onLongPressGesture {
                model.debugOn.toggle()
                UIImpactFeedbackGenerator(style: .medium).impactOccurred()
                showToast(model.debugOn ? L("debug_on") : L("debug_off"))
            }
    }

    private var zoomButton: some View {
        Button { model.cycleZoom() } label: {
            Text(model.zoomLabel)
                .font(.system(size: 16, weight: .bold))
                .foregroundColor(.white)
                .frame(width: 56, height: 56)
                .background(Circle().fill(Color.black.opacity(0.55)))
                .overlay(Circle().stroke(Color.white.opacity(0.5), lineWidth: 1))
        }
        .accessibilityLabel(L("zoom"))
    }

    private var permissionPanel: some View {
        ZStack {
            Color(red: 0.063, green: 0.078, blue: 0.094).ignoresSafeArea()
            VStack(spacing: 20) {
                Image(systemName: "camera.viewfinder")
                    .font(.system(size: 54))
                    .foregroundColor(.white.opacity(0.8))
                Text(model.cameraError ? L("camera_error")
                     : model.permission == .denied ? L("permission_denied") : L("permission_needed"))
                    .font(.system(size: 18))
                    .foregroundColor(.white)
                    .multilineTextAlignment(.center)
                if !model.cameraError {
                    Button {
                        if model.permission == .denied { model.openSettings() } else { model.requestAccess() }
                    } label: {
                        Text(model.permission == .denied ? L("open_settings") : L("grant_permission"))
                            .font(.system(size: 17, weight: .semibold))
                            .padding(.horizontal, 22).padding(.vertical, 12)
                            .background(Capsule().fill(Color.accentColor))
                            .foregroundColor(.white)
                    }
                }
            }
            .padding(32)
        }
    }

    private func showToast(_ s: String) {
        toastToken += 1
        let token = toastToken
        withAnimation { toast = s }
        DispatchQueue.main.asyncAfter(deadline: .now() + 2.5) {
            if token == toastToken { withAnimation { toast = nil } }
        }
    }
}
