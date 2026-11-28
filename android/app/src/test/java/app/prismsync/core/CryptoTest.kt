package app.prismsync.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoTest {
    private fun unhex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun hkdfRfc5869Case1() {
        val okm = hkdf(unhex("0b".repeat(22)), unhex("000102030405060708090a0b0c"), unhex("f0f1f2f3f4f5f6f7f8f9"), 42)
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865", okm.hex())
    }

    /** Empty salt must behave like CryptoKit's HKDF with `salt: Data()` (zero-filled HMAC key). */
    @Test fun hkdfRfc5869Case3EmptySalt() {
        val okm = hkdf(unhex("0b".repeat(22)), ByteArray(0), ByteArray(0), 42)
        assertEquals("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8", okm.hex())
    }

    @Test fun sealOpenRoundTrip() {
        val keys = PairKeys(ByteArray(32) { it.toByte() })
        val data = "hello prism".toByteArray()
        val sealed = keys.seal(data, "/v1/manifest")
        assertArrayEquals(data, keys.open(sealed, "/v1/manifest"))
        assertTrue(runCatching { keys.open(sealed, "/v1/other") }.isFailure)
    }

    @Test fun pairKeyIsSymmetric() {
        val secret = ByteArray(32) { 7 }
        assertArrayEquals(
            PairKeys.derivePairKey(secret, "a-id", "B-ID"),
            PairKeys.derivePairKey(secret, "b-id", "A-ID"),
        )
    }

    @Test fun signatureVerifies() {
        val keys = PairKeys(ByteArray(32) { 3 })
        val c = PairKeys.requestCanonical("PUT", "/v1/blob/ab?offset=0", "1700000000", "nonce-nonce-nonce", byteArrayOf(1, 2, 3))
        assertTrue(keys.verify(c, keys.sign(c)))
    }
}
