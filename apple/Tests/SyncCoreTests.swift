import XCTest

final class SyncCoreTests: XCTestCase {
    private func e(_ path: String, _ sha: String, _ mod: Int64, _ v: VersionVector, deleted: Bool = false) -> FileEntry {
        FileEntry(path: path, sha256: sha, size: deleted ? 0 : 10, modified: mod, deleted: deleted, version: v)
    }

    func testVersionOrdering() {
        XCTAssertEqual(Versions.compare(["a": 1], ["a": 1, "b": 0]), .equal)
        XCTAssertEqual(Versions.compare(["a": 2], ["a": 1]), .after)
        XCTAssertEqual(Versions.compare(["a": 1], ["a": 1, "b": 1]), .before)
        XCTAssertEqual(Versions.compare(["a": 2], ["a": 1, "b": 1]), .concurrent)
    }

    func testDominatingRemote() {
        let l = e("x.txt", "h1", 1, ["A": 1])
        let edit = e("x.txt", "h2", 2, ["A": 1, "B": 1])
        XCTAssertEqual(SyncRules.decide(local: l, remote: edit, selfId: "A", mode: .sendreceive), .fetch(edit))
        let del = e("x.txt", "h1", 2, ["A": 1, "B": 1], deleted: true)
        XCTAssertEqual(SyncRules.decide(local: l, remote: del, selfId: "A", mode: .sendreceive), .delete(del))
        XCTAssertEqual(SyncRules.decide(local: nil, remote: edit, selfId: "A", mode: .sendonly), .none)
    }

    /// Same expectations as the Kotlin test, so both platforms pick the same winner and name.
    func testConflict() {
        let l = e("docs/报价.pdf", "hA", 1_764_340_000_000, ["AAAAAAAA": 2, "BBBBBBBB": 1])
        let r = e("docs/报价.pdf", "hB", 1_764_340_100_000, ["AAAAAAAA": 1, "BBBBBBBB": 2])
        guard case let .conflict(winner, _, remoteWins, path) =
                SyncRules.decide(local: l, remote: r, selfId: "AAAAAAAA", mode: .sendreceive) else { return XCTFail() }
        XCTAssertTrue(remoteWins)
        XCTAssertEqual(winner.sha256, "hB")
        XCTAssertEqual(winner.version, ["AAAAAAAA": 3, "BBBBBBBB": 2])
        XCTAssertEqual(path, "docs/报价.sync-conflict-20251128-142640-AAAAAA.pdf")
        XCTAssertEqual(SyncRules.conflictName("d/Makefile", modified: 0, device: "abcdefgh"),
                       "d/Makefile.sync-conflict-19700101-000000-abcdef")
        XCTAssertEqual(SyncRules.conflictName(".bashrc", modified: 0, device: "x"), ".bashrc.sync-conflict-19700101-000000-x")
    }

    func testPathRules() {
        XCTAssertEqual(PathRules.clean("a\\b.txt"), "a/b.txt")
        XCTAssertNil(PathRules.clean("../etc/passwd"))
        XCTAssertNil(PathRules.clean("a//b"))
        XCTAssertNil(PathRules.clean("x/.DS_Store"))
        XCTAssertNil(PathRules.clean("~$doc.docx"))
        XCTAssertEqual(PathRules.clean("tmp.txt"), "tmp.txt")
        XCTAssertEqual(PathRules.clean("e\u{301}"), "\u{e9}")
    }

    func testIndexLifecycle() {
        let idx = FolderIndex(selfId: "A")
        let files = [LocalFile(path: "a.txt", size: 3, modified: 100), LocalFile(path: "b.txt", size: 4, modified: 100)]
        XCTAssertEqual(idx.applyScan(files, hashes: ["a.txt": "ha", "b.txt": "hb"]).count, 2)
        let touched = [LocalFile(path: "a.txt", size: 3, modified: 200), LocalFile(path: "b.txt", size: 4, modified: 100)]
        XCTAssertEqual(idx.needsHash(touched).count, 1)
        XCTAssertTrue(idx.applyScan(touched, hashes: ["a.txt": "ha"]).isEmpty)
        let c = idx.applyScan([LocalFile(path: "a.txt", size: 5, modified: 300)], hashes: ["a.txt": "ha2"])
        XCTAssertEqual(c.count, 2)
        XCTAssertEqual(idx["a.txt"]?.version, ["A": 2])
        XCTAssertEqual(idx["b.txt"]?.deleted, true)
        XCTAssertEqual(idx.since(2).map(\.path), ["a.txt", "b.txt"])
    }
}
