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

            if let img = model.scanImage {
                ZoomableImageView(image: img)
                    .ignoresSafeArea()
            }

            VStack(spacing: 0) {
                topBar
                Spacer()
                if model.scan != nil {
                    VStack(spacing: 10) {
                        counter
                        Button { model.closeScan() } label: { pill(L("live"), filled: true) }
                    }
                    .padding(.bottom, 16)
                } else {
                    VStack(spacing: 10) {
                        counter
                        ZStack {
                            HStack {
                                Button { model.setAuto(!model.autoOn) } label: { pill(model.autoOn ? L("auto_on") : L("auto_off"), filled: model.autoOn) }
                                    .accessibilityLabel(L("auto_scan"))
                                Spacer()
                                zoomButton
                            }
                            Button {
                                fieldFocused = false
                                if !model.startScan() { showToast(L("scan_type_first")) }
                            } label: { pill(L("scan"), filled: true, big: true) }
                        }
                        .padding(.horizontal, 16)
                    }
                    .padding(.bottom, 16)
                }
            }

            if model.scanPhase != .idle {
                VStack(spacing: 14) {
                    ProgressView().progressViewStyle(CircularProgressViewStyle(tint: .white)).scaleEffect(1.4)
                    Text(scanPhaseText).font(.system(size: 16, weight: .semibold)).foregroundColor(.white)
                }
                .padding(28)
                .background(RoundedRectangle(cornerRadius: 18).fill(Color.black.opacity(0.75)))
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
        .onChange(of: model.scanError) { err in
            if let err { showToast(err); model.scanError = nil }
        }
        .onChange(of: model.scan != nil) { shown in
            if shown, let s = model.scan { showToast(String(format: L("photo_hint"), s.tookSeconds)) }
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
        if model.scan != nil {
            let n = model.scanMatchCount
            return n == 0 ? L("count_none_photo") : String(format: L("count_found_photo"), n)
        }
        let n = model.displayed.count
        return n == 0 ? L("count_none") : String(format: L("count_found"), n)
    }

    private var counterHighlighted: Bool {
        model.scan != nil ? model.scanMatchCount > 0 : !model.displayed.isEmpty
    }

    private var scanPhaseText: String {
        switch model.scanPhase {
        case .idle: return ""
        case .capturing: return L("scanning_capture")
        case let .scanning(done, total): return String(format: L("scanning_progress"), done, total)
        }
    }

    private func pill(_ title: String, filled: Bool, big: Bool = false) -> some View {
        Text(title)
            .font(.system(size: big ? 17 : 14, weight: .bold))
            .foregroundColor(.white)
            .padding(.horizontal, big ? 26 : 16)
            .frame(height: big ? 56 : 44)
            .background(Capsule().fill(filled ? Color(red: 0.85, green: 0.12, blue: 0.12) : Color.black.opacity(0.55)))
            .overlay(Capsule().stroke(Color.white.opacity(0.5), lineWidth: 1))
    }

    private var counter: some View {
        Text(counterText)
            .font(.system(size: 16))
            .foregroundColor(.white)
            .padding(.horizontal, 18).padding(.vertical, 8)
            .multilineTextAlignment(.center)
            .background(Capsule().fill(counterHighlighted ? Color.red.opacity(0.85) : Color.black.opacity(0.6)))
            .padding(.horizontal, 16)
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
