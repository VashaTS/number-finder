import XCTest

final class MatchSmootherTests: XCTestCase {
    private let m = Match(box: Quad.ofRect(0, 0, 1, 1), fuzzy: false)

    func testHoldsThenDrops() {
        let s = MatchSmoother<Match>(holdMs: 800)
        XCTAssertEqual(s.update(now: 1000, matches: [m]), [m])
        XCTAssertEqual(s.update(now: 1500, matches: []), [m])
        XCTAssertEqual(s.update(now: 1800, matches: []), [m])
        XCTAssertTrue(s.update(now: 1801, matches: []).isEmpty)
        XCTAssertTrue(s.update(now: 1900, matches: []).isEmpty)
    }

    func testNewResultReplaces() {
        let s = MatchSmoother<Match>(holdMs: 800)
        let m2 = Match(box: Quad.ofRect(5, 5, 6, 6), fuzzy: false)
        _ = s.update(now: 0, matches: [m])
        XCTAssertEqual(s.update(now: 100, matches: [m2]), [m2])
    }

    func testResetClears() {
        let s = MatchSmoother<Match>(holdMs: 800)
        _ = s.update(now: 0, matches: [m]); s.reset()
        XCTAssertTrue(s.update(now: 10, matches: []).isEmpty)
    }
}
