import SwiftUI
import UIKit

/// Pinch / double-tap zoomable image (UIScrollView). Keeps the zoom when only the image content changes (same size).
struct ZoomableImageView: UIViewRepresentable {
    let image: UIImage

    func makeUIView(context: Context) -> ZoomScrollView {
        let v = ZoomScrollView()
        v.setImage(image)
        return v
    }

    func updateUIView(_ v: ZoomScrollView, context: Context) { v.setImage(image) }
}

final class ZoomScrollView: UIScrollView, UIScrollViewDelegate {
    private let imageView = UIImageView()
    private var lastBoundsSize: CGSize = .zero

    override init(frame: CGRect) {
        super.init(frame: frame)
        delegate = self
        backgroundColor = .black
        showsHorizontalScrollIndicator = false
        showsVerticalScrollIndicator = false
        contentInsetAdjustmentBehavior = .never
        decelerationRate = .fast
        addSubview(imageView)
        let dt = UITapGestureRecognizer(target: self, action: #selector(doubleTap(_:)))
        dt.numberOfTapsRequired = 2
        addGestureRecognizer(dt)
    }

    required init?(coder: NSCoder) { fatalError() }

    func setImage(_ img: UIImage) {
        let sameSize = imageView.image?.size == img.size
        imageView.image = img
        if !sameSize {
            zoomScale = 1
            imageView.frame = CGRect(origin: .zero, size: img.size)
            contentSize = img.size
            lastBoundsSize = .zero
            setNeedsLayout()
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let img = imageView.image, bounds.width > 0 else { return }
        if bounds.size != lastBoundsSize {
            lastBoundsSize = bounds.size
            let fit = min(bounds.width / img.size.width, bounds.height / img.size.height)
            minimumZoomScale = fit
            maximumZoomScale = max(fit * 8, 1.5)
            zoomScale = fit
        }
        centerImage()
    }

    private func centerImage() {
        let w = imageView.frame.width, h = imageView.frame.height
        let ox = max(0, (bounds.width - w) / 2), oy = max(0, (bounds.height - h) / 2)
        contentInset = UIEdgeInsets(top: oy, left: ox, bottom: oy, right: ox)
    }

    func viewForZooming(in scrollView: UIScrollView) -> UIView? { imageView }
    func scrollViewDidZoom(_ scrollView: UIScrollView) { centerImage() }

    @objc private func doubleTap(_ g: UITapGestureRecognizer) {
        if zoomScale > minimumZoomScale * 1.5 {
            setZoomScale(minimumZoomScale, animated: true)
        } else {
            let p = g.location(in: imageView)
            let target = min(maximumZoomScale, minimumZoomScale * 4)
            let size = CGSize(width: bounds.width / target, height: bounds.height / target)
            zoom(to: CGRect(x: p.x - size.width / 2, y: p.y - size.height / 2, width: size.width, height: size.height), animated: true)
        }
    }
}
