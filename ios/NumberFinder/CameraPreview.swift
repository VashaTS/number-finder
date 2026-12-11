import AVFoundation
import SwiftUI
import UIKit

/// Full-screen live preview (aspect-fill, portrait) with tap-to-focus and pinch-to-zoom.
struct CameraPreview: UIViewRepresentable {
    let model: CameraModel

    func makeUIView(context: Context) -> PreviewUIView {
        let v = PreviewUIView()
        v.backgroundColor = .black
        v.previewLayer.session = model.session
        v.previewLayer.videoGravity = .resizeAspectFill
        model.previewLayer = v.previewLayer
        let tap = UITapGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.tap(_:)))
        let pinch = UIPinchGestureRecognizer(target: context.coordinator, action: #selector(Coordinator.pinch(_:)))
        v.addGestureRecognizer(tap)
        v.addGestureRecognizer(pinch)
        return v
    }

    func updateUIView(_ uiView: PreviewUIView, context: Context) {}

    func makeCoordinator() -> Coordinator { Coordinator(model: model) }

    final class Coordinator: NSObject {
        let model: CameraModel
        init(model: CameraModel) { self.model = model }

        @objc func tap(_ g: UITapGestureRecognizer) {
            guard let v = g.view as? PreviewUIView else { return }
            UIApplication.shared.sendAction(#selector(UIResponder.resignFirstResponder), to: nil, from: nil, for: nil)
            let p = g.location(in: v)
            model.focus(atLayerPoint: p)
            v.showFocusRing(at: p)
        }

        @objc func pinch(_ g: UIPinchGestureRecognizer) {
            switch g.state {
            case .began: model.pinchBegan()
            case .changed: model.pinchChanged(scale: g.scale)
            default: break
            }
        }
    }
}

final class PreviewUIView: UIView {
    override class var layerClass: AnyClass { AVCaptureVideoPreviewLayer.self }
    var previewLayer: AVCaptureVideoPreviewLayer { layer as! AVCaptureVideoPreviewLayer }

    override func layoutSubviews() {
        super.layoutSubviews()
        // The app is portrait-only; make sure the preview shows the picture upright.
        if let c = previewLayer.connection {
            if #available(iOS 17.0, *) {
                if c.isVideoRotationAngleSupported(90) { c.videoRotationAngle = 90 }
            } else if c.isVideoOrientationSupported {
                c.videoOrientation = .portrait
            }
        }
    }

    func showFocusRing(at p: CGPoint) {
        let ring = UIView(frame: CGRect(x: 0, y: 0, width: 70, height: 70))
        ring.center = p
        ring.layer.borderColor = UIColor.systemYellow.cgColor
        ring.layer.borderWidth = 1.5
        ring.layer.cornerRadius = 35
        ring.isUserInteractionEnabled = false
        addSubview(ring)
        ring.transform = CGAffineTransform(scaleX: 1.4, y: 1.4)
        UIView.animate(withDuration: 0.2, animations: { ring.transform = .identity }) { _ in
            UIView.animate(withDuration: 0.4, delay: 0.6, options: [], animations: { ring.alpha = 0 }) { _ in ring.removeFromSuperview() }
        }
    }
}
