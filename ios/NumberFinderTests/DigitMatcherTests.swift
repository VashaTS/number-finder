import XCTest
import CoreGraphics

/// Port of the Android DigitMatcherTest: the Android matcher and its tests are the spec.
final class DigitMatcherTests: XCTestCase {

    /// Builds a line where every char is `w` wide, 20 tall, starting at x = x0, y = y0.
    private func line(_ text: String, x0: CGFloat = 0, y0: CGFloat = 0, w: CGFloat = 10) -> OcrLine {
        OcrLine(chars: Array(text).enumerated().map { i, c in
            let l = x0 + CGFloat(i) * w
            return OcrChar(ch: c, box: Quad.ofRect(l, y0, l + w, y0 + 20))
        })
    }

    private func find(_ q: String, _ texts: String..., fuzzy: Bool = true) -> [Match] {
        DigitMatcher.find(texts.map { line($0) }, q, allowFuzzy: fuzzy)
    }

    func testExactMatchBoxesOnlyTheDigits() {
        let m = find("6461", "LOC 6461 A")
        XCTAssertEqual(m.count, 1)
        XCTAssertEqual(m[0].box.minX, 40, accuracy: 0.001)
        XCTAssertEqual(m[0].box.maxX, 80, accuracy: 0.001)
        XCTAssertFalse(m[0].fuzzy)
    }

    func testEmptyOrNonDigitQueryFindsNothing() {
        XCTAssertTrue(find("", "6461").isEmpty)
        XCTAssertTrue(find("abc", "6461").isEmpty)
    }

    func testQueryKeepsOnlyDigits() { XCTAssertEqual(DigitMatcher.normalizeQuery(" 64-61x"), "6461") }

    func testWholeTokenOnly() {
        XCTAssertTrue(find("6461", "64615").isEmpty)
        XCTAssertTrue(find("6461", "26461").isEmpty)
        XCTAssertTrue(find("6461", "64 615").isEmpty)
        XCTAssertEqual(find("6461", "6461").count, 1)
        XCTAssertEqual(find("6461", "6461 5").count, 1)
        XCTAssertEqual(find("6461", "6461-2").count, 1)
        XCTAssertEqual(find("6461", "No.6461").count, 1)
        XCTAssertEqual(find("6461", "A6461B").count, 1)
    }

    func testSeparatorsInsideAreIgnored() {
        for t in ["64 61", "64.61", "64-61", "6 4 6 1", "64,61", "64\u{00A0}61"] {
            let m = find("6461", t)
            XCTAssertEqual(m.count, 1, t)
            XCTAssertEqual(m[0].box.minX, 0, accuracy: 0.001, t)
            XCTAssertEqual(m[0].box.maxX, CGFloat(t.count) * 10, accuracy: 0.001, t)
        }
    }

    func testOtherLettersBreakSequences() {
        XCTAssertTrue(find("6461", "64A61").isEmpty)
        XCTAssertTrue(find("6461", "64 AB 61").isEmpty)
    }

    func testMultipleOccurrencesAcrossLines() {
        let m = DigitMatcher.find([line("6461"), line("x 6461 6463 6461", y0: 100)], "6461")
        XCTAssertEqual(m.count, 3)
    }

    func testNeighbourLabelsDoNotMatch() {
        let lines = ["6463", "6421", "6119", "6461"].map { line($0) }
        XCTAssertEqual(DigitMatcher.find(lines, "6461").count, 1)
        XCTAssertEqual(DigitMatcher.find(lines, "6462").count, 0)
    }

    // ---- OCR confusions ----

    func testFuzzyLookalikesAreAcceptedInNumericWords() {
        XCTAssertEqual(find("6461", "646l").count, 1)
        XCTAssertEqual(find("6461", "646I").count, 1)
        XCTAssertEqual(find("6461", "646|").count, 1)
        XCTAssertEqual(find("1005", "1O05").count, 1)
        XCTAssertEqual(find("6085", "6O85").count, 1)
        XCTAssertEqual(find("6461", "G461").count, 1)
        XCTAssertEqual(find("2461", "Z461").count, 1)
        XCTAssertEqual(find("8461", "B461").count, 1)
        XCTAssertEqual(find("5461", "S461").count, 1)
        XCTAssertEqual(find("0461", "D461").count, 1)
        XCTAssertTrue(find("6461", "646l")[0].fuzzy)
    }

    func testFuzzyCanBeDisabledAndIsCapped() {
        XCTAssertTrue(find("6461", "646l", fuzzy: false).isEmpty)
        XCTAssertTrue(find("6461", "G46l").isEmpty)      // two substitutions in 4 digits: too loose
        XCTAssertTrue(find("461", "46l").isEmpty)        // short queries: exact only
        XCTAssertEqual(find("1234567", "l2345G7").count, 1) // 7 digits: two allowed
        XCTAssertTrue(find("1234567", "lZ345G7").isEmpty)   // but not three
    }

    func testFuzzyNeverFiresInsideWords() {
        XCTAssertTrue(find("8115", "BIS").isEmpty)
        XCTAssertTrue(find("8115", "BIS 15").isEmpty)
        XCTAssertTrue(find("8461", "AB461").isEmpty)
        XCTAssertTrue(find("0461", "DE461").isEmpty)
        XCTAssertTrue(find("1234", "SIZE 234").isEmpty)
    }

    func testFuzzyNeedsRealDigitsInTheWord() {
        XCTAssertTrue(find("5555", "SSSS").isEmpty)
        XCTAssertTrue(find("1000", "lOOO").isEmpty)
    }

    func testMaxFuzzyScale() {
        XCTAssertEqual(DigitMatcher.maxFuzzy(1), 0)
        XCTAssertEqual(DigitMatcher.maxFuzzy(3), 0)
        XCTAssertEqual(DigitMatcher.maxFuzzy(4), 1)
        XCTAssertEqual(DigitMatcher.maxFuzzy(6), 1)
        XCTAssertEqual(DigitMatcher.maxFuzzy(7), 2)
        XCTAssertEqual(DigitMatcher.maxFuzzy(9), 2)
    }

    // ---- ranges (used with Vision's boundingBox(for:)) ----

    func testRangesAreCharacterIndices() {
        XCTAssertEqual(DigitMatcher.findRanges(Array("FiFo-Nr. 6463"), "6463"),
                       [DigitMatcher.RangeMatch(first: 9, last: 12, fuzzy: false)])
        XCTAssertEqual(DigitMatcher.findRanges(Array("Nr 64 63"), "6463"),
                       [DigitMatcher.RangeMatch(first: 3, last: 7, fuzzy: false)])
        XCTAssertTrue(DigitMatcher.findRanges(Array("FiFo-Nr. 64631"), "6463").isEmpty)
    }

    // ---- boxes ----

    func testRotatedTextKeepsCornerGeometry() {
        func q(_ i: Int) -> Quad {
            let f = CGFloat(i) * 10
            return Quad(tl: CGPoint(x: f, y: f), tr: CGPoint(x: f + 10, y: f + 10),
                        br: CGPoint(x: f + 5, y: f + 20), bl: CGPoint(x: f - 5, y: f + 10))
        }
        let l = OcrLine(chars: Array("6461").enumerated().map { i, c in OcrChar(ch: c, box: q(i)) })
        let m = DigitMatcher.find([l], "6461")
        XCTAssertEqual(m.count, 1)
        XCTAssertEqual(m[0].box.tl, q(0).tl)
        XCTAssertEqual(m[0].box.tr, q(3).tr)
        XCTAssertEqual(m[0].box.br, q(3).br)
        XCTAssertEqual(m[0].box.bl, q(0).bl)
    }

    func testSubMatchBoxesOnlyTheNumber() {
        let m = find("4821", "SN 4821 OK")[0]
        XCTAssertEqual(m.box.minX, 30, accuracy: 0.001)
        XCTAssertEqual(m.box.maxX, 70, accuracy: 0.001)
    }

    func testLabelLikeFixture() {
        let label = [
            line("6461", x0: 100, y0: 50, w: 20),
            line("PP 120x80 kg 25", x0: 100, y0: 80, w: 6),
            line("2026-12-11", x0: 100, y0: 95, w: 6),
        ]
        let shelf = label + ["6463", "6421", "6119"].enumerated().map { i, s in
            line(s, x0: 300 + CGFloat(i) * 200, y0: 50, w: 20)
        }
        let m = DigitMatcher.find(shelf, "6461")
        XCTAssertEqual(m.count, 1)
        XCTAssertEqual(m[0].box.minX, 100, accuracy: 0.001)
        XCTAssertEqual(m[0].box.maxX, 180, accuracy: 0.001)
        XCTAssertEqual(m[0].box.minY, 50, accuracy: 0.001)
        XCTAssertEqual(DigitMatcher.find(shelf, "2026").count, 1)
        XCTAssertTrue(DigitMatcher.find(shelf, "6120").isEmpty)
    }
}
