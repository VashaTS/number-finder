import Foundation

/// OCR on a moving camera misses a frame now and then; without this the red boxes would flicker.
/// Keeps the last non-empty result for `holdMs` after matches disappear.
final class MatchSmoother<T> {
    private let holdMs: Int64
    private var last: [T] = []
    private var lastNonEmptyAt: Int64 = Int64.min

    init(holdMs: Int64 = 800) { self.holdMs = holdMs }

    func update(now: Int64, matches: [T]) -> [T] {
        if !matches.isEmpty {
            last = matches
            lastNonEmptyAt = now
            return matches
        }
        if !last.isEmpty && now - lastNonEmptyAt <= holdMs { return last }
        last = []
        return []
    }

    func reset() { last = []; lastNonEmptyAt = Int64.min }
}
