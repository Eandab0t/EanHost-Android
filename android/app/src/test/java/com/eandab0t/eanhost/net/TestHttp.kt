package com.eandab0t.eanhost.net

import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/** Tiny plain-HttpURLConnection helpers shared by the real-controller
 * JVM tests (java.net.http isn't in Android's SDK stub, so these
 * tests can't use it — see the history on EanHubClient's probe code
 * for the same constraint). */
object TestHttp {
    fun post(base: String, path: String, body: String, token: String? = null): String {
        val conn = URL("$base$path").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json")
        token?.let { conn.setRequestProperty("X-Token", it) }
        conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
        return readBody(conn)
    }

    fun get(base: String, path: String, token: String): String {
        val conn = URL("$base$path").openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.setRequestProperty("X-Token", token)
        return readBody(conn)
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
        return stream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
    }
}

/** Minimal in-memory [com.eandab0t.eanhost.identity.AgentIdentity] for
 * JVM tests against a real controller — no Android Context involved. */
class TestAgentIdentity(override val displayName: String) : com.eandab0t.eanhost.identity.AgentIdentity {
    override var nodeId: String = ""
    override val publicKey: org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
    override val privateKey: org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

    init {
        val gen = org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator()
        gen.init(org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters(java.security.SecureRandom()))
        val kp = gen.generateKeyPair()
        publicKey = kp.public as org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
        privateKey = kp.private as org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
    }

    override fun save() { /* kept in memory only; this identity lives one test run */ }
}
