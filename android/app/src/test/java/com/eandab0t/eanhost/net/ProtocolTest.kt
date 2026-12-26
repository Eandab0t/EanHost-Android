package com.eandab0t.eanhost.net

import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.SecureRandom

class ProtocolTest {
    private fun keypair(): Pair<Ed25519PrivateKeyParameters, Ed25519PublicKeyParameters> {
        val gen = Ed25519KeyPairGenerator()
        gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val kp = gen.generateKeyPair()
        return Pair(kp.private as Ed25519PrivateKeyParameters, kp.public as Ed25519PublicKeyParameters)
    }

    @Test
    fun signVerifyRoundTrip() {
        val (priv, pub) = keypair()
        val body = JSONObject().put("seq", 1)
        val env = Envelope("0.1", "id-1", "ENDE-01", Types.HEARTBEAT, 123456789L, "nonce-1", body)
        env.sign(priv)
        assertTrue(env.verify(pub))
    }

    @Test
    fun verifyFailsOnTamperedBody() {
        val (priv, pub) = keypair()
        val env = Envelope("0.1", "id-1", "ENDE-01", Types.HEARTBEAT, 1L, "n", JSONObject().put("seq", 1))
        env.sign(priv)
        env.body.put("seq", 2) // tamper after signing
        assertTrue(!env.verify(pub))
    }

    @Test
    fun signingBytesLayoutMatchesGoSide() {
        // Field-for-field equivalent of internal/protocol/protocol.go's
        // SigningBytes(): v, id, node, type, ts, nonce, each NUL-terminated,
        // then the raw body bytes with no trailing separator. This test
        // pins that layout so a future edit to either side that drifts
        // from it fails loudly instead of silently breaking cross-stack
        // signature verification.
        val body = JSONObject().put("a", 1)
        val env = Envelope("0.1", "ID", "NODE", "heartbeat", 42L, "NONCE", body)
        val got = env.signingBytes()

        val expected = ByteArrayOutputStream()
        for (s in listOf("0.1", "ID", "NODE", "heartbeat", "42", "NONCE")) {
            expected.write(s.toByteArray())
            expected.write(0)
        }
        expected.write(body.toString().toByteArray())
        assertArrayEquals(expected.toByteArray(), got)
    }

    @Test
    fun frameRoundTrip() {
        val (priv, _) = keypair()
        val env = Envelope("0.1", "id", "NODE", Types.HELLO, 1L, "n", JSONObject().put("x", "y"))
        env.sign(priv)
        val out = ByteArrayOutputStream()
        writeFrame(out, env)
        val read = readFrame(ByteArrayInputStream(out.toByteArray()))
        assertEquals(env.id, read.id)
        assertEquals(env.type, read.type)
        assertEquals("y", read.body.getString("x"))
    }

    @Test(expected = FrameTooLargeException::class)
    fun readFrameRejectsOversizedLengthPrefix() {
        val out = ByteArrayOutputStream()
        val dos = java.io.DataOutputStream(out)
        dos.writeInt(MAX_FRAME_SIZE + 1)
        readFrame(ByteArrayInputStream(out.toByteArray()))
    }

    @Test
    fun versionCompatibility() {
        assertTrue(versionCompatible("0.1"))
        assertTrue(versionCompatible("0.9")) // same major
        assertTrue(!versionCompatible("1.0"))
    }
}
