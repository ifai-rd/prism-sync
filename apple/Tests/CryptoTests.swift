import XCTest

/// Same vectors as docs/PROTOCOL.md (appendix) and the Kotlin CryptoTest: guarantees the two apps interoperate.
final class CryptoTests: XCTestCase {
    func testPairKeyVector() {
        let key = PairKeys.derivePairKey(secret: Data(repeating: 7, count: 32), idA: "aaaa", idB: "bbbb")
        XCTAssertEqual(key.hexString, "2b808ba015dd1835ddebe36f5efb042d84e11d11e5191e28a2741159850cbc77")
        XCTAssertEqual(key, PairKeys.derivePairKey(secret: Data(repeating: 7, count: 32), idA: "BBBB", idB: "AAAA"))
    }

    func testSignatureVector() {
        let keys = PairKeys(pairKey: Data(repeating: 1, count: 32))
        let canonical = "GET\n/v1/hello\n1\nn\n" + Hashing.sha256Hex(Data())
        XCTAssertEqual(keys.sign(canonical), "G6Zl0iVo54t-9gqsj6xmlexgGsZFmusddh_POC1sMG0")
    }

    func testPairingProofVector() {
        XCTAssertEqual(PairingProof.initiator(secret: Data(repeating: 9, count: 32), initiatorId: "dev", time: 1700000000),
                       "HkHEVrAdHPY3q1hv1ST8zh8TALPEDDx1AulzGX8YvBU")
    }

    func testSealRoundTripAndAADBinding() throws {
        let keys = PairKeys(pairKey: Data(repeating: 5, count: 32))
        let sealed = try keys.seal(Data("hello".utf8), path: "/v1/manifest")
        XCTAssertEqual(try keys.open(sealed, path: "/v1/manifest"), Data("hello".utf8))
        XCTAssertThrowsError(try keys.open(sealed, path: "/v1/other"))
    }
}
