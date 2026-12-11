import SwiftUI

/// Draws red outlines for matches (and, in debug mode, yellow outlines for every recognised line).
/// Input quads are upright normalised; they are mapped to the view with the same aspect-fill as the preview.
struct OverlayView: View {
    let matches: [Match]
    let debugLines: [OcrDebugLine]
    let uprightSize: CGSize

    private static let yellow = Color(red: 1, green: 0.92, blue: 0.23)

    var body: some View {
        Canvas { ctx, size in
            for l in debugLines {
                let q = Geometry.uprightQuadToView(l.quad, imageSize: uprightSize, viewSize: size)
                ctx.stroke(path(q), with: .color(Self.yellow.opacity(0.6)), lineWidth: 1.2)
                ctx.draw(Text(l.text).font(.system(size: 10)).foregroundColor(Self.yellow),
                         at: CGPoint(x: q.minX, y: q.minY - 2), anchor: .bottomLeading)
            }
            for m in matches {
                let q = grow(Geometry.uprightQuadToView(m.box, imageSize: uprightSize, viewSize: size), by: 3)
                let p = path(q)
                ctx.stroke(p, with: .color(.white), style: StrokeStyle(lineWidth: 5.5, lineJoin: .round))
                ctx.stroke(p, with: .color(.red), style: StrokeStyle(lineWidth: 3, lineJoin: .round))
            }
        }
    }

    private func path(_ q: Quad) -> Path {
        var p = Path()
        p.move(to: q.tl); p.addLine(to: q.tr); p.addLine(to: q.br); p.addLine(to: q.bl); p.closeSubpath()
        return p
    }

    /// Pushes every corner `by` points away from the centre so the outline does not cover the digits.
    private func grow(_ q: Quad, by pad: CGFloat) -> Quad {
        let c = q.center
        return q.map { CGPoint(x: $0.x >= c.x ? $0.x + pad : $0.x - pad, y: $0.y >= c.y ? $0.y + pad : $0.y - pad) }
    }
}
