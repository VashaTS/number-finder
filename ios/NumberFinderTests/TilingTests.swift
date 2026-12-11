import XCTest
import CoreGraphics
import ImageIO

/// Port of the Android TilingTest.
final class TilingTests: XCTestCase {

    func testAxisSingleTileWhenSmall() {
        XCTAssertEqual(TileGrid.axis(1000, tile: 1280, overlap: 256).map { [$0.0, $0.1] }, [[0, 1000]])
        XCTAssertEqual(TileGrid.axis(1280, tile: 1280, overlap: 256).map { [$0.0, $0.1] }, [[0, 1280]])
    }

    func testAxisCoversAndOverlaps() {
        for total in [1281, 2000, 3000, 4000, 4608, 6000, 9000] {
            let a = TileGrid.axis(total, tile: 1280, overlap: 256)
            XCTAssertEqual(a.first!.0, 0)
            XCTAssertEqual(a.last!.0 + a.last!.1, total)
            for i in 1..<a.count {
                let overlap = (a[i - 1].0 + a[i - 1].1) - a[i].0
                XCTAssertGreaterThanOrEqual(overlap, 256, "total=\(total)")
                XCTAssertGreaterThan(a[i].0, a[i - 1].0)
            }
            XCTAssertTrue(a.allSatisfy { $0.1 == 1280 })
        }
    }

    func testGridFor12MpPhoto() {
        let t = TileGrid.tiles(width: 4000, height: 3000, tile: 1280, overlap: 256)
        XCTAssertEqual(t.count, 12)
        XCTAssertTrue(t.allSatisfy { $0.x >= 0 && $0.y >= 0 && $0.right <= 4000 && $0.bottom <= 3000 })
        for x in [0, 1279, 1280, 2000, 3999] {
            for y in [0, 1279, 1500, 2999] {
                XCTAssertTrue(t.contains { x >= $0.x && x < $0.right && y >= $0.y && y < $0.bottom }, "(\(x),\(y))")
            }
        }
    }

    func testSmallImageIsOneTile() {
        XCTAssertEqual(TileGrid.tiles(width: 800, height: 600, tile: 1280, overlap: 256), [IRect(x: 0, y: 0, w: 800, h: 600)])
    }

    func testUprightRectToRawMatchesOrientation() {
        // Independent check: map the raw rect's corners back to upright with Geometry.bufferToUpright and compare.
        let rawW = 4000, rawH = 3000
        let all: [CGImagePropertyOrientation] = [.up, .upMirrored, .down, .downMirrored, .left, .leftMirrored, .right, .rightMirrored]
        for o in all {
            let us = Geometry.uprightSize(buffer: CGSize(width: rawW, height: rawH), orientation: o)
            let up = IRect(x: 700, y: 200, w: 1280, h: 900)
            let raw = TileGrid.uprightRectToRaw(up, rawW: rawW, rawH: rawH, orientation: o)
            XCTAssertTrue(raw.x >= 0 && raw.y >= 0 && raw.right <= rawW && raw.bottom <= rawH, "\(o.rawValue)")
            let q = Quad.ofRect(CGFloat(raw.x), CGFloat(raw.y), CGFloat(raw.right), CGFloat(raw.bottom)).map { p in
                let n = Geometry.bufferToUpright(CGPoint(x: p.x / CGFloat(rawW), y: p.y / CGFloat(rawH)), orientation: o)
                return CGPoint(x: n.x * us.width, y: n.y * us.height)
            }
            XCTAssertEqual(q.minX, 700, accuracy: 0.01, "\(o.rawValue)")
            XCTAssertEqual(q.minY, 200, accuracy: 0.01, "\(o.rawValue)")
            XCTAssertEqual(q.maxX, 1980, accuracy: 0.01, "\(o.rawValue)")
            XCTAssertEqual(q.maxY, 1100, accuracy: 0.01, "\(o.rawValue)")
        }
        // the Android formula for rotation 90 (= .right)
        XCTAssertEqual(TileGrid.uprightRectToRaw(IRect(x: 700, y: 200, w: 1280, h: 900), rawW: 4000, rawH: 3000, orientation: .right),
                       IRect(x: 200, y: 3000 - 1980, w: 900, h: 1280))
    }

    // ---- merge ----

    private func line(_ text: String, _ x: CGFloat, _ y: CGFloat, w: CGFloat = 10) -> OcrLine {
        OcrLine(chars: Array(text).enumerated().map { i, c in
            OcrChar(ch: c, box: Quad.ofRect(x + CGFloat(i) * w, y, x + CGFloat(i + 1) * w, y + 20))
        })
    }

    func testTransformLinesScalesAndOffsets() {
        let out = ScanMerger.transformLines([line("64", 10, 5)], sx: 2, sy: 2, ox: 1000, oy: 500)
        XCTAssertEqual(out[0].chars[0].box!.minX, 1020, accuracy: 1e-3)
        XCTAssertEqual(out[0].chars[0].box!.minY, 510, accuracy: 1e-3)
        XCTAssertEqual(out[0].chars[1].box!.maxX, 1060, accuracy: 1e-3)
    }

    func testMatchInOverlapIsReportedOnce() {
        let t1 = IRect(x: 0, y: 0, w: 1280, h: 1280), t2 = IRect(x: 1024, y: 0, w: 1280, h: 1280)
        let r = [TileResult(tile: t1, lines: [line("6461", 1100, 300)]), TileResult(tile: t2, lines: [line("6461", 1100.5, 300.5)])]
        let m = ScanMerger.merge(r, query: "6461", imageW: 2304, imageH: 1280)
        XCTAssertEqual(m.matches.count, 1)
        XCTAssertEqual(m.lines.count, 1)
    }

    func testTwoRealLabelsStayTwo() {
        let t = IRect(x: 0, y: 0, w: 1280, h: 1280)
        let r = [TileResult(tile: t, lines: [line("6463", 100, 100), line("6463", 600, 900)])]
        XCTAssertEqual(ScanMerger.merge(r, query: "6463", imageW: 1280, imageH: 1280).matches.count, 2)
    }

    func testMatchCutByInteriorEdgeIsDropped() {
        let t1 = IRect(x: 0, y: 0, w: 1280, h: 1280)
        let cut = TileResult(tile: t1, lines: [line("6491", 1240, 100)])
        XCTAssertEqual(ScanMerger.merge([cut], query: "6491", imageW: 2304, imageH: 1280).matches.count, 0)
        XCTAssertEqual(ScanMerger.merge([cut], query: "6491", imageW: 1280, imageH: 1280).matches.count, 1)
        let t2 = IRect(x: 1024, y: 0, w: 1280, h: 1280)
        let whole = TileResult(tile: t2, lines: [line("64915", 1240, 100)])
        XCTAssertEqual(ScanMerger.merge([cut, whole], query: "6491", imageW: 2304, imageH: 1280).matches.count, 0)
    }

    func testExactReadingBeatsFuzzyDuplicate() {
        let t = IRect(x: 0, y: 0, w: 1280, h: 1280)
        let r = [TileResult(tile: t, lines: [line("646l", 100, 100)]), TileResult(tile: t, lines: [line("6461", 100, 100)])]
        let m = ScanMerger.merge(r, query: "6461", imageW: 1280, imageH: 1280).matches
        XCTAssertEqual(m.count, 1)
        XCTAssertFalse(m[0].fuzzy)
    }

    func testOverviewAndTileAgreeOnBigText() {
        let overview = TileResult(tile: IRect(x: 0, y: 0, w: 4000, h: 3000), lines: [line("6461", 1500, 1200, w: 80)])
        let tile = TileResult(tile: IRect(x: 1024, y: 1024, w: 1280, h: 1280), lines: [line("646", 1500, 1200, w: 80)])
        XCTAssertEqual(ScanMerger.merge([overview, tile], query: "6461", imageW: 4000, imageH: 3000).matches.count, 1)
    }

    func testOverlapRatio() {
        let a = Quad.ofRect(0, 0, 10, 10)
        XCTAssertEqual(ScanMerger.overlapRatio(a, a), 1, accuracy: 1e-4)
        XCTAssertEqual(ScanMerger.overlapRatio(a, Quad.ofRect(20, 20, 30, 30)), 0, accuracy: 1e-4)
        XCTAssertEqual(ScanMerger.overlapRatio(a, Quad.ofRect(5, 0, 15, 10)), 0.5, accuracy: 1e-4)
    }

    func testTileToPictureMapping() {
        // a Vision box in a tile (upright tile-normalised, top-left origin) -> full upright picture pixels
        let tile = IRect(x: 1000, y: 2000, w: 1600, h: 1600)
        let q = ScanGeometry.tileToPicture(Quad.ofRect(0.25, 0.5, 0.5, 0.55), tile: tile)
        XCTAssertEqual(q.minX, 1400, accuracy: 1e-6)
        XCTAssertEqual(q.maxX, 1800, accuracy: 1e-6)
        XCTAssertEqual(q.minY, 2800, accuracy: 1e-6)
        XCTAssertEqual(q.maxY, 2880, accuracy: 1e-6)
    }
}
