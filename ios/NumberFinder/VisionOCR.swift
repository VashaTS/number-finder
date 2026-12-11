import CoreGraphics
import CoreVideo
import ImageIO
import Vision

/// One recognised line for the debug overlay (upright normalised coordinates, top-left origin).
struct OcrDebugLine {
    let quad: Quad
    let text: String
}

/// Result of one analysed camera frame. All quads are in *upright normalised* coordinates (top-left origin).
struct FrameResult {
    let query: String
    let matches: [Match]
    let debugLines: [OcrDebugLine]
    let bufferSize: CGSize
    let uprightSize: CGSize
    let orientation: CGImagePropertyOrientation
    let ocrMs: Double
}

/// On-device, offline text recognition with Vision, plus matching with `DigitMatcher`.
enum VisionOCR {

    static func analyze(pixelBuffer pb: CVPixelBuffer, orientation: CGImagePropertyOrientation,
                        query: String, collectDebug: Bool) -> FrameResult? {
        let request = VNRecognizeTextRequest()
        request.recognitionLevel = .accurate
        request.usesLanguageCorrection = false        // numbers, not words: never "correct" 6461 into something else
        request.recognitionLanguages = ["en-US"]       // Latin script; digits are language independent
        request.minimumTextHeight = 0.006              // small labels far away on a 4K frame

        // Passing the orientation makes Vision work on (and report coordinates in) the upright picture.
        let handler = VNImageRequestHandler(cvPixelBuffer: pb, orientation: orientation, options: [:])
        let t0 = CFAbsoluteTimeGetCurrent()
        do { try handler.perform([request]) } catch { return nil }
        let ms = (CFAbsoluteTimeGetCurrent() - t0) * 1000

        var matches: [Match] = []
        var debug: [OcrDebugLine] = []
        for obs in request.results ?? [] {
            guard let top = obs.topCandidates(1).first else { continue }
            if collectDebug {
                debug.append(OcrDebugLine(quad: uprightQuad(obs), text: top.string))
            }
            if !query.isEmpty { matches += self.matches(in: top, query: query) }
        }
        let bufferSize = CGSize(width: CVPixelBufferGetWidth(pb), height: CVPixelBufferGetHeight(pb))
        return FrameResult(query: query, matches: matches, debugLines: debug, bufferSize: bufferSize,
                           uprightSize: Geometry.uprightSize(buffer: bufferSize, orientation: orientation),
                           orientation: orientation, ocrMs: ms)
    }

    /// Matches of `query` in one recognised line, boxed tightly around the matched characters only.
    static func matches(in text: VNRecognizedText, query: String) -> [Match] {
        let s = text.string
        let idx = Array(s.indices)
        return DigitMatcher.findRanges(Array(s), query).compactMap { r -> Match? in
            let range = idx[r.first]..<s.index(after: idx[r.last])
            if let box = try? text.boundingBox(for: range) {
                return Match(box: uprightQuad(box), fuzzy: r.fuzzy)
            }
            // Fallback: first character's left edge to last character's right edge (like the Android version).
            guard let a = try? text.boundingBox(for: idx[r.first]..<s.index(after: idx[r.first])),
                  let b = try? text.boundingBox(for: idx[r.last]..<s.index(after: idx[r.last])) else { return nil }
            let qa = uprightQuad(a), qb = uprightQuad(b)
            return Match(box: Quad(tl: qa.tl, tr: qb.tr, br: qb.br, bl: qa.bl), fuzzy: r.fuzzy)
        }
    }

    private static func uprightQuad(_ o: VNRectangleObservation) -> Quad {
        Geometry.visionQuadToUpright(topLeft: o.topLeft, topRight: o.topRight,
                                     bottomRight: o.bottomRight, bottomLeft: o.bottomLeft)
    }
}
