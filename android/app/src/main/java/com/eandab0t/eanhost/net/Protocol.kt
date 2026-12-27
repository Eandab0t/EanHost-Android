package com.eandab0t.eanhost.net

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

/**
 * Kotlin mirror of EAN-Hub's wire protocol (internal/protocol in the
 * Go repo): same envelope shape, same canonical signing-byte layout,
 * same length-prefixed JSON framing. This is what makes the Android
 * agent a real ENDE node talking the real protocol to a real
 * controller, not a simulated stand-in — see Part 6's instruction to
 * prefer real protocol interoperability over mocking the connection.
 *
 * Deliberately kept to a hand-rolled JSONObject encoding (no
 * reflection-based JSON library) so the field order and exact bytes
 * signed are under direct control, matching the Go side's
 * "canonical bytes, not re-marshaled JSON" signing discipline.
 */
const val PROTOCOL_VERSION = "0.1"
const val MAX_FRAME_SIZE = 64 * 1024

/**
 * Standard (RFC 4648) base64 with padding, hand-rolled instead of
 * android.util.Base64 or java.util.Base64: the former throws "not
 * mocked" under plain JUnit (no Robolectric, which needs Maven
 * artifacts this sandboxed build can't fetch offline), and the latter
 * needs API 26+ while this app's minSdk is 24. ponytail: this is a
 * small, fixed-shape encoder/decoder, not a general base64 library —
 * if a wider need shows up later, switch to core-library desugaring
 * and java.util.Base64 instead of growing this.
 */
object B64 {
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    fun encode(data: ByteArray): String {
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else 0
            sb.append(ALPHABET[b0 shr 2])
            sb.append(ALPHABET[(b0 shl 4 or (b1 shr 4)) and 0x3F])
            sb.append(if (i + 1 < data.size) ALPHABET[(b1 shl 2 or (b2 shr 6)) and 0x3F] else '=')
            sb.append(if (i + 2 < data.size) ALPHABET[b2 and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun decode(s: String): ByteArray {
        val clean = s.trimEnd('=')
        if (clean.isEmpty()) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream()
        var buf = 0
        var bits = 0
        for (c in clean) {
            val v = ALPHABET.indexOf(c)
            if (v < 0) continue
            buf = (buf shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buf shr bits) and 0xFF)
            }
        }
        return out.toByteArray()
    }
}

object Types {
    const val HELLO = "hello"
    const val HELLO_ACK = "hello.ack"
    const val HEARTBEAT = "heartbeat"
    const val CAPABILITY_REPORT = "capability.report"
    const val JOB_SUBMIT = "job.submit"
    const val JOB_STATUS = "job.status"
    const val JOB_RESULT = "job.result"
    const val JOB_CANCEL = "job.cancel"
    const val HEARTBEAT_ACK = "heartbeat.ack"
    const val JOB_RESULT_ACK = "job.result.ack"

    // phase2.3 §8.3: application-management protocol — mirrors
    // internal/protocol/protocol.go's new Type constants exactly.
    const val RUNTIME_CAPABILITY = "runtime.capability"
    const val APP_INVENTORY = "app.inventory"
    const val APP_STATUS_REPORT = "app.status.report"
    const val APP_OP_REQUEST = "app.op.request"
    const val APP_OP_RESULT = "app.op.result"
    const val APP_OP_ACK = "app.op.ack"
    const val APP_CRASH_EVENT = "app.crash.event"
    const val APP_LOG_REQUEST = "app.log.request"
    const val APP_LOG_CHUNK = "app.log.chunk"
}

/**
 * Real Unix epoch nanoseconds, matching Go's `time.Now().UnixNano()`.
 * Correction #1 (phase2.1 review): the envelope's `ts` field was
 * previously filled with System.nanoTime(), which is a monotonic
 * clock with an arbitrary, JVM-instance-specific origin — not a wall
 * clock. It happened to "work" only because nothing on either side
 * actually validated `ts` against real time; a controller that did
 * (or any future replay-window check comparing `ts` across the two
 * processes) would reject every message from this client.
 */
fun epochNanos(): Long {
    val now = java.time.Instant.now()
    return now.epochSecond * 1_000_000_000L + now.nano
}

data class Envelope(
    val v: String,
    val id: String,
    val node: String,
    val type: String,
    val ts: Long, // unix nanoseconds, matching the Go side
    val nonce: String,
    val body: JSONObject,
    var sig: ByteArray = ByteArray(0),
) {
    /** Exact byte layout the signature covers — must match
     * Envelope.SigningBytes() in internal/protocol/protocol.go
     * field-for-field, including the NUL separators. */
    fun signingBytes(): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        fun field(s: String) {
            out.write(s.toByteArray(StandardCharsets.UTF_8))
            out.write(0)
        }
        field(v)
        field(id)
        field(node)
        field(type)
        field(ts.toString())
        field(nonce)
        out.write(body.toString().toByteArray(StandardCharsets.UTF_8))
        return out.toByteArray()
    }

    fun sign(priv: Ed25519PrivateKeyParameters) {
        val signer = Ed25519Signer()
        signer.init(true, priv)
        val msg = signingBytes()
        signer.update(msg, 0, msg.size)
        sig = signer.generateSignature()
    }

    fun verify(pub: Ed25519PublicKeyParameters): Boolean {
        if (sig.isEmpty()) return false
        val verifier = Ed25519Signer()
        verifier.init(false, pub)
        val msg = signingBytes()
        verifier.update(msg, 0, msg.size)
        return verifier.verifySignature(sig)
    }

    fun toJSON(): JSONObject {
        val o = JSONObject()
        o.put("v", v)
        o.put("id", id)
        o.put("node", node)
        o.put("type", type)
        o.put("ts", ts)
        o.put("nonce", nonce)
        o.put("body", body)
        o.put("sig", com.eandab0t.eanhost.net.B64.encode(sig))
        return o
    }

    companion object {
        fun fromJSON(o: JSONObject): Envelope {
            // Go's []byte(nil) marshals as JSON null, not "" — org.json's
            // optString doesn't coalesce JSONObject.NULL (it stringifies
            // it to the literal text "null"), so check explicitly.
            val sigRaw = o.opt("sig")
            val sig = if (sigRaw is String && sigRaw.isNotEmpty()) com.eandab0t.eanhost.net.B64.decode(sigRaw) else ByteArray(0)
            return Envelope(
                v = o.getString("v"), id = o.getString("id"), node = o.optString("node", ""),
                type = o.getString("type"), ts = o.getLong("ts"), nonce = o.getString("nonce"),
                body = o.optJSONObject("body") ?: JSONObject(), sig = sig,
            )
        }
    }
}

class FrameTooLargeException : Exception("frame exceeds MAX_FRAME_SIZE")

/** Length-prefixed (4-byte big-endian uint32) JSON framing, identical
 * wire shape to protocol.WriteFrame/ReadFrame in Go. */
fun writeFrame(out: OutputStream, env: Envelope) {
    val payload = env.toJSON().toString().toByteArray(StandardCharsets.UTF_8)
    if (payload.size > MAX_FRAME_SIZE) throw FrameTooLargeException()
    val dos = DataOutputStream(out)
    dos.writeInt(payload.size)
    dos.write(payload)
    dos.flush()
}

fun readFrame(input: InputStream): Envelope {
    val dis = DataInputStream(input)
    val n = dis.readInt()
    if (n < 0 || n > MAX_FRAME_SIZE) throw FrameTooLargeException()
    val buf = ByteArray(n)
    dis.readFully(buf)
    return Envelope.fromJSON(JSONObject(String(buf, StandardCharsets.UTF_8)))
}

fun versionCompatible(peer: String): Boolean {
    fun major(v: String) = v.substringBefore('.')
    return major(peer) == major(PROTOCOL_VERSION)
}
