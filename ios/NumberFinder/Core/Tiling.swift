import CoreGraphics
import ImageIO

/// Integer pixel rectangle.
struct IRect: Equatable {
    let x: Int, y: Int, w: Int, h: Int
    var right: Int { x + w }
    var bottom: Int { y + h }
    var cgRect: CGRect { CGRect(x: x, y: y, width: w, height: h) }
}

/// Splits a big picture into overlapping tiles so small text stays at a size the OCR handles well. Port of Android `TileGrid`.
enum TileGrid {

    /// (start, length) pairs covering [0, total) with tiles of at most `tile` and at least `overlap` shared between neighbours.
    static func axis(_ total: Int, tile: Int, overlap: Int) -> [(Int, Int)] {
        precondition(tile > overlap && overlap >= 0)
        if total <= tile { return [(0, total)] }
        let step = tile - overlap
        let n = Int((Double(total - tile) / Double(step)).rounded(.up)) + 1
        // spread evenly so the last tile ends exactly at `total` and every overlap is >= `overlap`
        return (0..<n).map { i in (Int((Int64(total - tile) * Int64(i)) / Int64(n - 1)), tile) }
    }

    static func tiles(width: Int, height: Int, tile: Int, overlap: Int) -> [IRect] {
        let xs = axis(width, tile: tile, overlap: overlap)
        let ys = axis(height, tile: tile, overlap: overlap)
        return ys.flatMap { (y, h) in xs.map { (x, w) in IRect(x: x, y: y, w: min(w, width), h: min(h, height)) } }
    }

    /// Maps a rectangle of the *upright* picture to the same area of the *raw* (unrotated) image, for any EXIF orientation.
    static func uprightRectToRaw(_ r: IRect, rawW: Int, rawH: Int, orientation o: CGImagePropertyOrientation) -> IRect {
        let up = Geometry.uprightSize(buffer: CGSize(width: rawW, height: rawH), orientation: o)
        let corners = [CGPoint(x: r.x, y: r.y), CGPoint(x: r.right, y: r.bottom)].map { p -> CGPoint in
            let n = Geometry.uprightToBuffer(CGPoint(x: p.x / up.width, y: p.y / up.height), orientation: o)
            return CGPoint(x: n.x * CGFloat(rawW), y: n.y * CGFloat(rawH))
        }
        let x0 = Int(min(corners[0].x, corners[1].x).rounded()), x1 = Int(max(corners[0].x, corners[1].x).rounded())
        let y0 = Int(min(corners[0].y, corners[1].y).rounded()), y1 = Int(max(corners[0].y, corners[1].y).rounded())
        return IRect(x: x0, y: y0, w: x1 - x0, h: y1 - y0)
    }
}

/// One OCR pass over a tile; lines are already in full-upright-picture pixel coordinates.
struct TileResult {
    let tile: IRect
    let lines: [OcrLine]
}

struct MergedScan {
    let matches: [Match]
    let lines: [OcrLine]
}

/// Merges per-tile results. Port of Android `ScanMerger`.
enum ScanMerger {

    /// Text hugging a cut edge of a tile may be truncated (e.g. "64915" cut to "6491"), so such matches are ignored.
    static let cutMargin: CGFloat = 6

    static func transformLines(_ lines: [OcrLine], sx: CGFloat, sy: CGFloat, ox: CGFloat, oy: CGFloat) -> [OcrLine] {
        lines.map { l in
            OcrLine(chars: l.chars.map { c in
                OcrChar(ch: c.ch, box: c.box?.map { CGPoint(x: $0.x * sx + ox, y: $0.y * sy + oy) })
            })
        }
    }

    static func touchesCutEdge(_ box: Quad, tile: IRect, imageW: Int, imageH: Int, margin: CGFloat = cutMargin) -> Bool {
        (tile.x > 0 && box.minX < CGFloat(tile.x) + margin) ||
            (tile.y > 0 && box.minY < CGFloat(tile.y) + margin) ||
            (tile.right < imageW && box.maxX > CGFloat(tile.right) - margin) ||
            (tile.bottom < imageH && box.maxY > CGFloat(tile.bottom) - margin)
    }

    /// Intersection area over the smaller of the two areas, on axis-aligned bounds.
    static func overlapRatio(_ a: Quad, _ b: Quad) -> CGFloat {
        let iw = min(a.maxX, b.maxX) - max(a.minX, b.minX)
        let ih = min(a.maxY, b.maxY) - max(a.minY, b.minY)
        if iw <= 0 || ih <= 0 { return 0 }
        let areaA = (a.maxX - a.minX) * (a.maxY - a.minY)
        let areaB = (b.maxX - b.minX) * (b.maxY - b.minY)
        let m = min(areaA, areaB)
        return m <= 0 ? 0 : iw * ih / m
    }

    /// Keeps one match per physical spot; an exact (non-fuzzy) reading wins over a look-alike one.
    static func dedupeMatches(_ all: [Match], minOverlap: CGFloat = 0.5) -> [Match] {
        var out: [Match] = []
        for m in all {
            if let i = out.firstIndex(where: { overlapRatio($0.box, m.box) >= minOverlap }) {
                if out[i].fuzzy && !m.fuzzy { out[i] = m }
            } else {
                out.append(m)
            }
        }
        return out
    }

    /// Same as `dedupeLines` for (text, quad) pairs.
    static func dedupeTextBoxes(_ all: [(String, Quad)]) -> [(String, Quad)] {
        var out: [(String, Quad)] = []
        for (t, q) in all {
            let dup = out.contains { $0.0 == t && overlapRatio($0.1, q) >= 0.5 }
            if !dup { out.append((t, q)) }
        }
        return out
    }

    static func dedupeLines(_ all: [OcrLine]) -> [OcrLine] {
        var out: [OcrLine] = []
        for l in all {
            guard let q = l.quad else { continue }
            let dup = out.contains { o in o.text == l.text && (o.quad.map { overlapRatio($0, q) >= 0.5 } ?? false) }
            if !dup { out.append(l) }
        }
        return out
    }

    /// Per-tile matches (already in full-picture pixels) -> final list: cut-edge matches dropped, duplicates merged.
    static func mergeMatches(_ perTile: [(tile: IRect, matches: [Match])], imageW: Int, imageH: Int) -> [Match] {
        var all: [Match] = []
        for (tile, ms) in perTile {
            all += ms.filter { !touchesCutEdge($0.box, tile: tile, imageW: imageW, imageH: imageH) }
        }
        return dedupeMatches(all)
    }

    static func merge(_ results: [TileResult], query: String, imageW: Int, imageH: Int, allowFuzzy: Bool = true) -> MergedScan {
        let matches = mergeMatches(results.map { r in (tile: r.tile, matches: DigitMatcher.find(r.lines, query, allowFuzzy: allowFuzzy)) },
                                   imageW: imageW, imageH: imageH)
        var lines: [OcrLine] = []
        for r in results {
            for l in r.lines {
                guard let q = l.quad else { continue }
                if !touchesCutEdge(q, tile: r.tile, imageW: imageW, imageH: imageH) { lines.append(l) }
            }
        }
        return MergedScan(matches: matches, lines: dedupeLines(lines))
    }
}

enum ScanGeometry {
    /// Upright tile-normalised quad (top-left origin) -> pixels of the full upright picture.
    static func tileToPicture(_ q: Quad, tile: IRect) -> Quad {
        q.map { CGPoint(x: CGFloat(tile.x) + $0.x * CGFloat(tile.w), y: CGFloat(tile.y) + $0.y * CGFloat(tile.h)) }
    }
}
