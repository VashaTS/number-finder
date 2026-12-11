import AVFoundation
import QuartzCore
import SwiftUI
import UIKit

/// Owns the capture session, runs OCR on frames and publishes what the UI draws.
final class CameraModel: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate {

    enum Permission { case unknown, notDetermined, authorized, denied }

    @Published var permission: Permission = .unknown
    @Published var cameraError = false
    /// Matches currently drawn (after smoothing), upright normalised coordinates.
    @Published private(set) var displayed: [Match] = []
    @Published private(set) var debugLines: [OcrDebugLine] = []
    @Published private(set) var uprightSize = CGSize(width: 2160, height: 3840)
    @Published private(set) var debugInfo = ""
    @Published private(set) var zoomLabel = "1×"
    @Published private(set) var torchOn = false
    @Published private(set) var query = ""
    @Published var debugOn = false {
        didSet {
            lock.lock(); lockedDebug = debugOn; lock.unlock()
            if !debugOn { debugLines = []; debugInfo = "" }
        }
    }

    let session = AVCaptureSession()
    weak var previewLayer: AVCaptureVideoPreviewLayer?

    /// Back camera, phone held in portrait: the buffer must be rotated 90° clockwise to be upright.
    /// The buffer is left in its native landscape orientation (rotating 4K frames costs time); Vision gets this instead.
    private let orientation: CGImagePropertyOrientation = .right

    private let sessionQueue = DispatchQueue(label: "numberfinder.session")
    private let videoQueue = DispatchQueue(label: "numberfinder.video", qos: .userInitiated)
    private var device: AVCaptureDevice?
    private var configured = false
    private var requestingAccess = false

    private let lock = NSLock()
    private var lockedQuery = ""
    private var lockedDebug = false

    private let smoother = MatchSmoother<Match>(holdMs: 800)

    /// Device zoom factor that corresponds to "1×" for the user (the wide lens). On triple / dual-wide virtual cameras
    /// factor 1.0 is the ultra-wide, and the wide lens starts at the first switch-over factor (usually 2.0).
    private var zoomBase: CGFloat = 1
    private var displayZoom: CGFloat = 1
    private var pinchStartZoom: CGFloat = 1
    private let zoomSteps: [CGFloat] = [1, 2, 3, 5]
    private var zoomStepIndex = 0
    private var focusResetWork: DispatchWorkItem?

    // MARK: - Query

    func setQuery(_ q: String) {
        let digits = DigitMatcher.normalizeQuery(q)
        guard digits != query else { return }
        query = digits
        lock.lock(); lockedQuery = digits; lock.unlock()
        smoother.reset()
        displayed = []
    }

    // MARK: - Permission & lifecycle

    func checkPermission() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            permission = .authorized
            start()
        case .notDetermined:
            permission = .notDetermined
            requestAccess()
        default:
            permission = .denied
        }
    }

    func requestAccess() {
        guard !requestingAccess else { return }
        requestingAccess = true
        AVCaptureDevice.requestAccess(for: .video) { granted in
            DispatchQueue.main.async {
                self.requestingAccess = false
                self.permission = granted ? .authorized : .denied
                if granted { self.start() }
            }
        }
    }

    func openSettings() {
        if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
    }

    func start() {
        UIApplication.shared.isIdleTimerDisabled = true
        sessionQueue.async {
            if !self.configured {
                self.configured = true
                if !self.configure() {
                    DispatchQueue.main.async { self.cameraError = true }
                    return
                }
            }
            if self.device != nil && !self.session.isRunning { self.session.startRunning() }
        }
    }

    func stop() {
        UIApplication.shared.isIdleTimerDisabled = false
        torchOn = false
        sessionQueue.async {
            if self.session.isRunning { self.session.stopRunning() }
        }
    }

    private func configure() -> Bool {
        let types: [AVCaptureDevice.DeviceType] = [.builtInTripleCamera, .builtInDualWideCamera, .builtInDualCamera, .builtInWideAngleCamera]
        let discovery = AVCaptureDevice.DiscoverySession(deviceTypes: types, mediaType: .video, position: .back)
        guard let dev = types.lazy.compactMap({ t in discovery.devices.first { $0.deviceType == t } }).first,
              let input = try? AVCaptureDeviceInput(device: dev) else { return false }

        session.beginConfiguration()
        defer { session.commitConfiguration() }
        guard session.canAddInput(input) else { return false }
        session.addInput(input)

        // High resolution so small labels are readable; fall back on older devices.
        for preset in [AVCaptureSession.Preset.hd4K3840x2160, .hd1920x1080, .high] where session.canSetSessionPreset(preset) {
            session.sessionPreset = preset
            break
        }

        let output = AVCaptureVideoDataOutput()
        output.alwaysDiscardsLateVideoFrames = true   // frames arriving while OCR is busy are dropped
        output.videoSettings = [kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarFullRange]
        output.setSampleBufferDelegate(self, queue: videoQueue)
        guard session.canAddOutput(output) else { return false }
        session.addOutput(output)

        do {
            try dev.lockForConfiguration()
            if dev.isFocusModeSupported(.continuousAutoFocus) { dev.focusMode = .continuousAutoFocus }
            if dev.isSmoothAutoFocusSupported { dev.isSmoothAutoFocusEnabled = false }
            if dev.isExposureModeSupported(.continuousAutoExposure) { dev.exposureMode = .continuousAutoExposure }
            if dev.deviceType == .builtInTripleCamera || dev.deviceType == .builtInDualWideCamera,
               let first = dev.virtualDeviceSwitchOverVideoZoomFactors.first {
                zoomBase = CGFloat(truncating: first)
            }
            dev.videoZoomFactor = max(dev.minAvailableVideoZoomFactor, min(zoomBase, dev.maxAvailableVideoZoomFactor))
            dev.unlockForConfiguration()
        } catch {
            // keep defaults
        }
        device = dev
        return true
    }

    // MARK: - Controls

    var hasTorch: Bool { device?.hasTorch ?? false }

    /// Returns false when the device has no torch.
    @discardableResult
    func toggleTorch() -> Bool {
        guard let d = device, d.hasTorch else { return false }
        let on = !torchOn
        torchOn = on
        sessionQueue.async {
            do {
                try d.lockForConfiguration()
                if on, d.isTorchModeSupported(.on) { try d.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel) }
                else { d.torchMode = .off }
                d.unlockForConfiguration()
            } catch {}
        }
        return true
    }

    func cycleZoom() {
        zoomStepIndex = (zoomStepIndex + 1) % zoomSteps.count
        setZoom(zoomSteps[zoomStepIndex])
    }

    func pinchBegan() { pinchStartZoom = displayZoom }
    func pinchChanged(scale: CGFloat) { setZoom(pinchStartZoom * scale) }

    /// `ratio` is the zoom the user sees (1× = wide lens).
    func setZoom(_ ratio: CGFloat) {
        guard let d = device else { return }
        let minR = d.minAvailableVideoZoomFactor / zoomBase
        let maxR = min(d.maxAvailableVideoZoomFactor / zoomBase, 8)
        let r = min(max(ratio, minR), maxR)
        displayZoom = r
        let rest = r.truncatingRemainder(dividingBy: 1)
        zoomLabel = (r >= 10 || rest < 0.05 || rest > 0.95) ? "\(Int(r.rounded()))×" : String(format: "%.1f×", Double(r))
        let factor = r * zoomBase
        sessionQueue.async {
            do {
                try d.lockForConfiguration()
                d.videoZoomFactor = max(d.minAvailableVideoZoomFactor, min(factor, d.maxAvailableVideoZoomFactor))
                d.unlockForConfiguration()
            } catch {}
        }
    }

    /// Tap to focus at a point of the preview layer; returns to centre-weighted continuous focus after 3 s.
    func focus(atLayerPoint p: CGPoint) {
        guard let d = device, let layer = previewLayer else { return }
        let devicePoint = layer.captureDevicePointConverted(fromLayerPoint: p)
        setFocus(d, point: devicePoint)
        focusResetWork?.cancel()
        let work = DispatchWorkItem { [weak self] in self?.setFocus(d, point: CGPoint(x: 0.5, y: 0.5)) }
        focusResetWork = work
        DispatchQueue.main.asyncAfter(deadline: .now() + 3, execute: work)
    }

    private func setFocus(_ d: AVCaptureDevice, point: CGPoint) {
        sessionQueue.async {
            do {
                try d.lockForConfiguration()
                if d.isFocusPointOfInterestSupported { d.focusPointOfInterest = point }
                if d.isFocusModeSupported(.continuousAutoFocus) { d.focusMode = .continuousAutoFocus }
                else if d.isFocusModeSupported(.autoFocus) { d.focusMode = .autoFocus }
                if d.isExposurePointOfInterestSupported { d.exposurePointOfInterest = point }
                if d.isExposureModeSupported(.continuousAutoExposure) { d.exposureMode = .continuousAutoExposure }
                d.unlockForConfiguration()
            } catch {}
        }
    }

    // MARK: - Frames

    func captureOutput(_ output: AVCaptureOutput, didOutput sampleBuffer: CMSampleBuffer, from connection: AVCaptureConnection) {
        lock.lock(); let q = lockedQuery; let dbg = lockedDebug; lock.unlock()
        if q.isEmpty && !dbg { return }   // nothing to look for: save battery
        guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer),
              let result = VisionOCR.analyze(pixelBuffer: pb, orientation: orientation, query: q, collectDebug: dbg)
        else { return }
        DispatchQueue.main.async { self.apply(result) }
    }

    private func apply(_ r: FrameResult) {
        guard r.query == query else { return }   // result for an old query
        uprightSize = r.uprightSize
        let now = Int64(CACurrentMediaTime() * 1000)
        displayed = smoother.update(now: now, matches: r.matches)
        if debugOn {
            debugLines = r.debugLines
            debugInfo = makeDebugInfo(r)
        }
    }

    private func makeDebugInfo(_ r: FrameResult) -> String {
        var s = "OCR buffer \(Int(r.bufferSize.width))x\(Int(r.bufferSize.height))  orient=.right(\(r.orientation.rawValue))  "
        s += "upright=\(Int(r.uprightSize.width))x\(Int(r.uprightSize.height))\n"
        s += String(format: "OCR %.0f ms  lines=%d  matches=%d  zoom=%@ (factor %.2f)\n",
                    r.ocrMs, r.debugLines.count, r.matches.count, zoomLabel, Double(displayZoom * zoomBase))
        if let layer = previewLayer {
            // Self-check of the coordinate mapping: our aspect-fill math vs AVFoundation's own conversion.
            let size = layer.bounds.size
            var worst: CGFloat = 0
            for p in [CGPoint(x: 0.2, y: 0.2), CGPoint(x: 0.8, y: 0.3), CGPoint(x: 0.5, y: 0.9)] {
                let ours = Geometry.uprightToView(p, imageSize: r.uprightSize, viewSize: size)
                let theirs = layer.layerPointConverted(fromCaptureDevicePoint: Geometry.uprightToBuffer(p, orientation: r.orientation))
                worst = max(worst, hypot(ours.x - theirs.x, ours.y - theirs.y))
            }
            s += String(format: "view=%.0fx%.0f  mapper=aspect-fill math, AVF check Δ=%.1f pt", Double(size.width), Double(size.height), Double(worst))
        }
        return s
    }
}
