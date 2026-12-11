import AVFoundation
import CoreImage
import QuartzCore
import SwiftUI
import UIKit

/// Owns the capture session, runs OCR on frames and publishes what the UI draws.
final class CameraModel: NSObject, ObservableObject, AVCaptureVideoDataOutputSampleBufferDelegate, AVCapturePhotoCaptureDelegate {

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
            if scan != nil { rerenderScan() }
        }
    }

    // MARK: scan (high-detail photo) state
    enum ScanPhase: Equatable { case idle, capturing, scanning(Int, Int) }
    @Published private(set) var scanPhase: ScanPhase = .idle
    /// The frozen, scanned photo; non-nil while the photo result is shown.
    @Published private(set) var scan: ScanData?
    @Published private(set) var scanImage: UIImage?
    @Published private(set) var scanMatchCount = 0
    @Published var autoOn = false {
        didSet { lock.lock(); lockedAuto = autoOn; lock.unlock() }
    }
    /// Set when a scan fails; the view shows a toast and clears it.
    @Published var scanError: String?

    let session = AVCaptureSession()
    private let photoOutput = AVCapturePhotoOutput()
    private let scanQueue = DispatchQueue(label: "numberfinder.scan", qos: .userInitiated)
    private let ciContext = CIContext()
    private var autoTimer: Timer?
    private var autoBusy = false
    private var lockedPaused = false
    private var lockedAuto = false
    private var lockedGrab = false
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
        if scan != nil { rerenderScan() }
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
                self.configurePhotoDimensions()
            }
            if self.device != nil && !self.session.isRunning { self.session.startRunning() }
        }
    }

    func stop() {
        UIApplication.shared.isIdleTimerDisabled = false
        autoOn = false
        stopAutoTimer()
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

        if session.canAddOutput(photoOutput) {
            session.addOutput(photoOutput)
            if #available(iOS 16.0, *) {} else { photoOutput.isHighResolutionCaptureEnabled = true }
            photoOutput.maxPhotoQualityPrioritization = .quality
            if let c = photoOutput.connection(with: .video) {
                if #available(iOS 17.0, *) {
                    if c.isVideoRotationAngleSupported(90) { c.videoRotationAngle = 90 }
                } else if c.isVideoOrientationSupported {
                    c.videoOrientation = .portrait
                }
            }
        }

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

    /// After the session configuration is committed (the active format is final): biggest still up to ~12 MP
    /// (48 MP would only make the tiled scan slow).
    private func configurePhotoDimensions() {
        guard #available(iOS 16.0, *), let dev = device, session.outputs.contains(photoOutput) else { return }
        let dims = dev.activeFormat.supportedMaxPhotoDimensions
        func px(_ d: CMVideoDimensions) -> Int { Int(d.width) * Int(d.height) }
        if let best = dims.filter({ px($0) <= 12_600_000 }).max(by: { px($0) < px($1) }) ?? dims.min(by: { px($0) < px($1) }) {
            photoOutput.maxPhotoDimensions = best
        }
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
        lock.lock()
        let q = lockedQuery, dbg = lockedDebug, paused = lockedPaused, grab = lockedGrab
        lockedGrab = false
        lock.unlock()
        if grab, let pb = CMSampleBufferGetImageBuffer(sampleBuffer) {
            // AUTO: silent scan of the current 4K video frame (no shutter sound every 2 s)
            let ci = CIImage(cvPixelBuffer: pb)
            if let cg = ciContext.createCGImage(ci, from: ci.extent) {
                scanQueue.async { self.runScan(raw: cg, orientation: self.orientation, query: q, auto: true) }
            } else {
                DispatchQueue.main.async { self.autoBusy = false }
            }
        }
        if paused || (q.isEmpty && !dbg) { return }   // photo shown / nothing to look for: save battery
        guard let pb = CMSampleBufferGetImageBuffer(sampleBuffer),
              let result = VisionOCR.analyze(pixelBuffer: pb, orientation: orientation, query: q, collectDebug: dbg)
        else { return }
        DispatchQueue.main.async { self.apply(result) }
    }

    private func apply(_ r: FrameResult) {
        guard r.query == query, scan == nil else { return }   // result for an old query / photo shown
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

    // MARK: - SCAN: high-detail photo + tiled OCR

    /// Takes a full-quality photo and scans it in tiles. Returns false if no number has been typed.
    @discardableResult
    func startScan() -> Bool {
        guard !query.isEmpty else { return false }
        guard scanPhase == .idle, device != nil else { return true }
        scanPhase = .capturing
        setPaused(true)
        let settings: AVCapturePhotoSettings
        if photoOutput.availablePhotoCodecTypes.contains(.hevc) {
            settings = AVCapturePhotoSettings(format: [AVVideoCodecKey: AVVideoCodecType.hevc])
        } else {
            settings = AVCapturePhotoSettings()
        }
        if #available(iOS 16.0, *) {
            settings.maxPhotoDimensions = photoOutput.maxPhotoDimensions
        } else {
            settings.isHighResolutionPhotoEnabled = photoOutput.isHighResolutionCaptureEnabled
        }
        settings.photoQualityPrioritization = photoOutput.maxPhotoQualityPrioritization
        settings.flashMode = .off
        sessionQueue.async {
            guard self.session.isRunning, self.session.outputs.contains(self.photoOutput) else {
                DispatchQueue.main.async { self.scanFailed() }
                return
            }
            self.photoOutput.capturePhoto(with: settings, delegate: self)
        }
        return true
    }

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        guard error == nil, let cg = photo.cgImageRepresentation() else {
            DispatchQueue.main.async { self.scanFailed() }
            return
        }
        let raw = (photo.metadata[kCGImagePropertyOrientation as String] as? NSNumber)?.uint32Value
        let o = raw.flatMap { CGImagePropertyOrientation(rawValue: $0) } ?? .right
        lock.lock(); let q = lockedQuery; lock.unlock()
        scanQueue.async { self.runScan(raw: cg, orientation: o, query: q, auto: false) }
    }

    /// Runs on scanQueue.
    private func runScan(raw: CGImage, orientation o: CGImagePropertyOrientation, query q: String, auto: Bool) {
        let data = ScanRunner.scan(raw: raw, orientation: o, progress: { done, total in
            if !auto { DispatchQueue.main.async { self.scanPhase = .scanning(done, total) } }
        }, cancelled: { false })
        guard let data else {
            DispatchQueue.main.async { if auto { self.autoBusy = false } else { self.scanFailed() } }
            return
        }
        let matches = data.matches(for: q)
        if auto && matches.isEmpty {
            DispatchQueue.main.async { self.autoBusy = false }
            return
        }
        DispatchQueue.main.async {
            self.autoBusy = false
            if auto {
                guard self.scan == nil, self.scanPhase == .idle, self.autoOn else { return }
                self.setPaused(true)
                UINotificationFeedbackGenerator().notificationOccurred(.success)
            }
            self.scanPhase = .idle
            self.scan = data
            self.rerenderScan()
        }
    }

    private func scanFailed() {
        scanPhase = .idle
        setPaused(false)
        scanError = L("scan_failed")
    }

    /// Re-matches the current query on the frozen photo and redraws it (off the main thread).
    func rerenderScan() {
        guard let data = scan else { return }
        let q = query, dbg = debugOn
        scanQueue.async {
            let m = data.matches(for: q)
            let img = data.render(matches: m, debugLines: dbg ? data.lines() : [])
            DispatchQueue.main.async {
                guard self.scan === data else { return }
                self.scanImage = img
                self.scanMatchCount = m.count
            }
        }
    }

    /// Back to the live camera.
    func closeScan() {
        scan = nil
        scanImage = nil
        scanMatchCount = 0
        smoother.reset()
        displayed = []
        setPaused(false)
    }

    private func setPaused(_ p: Bool) {
        lock.lock(); lockedPaused = p; lock.unlock()
    }

    // MARK: - AUTO: scan the live frame every ~2 s, freeze + vibrate on a match

    func setAuto(_ on: Bool) {
        autoOn = on
        autoBusy = false
        if on { startAutoTimer() } else { stopAutoTimer() }
    }

    private func startAutoTimer() {
        stopAutoTimer()
        autoTimer = Timer.scheduledTimer(withTimeInterval: 2.0, repeats: true) { [weak self] _ in self?.autoTick() }
    }

    private func stopAutoTimer() {
        autoTimer?.invalidate()
        autoTimer = nil
    }

    private func autoTick() {
        guard autoOn, !autoBusy, scan == nil, scanPhase == .idle, !query.isEmpty else { return }
        autoBusy = true
        lock.lock(); lockedGrab = true; lock.unlock()
    }
}
