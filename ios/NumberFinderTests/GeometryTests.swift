import XCTest
import CoreGraphics
import ImageIO

final class GeometryTests: XCTestCase {

    private let all: [CGImagePropertyOrientation] = [.up, .upMirrored, .down, .downMirrored, .left, .leftMirrored, .right, .rightMirrored]

    private func assertPoint(_ a: CGPoint, _ b: CGPoint, _ msg: String = "", file: StaticString = #filePath, line: UInt = #line) {
        XCTAssertEqual(a.x, b.x, accuracy: 1e-6, msg, file: file, line: line)
        XCTAssertEqual(a.y, b.y, accuracy: 1e-6, msg, file: file, line: line)
    }

    func testRoundTripAllOrientations() {
        let pts = [CGPoint(x: 0.1, y: 0.2), CGPoint(x: 0.9, y: 0.35), CGPoint(x: 0.5, y: 0.5), CGPoint(x: 0, y: 1)]
        for o in all {
            for p in pts {
                assertPoint(Geometry.uprightToBuffer(Geometry.bufferToUpright(p, orientation: o), orientation: o), p, "\(o.rawValue)")
                assertPoint(Geometry.bufferToUpright(Geometry.uprightToBuffer(p, orientation: o), orientation: o), p, "\(o.rawValue)")
            }
        }
    }

    /// The buffer's (0,0) corner and its first row must land where EXIF says for every orientation.
    func testCornersFollowExifSemantics() {
        // buffer top-left corner -> upright position
        let expectedTopLeft: [CGImagePropertyOrientation: CGPoint] = [
            .up: CGPoint(x: 0, y: 0), .upMirrored: CGPoint(x: 1, y: 0),
            .down: CGPoint(x: 1, y: 1), .downMirrored: CGPoint(x: 0, y: 1),
            .right: CGPoint(x: 1, y: 0),      // rotate 90° CW: row 0 goes to the right side, column 0 to the top
            .left: CGPoint(x: 0, y: 1),       // rotate 90° CCW: row 0 goes to the left side, column 0 to the bottom
            .leftMirrored: CGPoint(x: 0, y: 0), .rightMirrored: CGPoint(x: 1, y: 1),
        ]
        for o in all { assertPoint(Geometry.bufferToUpright(.zero, orientation: o), expectedTopLeft[o]!, "\(o.rawValue)") }
        // for .right a step along the buffer's first row (x) moves down the right edge of the upright picture
        assertPoint(Geometry.bufferToUpright(CGPoint(x: 0.25, y: 0), orientation: .right), CGPoint(x: 1, y: 0.25))
    }

    /// Back camera in portrait: AVFoundation's documented tap->focus conversion is (x, y) = (tapY/h, 1 - tapX/w).
    func testPortraitBackCameraMatchesAVFoundationConvention() {
        let tap = CGPoint(x: 0.2, y: 0.7)   // upright normalised
        assertPoint(Geometry.uprightToBuffer(tap, orientation: .right), CGPoint(x: 0.7, y: 0.8))
    }

    func testUprightSize() {
        let b = CGSize(width: 3840, height: 2160)
        XCTAssertEqual(Geometry.uprightSize(buffer: b, orientation: .right), CGSize(width: 2160, height: 3840))
        XCTAssertEqual(Geometry.uprightSize(buffer: b, orientation: .left), CGSize(width: 2160, height: 3840))
        XCTAssertEqual(Geometry.uprightSize(buffer: b, orientation: .up), b)
        XCTAssertEqual(Geometry.uprightSize(buffer: b, orientation: .down), b)
    }

    func testVisionFlipsY() {
        assertPoint(Geometry.visionToUpright(CGPoint(x: 0.3, y: 0.9)), CGPoint(x: 0.3, y: 0.1))
        // Vision's "top" corners have the larger y; after the flip they are above the bottom ones.
        let q = Geometry.visionQuadToUpright(topLeft: CGPoint(x: 0.4, y: 0.6), topRight: CGPoint(x: 0.6, y: 0.6),
                                             bottomRight: CGPoint(x: 0.6, y: 0.55), bottomLeft: CGPoint(x: 0.4, y: 0.55))
        XCTAssertLessThan(q.tl.y, q.bl.y)
        XCTAssertEqual(q.minY, 0.4, accuracy: 1e-6)
        XCTAssertEqual(q.maxY, 0.45, accuracy: 1e-6)
    }

    func testAspectFillCropsSides() {
        // 2160x3840 (9:16) picture on a 390x844 phone screen (taller than 9:16): height fits, sides are cropped.
        let img = CGSize(width: 2160, height: 3840), view = CGSize(width: 390, height: 844)
        let scale = 844.0 / 3840.0
        let w = 2160.0 * scale
        assertPoint(Geometry.uprightToView(CGPoint(x: 0.5, y: 0.5), imageSize: img, viewSize: view), CGPoint(x: 195, y: 422))
        assertPoint(Geometry.uprightToView(CGPoint(x: 0, y: 0), imageSize: img, viewSize: view), CGPoint(x: (390 - w) / 2, y: 0))
        assertPoint(Geometry.uprightToView(CGPoint(x: 1, y: 1), imageSize: img, viewSize: view), CGPoint(x: (390 + w) / 2, y: 844))
        let p = CGPoint(x: 0.37, y: 0.81)
        assertPoint(Geometry.viewToUpright(Geometry.uprightToView(p, imageSize: img, viewSize: view), imageSize: img, viewSize: view), p)
    }

    func testAspectFillCropsTopBottom() {
        // 3:4 picture in a wide view: width fits, top/bottom cropped.
        let img = CGSize(width: 300, height: 400), view = CGSize(width: 600, height: 600)
        assertPoint(Geometry.uprightToView(CGPoint(x: 0, y: 0), imageSize: img, viewSize: view), CGPoint(x: 0, y: -100))
        assertPoint(Geometry.uprightToView(CGPoint(x: 1, y: 1), imageSize: img, viewSize: view), CGPoint(x: 600, y: 700))
    }

    /// Regression for the Android 1.0.0 bug: horizontal text in portrait must give a wide, flat box, at the right place.
    func testHorizontalLabelStaysWideInPortrait() {
        // A label "6491" in the upper-left quarter of the upright picture, as Vision reports it (bottom-left origin).
        let q = Geometry.visionQuadToUpright(topLeft: CGPoint(x: 0.10, y: 0.80), topRight: CGPoint(x: 0.40, y: 0.80),
                                             bottomRight: CGPoint(x: 0.40, y: 0.76), bottomLeft: CGPoint(x: 0.10, y: 0.76))
        let img = CGSize(width: 2160, height: 3840), view = CGSize(width: 390, height: 844)
        let v = Geometry.uprightQuadToView(q, imageSize: img, viewSize: view)
        XCTAssertGreaterThan(v.maxX - v.minX, 3 * (v.maxY - v.minY))   // wide, not tall
        XCTAssertLessThan(v.center.x, view.width / 2)                   // left half
        XCTAssertLessThan(v.center.y, view.height / 2)                  // upper half
        XCTAssertEqual(v.minY, 0.20 * 844, accuracy: 1e-6)
    }

    /// Full pipeline consistency: a point found in the raw buffer (no orientation given to Vision) must land on the same
    /// view point as the one found in the upright picture (orientation given to Vision), for every orientation.
    func testBufferAndUprightPipelinesAgree() {
        let view = CGSize(width: 390, height: 844)
        let buffer = CGSize(width: 3840, height: 2160)
        for o in all {
            let img = Geometry.uprightSize(buffer: buffer, orientation: o)
            let upright = CGPoint(x: 0.3, y: 0.6)
            let viaUpright = Geometry.uprightToView(upright, imageSize: img, viewSize: view)
            let inBuffer = Geometry.uprightToBuffer(upright, orientation: o)
            let viaBuffer = Geometry.uprightToView(Geometry.bufferToUpright(inBuffer, orientation: o), imageSize: img, viewSize: view)
            assertPoint(viaUpright, viaBuffer, "\(o.rawValue)")
        }
    }
}
