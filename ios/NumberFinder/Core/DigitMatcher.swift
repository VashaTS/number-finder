import CoreGraphics

/// One recognised character with its box; `box` is nil when unknown.
struct OcrChar {
    let ch: Character
    let box: Quad?
}

/// One recognised text line, flattened to characters.
struct OcrLine {
    let chars: [OcrChar]
    var text: String { String(chars.map(\.ch)) }

    /// Box around the whole line (first boxed char's left edge to last boxed char's right edge), or nil.
    var quad: Quad? {
        guard let a = chars.first(where: { $0.box != nil })?.box,
              let b = chars.last(where: { $0.box != nil })?.box else { return nil }
        return Quad(tl: a.tl, tr: b.tr, br: b.br, bl: a.bl)
    }
}

struct Match: Equatable {
    let box: Quad
    let fuzzy: Bool
}

/// Finds a digit sequence (e.g. "4821") in OCR lines. Port of the Android `DigitMatcher.kt` (same rules, same tests).
///
///  - Spaces, dots, commas and dashes between digits are ignored ("48 21", "48.21", "48-21" match).
///  - Optionally tolerates the common OCR digit confusions O/o/D->0, I/l/|->1, S->5, B->8, Z->2, G->6,
///    but only when it is safe: the confusable letter must sit in a "word" made only of digits and
///    look-alikes with at least one real digit (so "ABS" or "BIS" never light up), and the number of
///    substituted characters is capped (see `maxFuzzy`).
///  - A match must be a whole number: it never lights up inside a longer digit string (6461 vs 64615).
///  - Any other letter breaks a sequence, so digits from different words never join across a letter.
///  - Only the matching characters are boxed: a quad from the first to the last matched character.
enum DigitMatcher {

    private enum Kind { case digit, lookalike, separator, other }

    static let lookalike: [Character: Character] = [
        "O": "0", "o": "0", "D": "0",
        "I": "1", "l": "1", "|": "1",
        "S": "5",
        "B": "8",
        "Z": "2",
        "G": "6",
    ]

    static let separators: Set<Character> = [" ", ".", ",", "-", "\u{2013}", "\u{2014}", "\u{2212}", "\u{00A0}", "\u{2009}"]

    static func isDigit(_ c: Character) -> Bool {
        guard let a = c.asciiValue else { return false }
        return a >= 48 && a <= 57
    }

    private static func kind(_ c: Character) -> Kind {
        if isDigit(c) { return .digit }
        if lookalike[c] != nil { return .lookalike }
        if separators.contains(c) { return .separator }
        return .other
    }

    /// Max number of look-alike substitutions allowed in one match of `queryLength` digits (1-3 -> 0, 4-6 -> 1, 7-9 -> 2).
    static func maxFuzzy(_ queryLength: Int) -> Int { max(0, (queryLength - 1) / 3) }

    /// Keeps only the ASCII digits of what the user typed.
    static func normalizeQuery(_ input: String) -> String { String(input.filter { isDigit($0) }) }

    /// A match as character indices (inclusive) into the line.
    struct RangeMatch: Equatable {
        let first: Int
        let last: Int
        let fuzzy: Bool
    }

    private struct Token {
        let digit: Character
        let fuzzy: Bool
        let index: Int
    }

    /// Matches with boxes (box = first matched char's left edge to last matched char's right edge).
    static func find(_ lines: [OcrLine], _ rawQuery: String, allowFuzzy: Bool = true) -> [Match] {
        var out: [Match] = []
        for line in lines {
            for r in findRanges(line.chars.map(\.ch), rawQuery, allowFuzzy: allowFuzzy) {
                if let box = boxOf(line.chars, r.first, r.last) { out.append(Match(box: box, fuzzy: r.fuzzy)) }
            }
        }
        return out
    }

    /// Matches in one line, as character index ranges.
    static func findRanges(_ chars: [Character], _ rawQuery: String, allowFuzzy: Bool = true) -> [RangeMatch] {
        let query = Array(normalizeQuery(rawQuery))
        if query.isEmpty || chars.isEmpty { return [] }
        let kinds = chars.map { kind($0) }

        // Split the line into "runs" (maximal stretches without separators) and mark the runs in which
        // look-alike letters are trusted: only digits + look-alikes, with at least one real digit.
        var trusted = [Bool](repeating: false, count: chars.count)
        var i = 0
        while i < chars.count {
            if kinds[i] == .separator { i += 1; continue }
            var j = i
            var onlyNumeric = true
            var hasDigit = false
            while j < chars.count && kinds[j] != .separator {
                switch kinds[j] {
                case .digit: hasDigit = true
                case .lookalike: break
                default: onlyNumeric = false
                }
                j += 1
            }
            if onlyNumeric && hasDigit { for k in i..<j { trusted[k] = true } }
            i = j
        }

        // Does the raw character at idx belong to a number (so a match touching it is only part of a longer number)?
        func continues(_ idx: Int) -> Bool {
            guard idx >= 0 && idx < chars.count else { return false }
            return kinds[idx] == .digit || (kinds[idx] == .lookalike && trusted[idx])
        }

        var out: [RangeMatch] = []
        var segment: [Token] = []
        func flush() {
            matchSegment(segment, query, allowFuzzy, continues, &out)
            segment.removeAll(keepingCapacity: true)
        }
        for k in chars.indices {
            switch kinds[k] {
            case .digit: segment.append(Token(digit: chars[k], fuzzy: false, index: k))
            case .lookalike:
                if allowFuzzy && trusted[k] { segment.append(Token(digit: lookalike[chars[k]]!, fuzzy: true, index: k)) }
                else { flush() }
            case .separator: break
            case .other: flush()
            }
        }
        flush()
        return out
    }

    private static func matchSegment(_ seg: [Token], _ query: [Character], _ allowFuzzy: Bool,
                                     _ continues: (Int) -> Bool, _ out: inout [RangeMatch]) {
        let n = query.count
        if seg.count < n { return }
        let cap = allowFuzzy ? maxFuzzy(n) : 0
        var s = 0
        while s + n <= seg.count {
            var fuzzy = 0
            var ok = true
            for q in 0..<n {
                let t = seg[s + q]
                if t.digit != query[q] { ok = false; break }
                if t.fuzzy { fuzzy += 1 }
            }
            // Whole-token rule: the match must not touch further digits (6461 is not found inside 64615 or 26461).
            // Separators are ignored *inside* a match but end the token at its edges ("6461 5" has token 6461).
            let wholeToken = ok && !continues(seg[s].index - 1) && !continues(seg[s + n - 1].index + 1)
            if ok && wholeToken && fuzzy <= cap {
                out.append(RangeMatch(first: seg[s].index, last: seg[s + n - 1].index, fuzzy: fuzzy > 0))
                s += n   // non-overlapping
            } else {
                s += 1
            }
        }
    }

    /// Quad spanning characters first...last of a line (first char's left edge and last char's right edge).
    static func boxOf(_ chars: [OcrChar], _ first: Int, _ last: Int) -> Quad? {
        guard let a = chars[first].box, let b = chars[last].box else { return nil }
        return Quad(tl: a.tl, tr: b.tr, br: b.br, bl: a.bl)
    }
}
