import CoreGraphics
import ImageIO
import UIKit
import Vision

/// Everything kept from one high-detail scan, so the query can be changed on the frozen photo without re-running OCR.
final class ScanData {
    let uprightW: Int
    let uprightH: Int
    let rawW: Int
    let rawH: Int
    /// OCR results per tile (the first entry is the overview of the whole picture).
    let tiles: [(tile: IRect, texts: [VNRecognizedText])]
    /// Upright photo shown to the user (long side <= ScanRunner.displayLongSide).
    let display: UIImage
    let failedTiles: Int
    let tookSeconds: Double

    init(uprightW: Int, uprightH: Int, rawW: Int, rawH: Int, tiles: [(tile: IRect, texts: [VNRecognizedText])],
         display: UIImage, failedTiles: Int, tookSeconds: Double) {
        self.uprightW = uprightW; self.uprightH = uprightH; self.rawW = rawW; self.rawH = rawH
        self.tiles = tiles; self.display = display; self.failedTiles = failedTiles; self.tookSeconds = tookSeconds
    }

    /// Matches in full-upright-picture pixels: cut-edge matches dropped, duplicates from overlapping tiles merged.
    func matches(for query: String) -> [Match] {
        if DigitMatcher.normalizeQuery(query).isEmpty { return [] }
        let perTile = tiles.map { t in
            (tile: t.tile, matches: t.texts.flatMap { VisionOCR.matches(in: $0, query: query) }
                .map { Match(box: ScanGeometry.tileToPicture($0.box, tile: t.tile), fuzzy: $0.fuzzy) })
        }
        return ScanMerger.mergeMatches(perTile, imageW: uprightW, imageH: uprightH)
    }

    /// All recognised lines (debug), in full-upright-picture pixels.
    func lines() -> [(String, Quad)] {
        var all: [(String, Quad)] = []
        for t in tiles {
            for text in t.texts {
                guard let box = try? text.boundingBox(for: text.string.startIndex..<text.string.endIndex) else { continue }
                let q = ScanGeometry.tileToPicture(
                    Geometry.visionQuadToUpright(topLeft: box.topLeft, topRight: box.topRight,
                                                 bottomRight: box.bottomRight, bottomLeft: box.bottomLeft), tile: t.tile)
                if !ScanMerger.touchesCutEdge(q, tile: t.tile, imageW: uprightW, imageH: uprightH) { all.append((text.string, q)) }
            }
        }
        return ScanMerger.dedupeTextBoxes(all)
    }

    /// The display photo with red outlines (and yellow debug lines) drawn in.
    func render(matches: [Match], debugLines: [(String, Quad)]) -> UIImage {
        let size = display.size
        let k = size.width / CGFloat(uprightW)
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        return UIGraphicsImageRenderer(size: size, format: format).image { ctx in
            display.draw(in: CGRect(origin: .zero, size: size))
            let c = ctx.cgContext
            c.setLineJoin(.round)
            if !debugLines.isEmpty {
                let attrs: [NSAttributedString.Key: Any] = [
                    .font: UIFont.systemFont(ofSize: max(12, size.width / 90)),
                    .foregroundColor: UIColor(red: 1, green: 0.92, blue: 0.23, alpha: 1),
                ]
                for (text, q) in debugLines {
                    let v = q.map { CGPoint(x: $0.x * k, y: $0.y * k) }
                    c.setStrokeColor(UIColor(red: 1, green: 0.92, blue: 0.23, alpha: 0.7).cgColor)
                    c.setLineWidth(max(1.5, size.width / 1200))
                    c.addLines(between: v.points); c.closePath(); c.strokePath()
                    (text as NSString).draw(at: CGPoint(x: v.minX, y: v.minY - max(14, size.width / 80)), withAttributes: attrs)
                }
            }
            let w = max(4, size.width / 260)
            for m in matches {
                let v = m.box.map { CGPoint(x: $0.x * k, y: $0.y * k) }
                let c0 = v.center, pad = w * 1.2
                let g = v.map { CGPoint(x: $0.x >= c0.x ? $0.x + pad : $0.x - pad, y: $0.y >= c0.y ? $0.y + pad : $0.y - pad) }
                c.setStrokeColor(UIColor.white.cgColor); c.setLineWidth(w * 1.8)
                c.addLines(between: g.points); c.closePath(); c.strokePath()
                c.setStrokeColor(UIColor.red.cgColor); c.setLineWidth(w)
                c.addLines(between: g.points); c.closePath(); c.strokePath()
            }
        }
    }
}

/// Runs Vision over a full-resolution still: one overview pass plus overlapping detail tiles. Blocking.
///
/// Each tile is cropped from the raw (unrotated) image at the raw rectangle matching an upright rectangle, and given to
/// Vision with the picture's orientation, so every result is in upright tile coordinates.
enum ScanRunner {
    static let tile = 1600          // Vision's accurate recogniser copes with bigger tiles than ML Kit
    static let overlap = 320        // 20%: a 4-digit label always fits whole inside the overlap
    static let displayLongSide: CGFloat = 3200

    static func scan(raw: CGImage, orientation o: CGImagePropertyOrientation,
                     progress: @escaping (Int, Int) -> Void, cancelled: () -> Bool) -> ScanData? {
        let t0 = CFAbsoluteTimeGetCurrent()
        let rawW = raw.width, rawH = raw.height
        let up = Geometry.uprightSize(buffer: CGSize(width: rawW, height: rawH), orientation: o)
        let uw = Int(up.width), uh = Int(up.height)
        let tiles = TileGrid.tiles(width: uw, height: uh, tile: tile, overlap: overlap)
        let detail = tiles.count > 1 ? tiles : []    // a small picture is fully covered by the overview
        let total = detail.count + 1
        var results: [(tile: IRect, texts: [VNRecognizedText])] = []
        var failed = 0
        var done = 0

        func ocr(_ img: CGImage, minHeight: Float) -> [VNRecognizedText]? {
            let req = VNRecognizeTextRequest()
            req.recognitionLevel = .accurate
            req.usesLanguageCorrection = false
            req.recognitionLanguages = ["en-US"]
            req.minimumTextHeight = minHeight
            do { try VNImageRequestHandler(cgImage: img, orientation: o, options: [:]).perform([req]) } catch { return nil }
            return (req.results ?? []).compactMap { $0.topCandidates(1).first }
        }

        progress(0, total)
        // 1) overview of the whole picture: catches big text that tiles would cut
        if let texts = ocr(raw, minHeight: 0.004) { results.append((IRect(x: 0, y: 0, w: uw, h: uh), texts)) } else { failed += 1 }
        done += 1; progress(done, total)

        // 2) detail tiles
        for t in detail {
            if cancelled() { return nil }
            let r = TileGrid.uprightRectToRaw(t, rawW: rawW, rawH: rawH, orientation: o)
            if let crop = raw.cropping(to: r.cgRect), let texts = ocr(crop, minHeight: 0.008) {
                results.append((t, texts))
            } else {
                failed += 1
            }
            done += 1; progress(done, total)
        }

        // 3) the frozen photo shown to the user
        let k = min(1, displayLongSide / max(up.width, up.height))
        let dsize = CGSize(width: (up.width * k).rounded(), height: (up.height * k).rounded())
        let format = UIGraphicsImageRendererFormat()
        format.scale = 1
        format.opaque = true
        let src = UIImage(cgImage: raw, scale: 1, orientation: uiOrientation(o))
        let display = UIGraphicsImageRenderer(size: dsize, format: format).image { _ in
            src.draw(in: CGRect(origin: .zero, size: dsize))
        }
        return ScanData(uprightW: uw, uprightH: uh, rawW: rawW, rawH: rawH, tiles: results, display: display,
                        failedTiles: failed, tookSeconds: CFAbsoluteTimeGetCurrent() - t0)
    }

    static func uiOrientation(_ o: CGImagePropertyOrientation) -> UIImage.Orientation {
        switch o {
        case .up: return .up
        case .upMirrored: return .upMirrored
        case .down: return .down
        case .downMirrored: return .downMirrored
        case .left: return .left
        case .leftMirrored: return .leftMirrored
        case .right: return .right
        case .rightMirrored: return .rightMirrored
        @unknown default: return .up
        }
    }
}
