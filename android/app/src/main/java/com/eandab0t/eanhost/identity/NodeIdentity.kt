package com.eandab0t.eanhost.identity

import android.content.Context
import android.content.SharedPreferences
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import java.security.SecureRandom

/**
 * The node's persistent identity: an Ed25519 keypair plus the
 * controller-assigned node id, kept separate from the user-chosen
 * display name — same split as internal/identity in the Go repo, for
 * the same reason (Phase 0 correction #7: never conflate a mutable
 * display name with the immutable identity a trust decision was made
 * about).
 *
 * Storage: Android's private app SharedPreferences file, which the OS
 * already sandboxes per-app (no other app can read it without root).
 * This is deliberately the same trust model EAN-Hub's own Go agent
 * uses (a 0600 file only the agent's own user can read) — app-private
 * storage is its Android equivalent, not a weaker substitute.
 */
class NodeIdentity private constructor(
    var nodeId: String,
    var displayName: String,
    val publicKey: Ed25519PublicKeyParameters,
    val privateKey: Ed25519PrivateKeyParameters,
    private val prefs: SharedPreferences,
) {
    fun save() {
        prefs.edit()
            .putString(KEY_NODE_ID, nodeId)
            .putString(KEY_DISPLAY_NAME, displayName)
            .putString(KEY_PRIV, com.eandab0t.eanhost.net.B64.encode(privateKey.encoded))
            .apply()
    }

    companion object {
        private const val PREFS = "eanhost_identity"
        private const val KEY_NODE_ID = "node_id"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val KEY_PRIV = "priv_key_b64"

        fun loadOrGenerate(ctx: Context, defaultDisplayName: String): NodeIdentity {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val existingPriv = prefs.getString(KEY_PRIV, null)
            if (existingPriv != null) {
                val raw = com.eandab0t.eanhost.net.B64.decode(existingPriv)
                val priv = Ed25519PrivateKeyParameters(raw, 0)
                val pub = priv.generatePublicKey()
                return NodeIdentity(
                    nodeId = prefs.getString(KEY_NODE_ID, "") ?: "",
                    displayName = prefs.getString(KEY_DISPLAY_NAME, defaultDisplayName) ?: defaultDisplayName,
                    publicKey = pub, privateKey = priv, prefs = prefs,
                )
            }
            val gen = Ed25519KeyPairGenerator()
            gen.init(Ed25519KeyGenerationParameters(SecureRandom()))
            val kp = gen.generateKeyPair()
            val id = NodeIdentity(
                nodeId = "", displayName = defaultDisplayName,
                publicKey = kp.public as Ed25519PublicKeyParameters,
                privateKey = kp.private as Ed25519PrivateKeyParameters,
                prefs = prefs,
            )
            id.save()
            return id
        }
    }
}
