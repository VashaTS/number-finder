import CoreGraphics
import ImageIO

/// A quadrilateral (corners in reading order: top-left, top-right, bottom-right, bottom-left of the text).
struct Quad: Equatable {
    var tl: CGPoint
    var tr: CGPoint
    var br: CGPoint
    var bl: CGPoint

    static func ofRect(_ l: CGFloat, _ t: CGFloat, _ r: CGFloat, _ b: CGFloat) -> Quad {
        Quad(tl: CGPoint(x: l, y: t), tr: CGPoint(x: r, y: t), br: CGPoint(x: r, y: b), bl: CGPoint(x: l, y: b))
    }

    var points: [CGPoint] { [tl, tr, br, bl] }
    var minX: CGFloat { points.map(\.x).min()! }
    var maxX: CGFloat { points.map(\.x).max()! }
    var minY: CGFloat { points.map(\.y).min()! }
    var maxY: CGFloat { points.map(\.y).max()! }
    var center: CGPoint { CGPoint(x: (tl.x + tr.x + br.x + bl.x) / 4, y: (tl.y + tr.y + br.y + bl.y) / 4) }

    func map(_ f: (CGPoint) -> CGPoint) -> Quad { Quad(tl: f(tl), tr: f(tr), br: f(br), bl: f(bl)) }
}

/// Coordinate conversions between the camera buffer, the upright picture, Vision results and the on-screen preview.
///
/// Spaces used (all "normalised" ones are 0...1):
///  * **buffer**: the raw camera pixel buffer, top-left origin (same as AVFoundation "capture device points",
///    which for the back camera is landscape with the home side on the right).
///  * **upright**: the picture as the user sees it (portrait), top-left origin.
///  * **vision**: what Vision returns when the request handler was given the orientation: the *upright* picture
///    but with a bottom-left origin.
///  * **view**: points in the preview view, which shows the upright picture with aspect-fill (resizeAspectFill).
enum Geometry {

    /// Vision (bottom-left origin) -> upright normalised, top-left origin.
    static func visionToUpright(_ p: CGPoint) -> CGPoint { CGPoint(x: p.x, y: 1 - p.y) }

    /// Size of the upright picture for a buffer of size [buffer] displayed with orientation [o].
    static func uprightSize(buffer: CGSize, orientation o: CGImagePropertyOrientation) -> CGSize {
        switch o {
        case .left, .right, .leftMirrored, .rightMirrored: return CGSize(width: buffer.height, height: buffer.width)
        default: return buffer
        }
    }

    /// Buffer normalised point -> upright normalised point. [o] says how the buffer must be transformed to look upright
    /// (EXIF semantics, e.g. `.right` = rotate 90° clockwise, the usual value for the back camera in portrait).
    static func bufferToUpright(_ p: CGPoint, orientation o: CGImagePropertyOrientation) -> CGPoint {
        let x = p.x, y = p.y
        switch o {
        case .up: return CGPoint(x: x, y: y)
        case .upMirrored: return CGPoint(x: 1 - x, y: y)
        case .down: return CGPoint(x: 1 - x, y: 1 - y)
        case .downMirrored: return CGPoint(x: x, y: 1 - y)
        case .right: return CGPoint(x: 1 - y, y: x)
        case .left: return CGPoint(x: y, y: 1 - x)
        case .leftMirrored: return CGPoint(x: y, y: x)
        case .rightMirrored: return CGPoint(x: 1 - y, y: 1 - x)
        @unknown default: return p
        }
    }

    /// Inverse of [bufferToUpright].
    static func uprightToBuffer(_ p: CGPoint, orientation o: CGImagePropertyOrientation) -> CGPoint {
        let u = p.x, v = p.y
        switch o {
        case .up: return CGPoint(x: u, y: v)
        case .upMirrored: return CGPoint(x: 1 - u, y: v)
        case .down: return CGPoint(x: 1 - u, y: 1 - v)
        case .downMirrored: return CGPoint(x: u, y: 1 - v)
        case .right: return CGPoint(x: v, y: 1 - u)
        case .left: return CGPoint(x: 1 - v, y: u)
        case .leftMirrored: return CGPoint(x: v, y: u)
        case .rightMirrored: return CGPoint(x: 1 - v, y: 1 - u)
        @unknown default: return p
        }
    }

    /// Upright normalised point -> view point, for a preview that shows a picture of [imageSize] with aspect-fill
    /// (scaled to cover the view, centred, overflow cropped) in a view of [viewSize].
    static func uprightToView(_ p: CGPoint, imageSize: CGSize, viewSize: CGSize) -> CGPoint {
        guard imageSize.width > 0, imageSize.height > 0 else { return .zero }
        let scale = max(viewSize.width / imageSize.width, viewSize.height / imageSize.height)
        let w = imageSize.width * scale, h = imageSize.height * scale
        let ox = (viewSize.width - w) / 2, oy = (viewSize.height - h) / 2
        return CGPoint(x: ox + p.x * w, y: oy + p.y * h)
    }

    /// Inverse of [uprightToView].
    static func viewToUpright(_ p: CGPoint, imageSize: CGSize, viewSize: CGSize) -> CGPoint {
        guard imageSize.width > 0, imageSize.height > 0 else { return .zero }
        let scale = max(viewSize.width / imageSize.width, viewSize.height / imageSize.height)
        let w = imageSize.width * scale, h = imageSize.height * scale
        let ox = (viewSize.width - w) / 2, oy = (viewSize.height - h) / 2
        return CGPoint(x: (p.x - ox) / w, y: (p.y - oy) / h)
    }

    /// Vision corner points (bottom-left origin, upright because the orientation was passed to Vision) -> upright quad.
    static func visionQuadToUpright(topLeft: CGPoint, topRight: CGPoint, bottomRight: CGPoint, bottomLeft: CGPoint) -> Quad {
        Quad(tl: visionToUpright(topLeft), tr: visionToUpright(topRight),
             br: visionToUpright(bottomRight), bl: visionToUpright(bottomLeft))
    }

    /// Upright normalised quad -> view quad.
    static func uprightQuadToView(_ q: Quad, imageSize: CGSize, viewSize: CGSize) -> Quad {
        q.map { uprightToView($0, imageSize: imageSize, viewSize: viewSize) }
    }
}
