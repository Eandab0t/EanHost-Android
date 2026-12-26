package com.eandab0t.eanhost.identity

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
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
 * Storage: EncryptedSharedPreferences (AndroidX Security — an
 * established library, not a hand-rolled cipher), keyed by a key in
 * the Android Keystore. Phase2.1 correction #3: plain SharedPreferences
 * was readable by anything with root or a backup-extraction path on
 * an unencrypted-storage device; this is the standard fix, the same
 * one Android's own documentation recommends for exactly this case.
 * The file is also excluded from Android backup/export by
 * res/xml/backup_rules.xml and data_extraction_rules.xml (correction
 * #12) as defense in depth, on top of allowBackup="false".
 */
class NodeIdentity private constructor(
    override var nodeId: String,
    override val displayName: String,
    override val publicKey: Ed25519PublicKeyParameters,
    override val privateKey: Ed25519PrivateKeyParameters,
    private val prefs: SharedPreferences,
) : AgentIdentity {
    override fun save() {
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

        private fun openPrefs(ctx: Context): SharedPreferences {
            val masterKey = MasterKey.Builder(ctx)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            return EncryptedSharedPreferences.create(
                ctx, PREFS, masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }

        fun loadOrGenerate(ctx: Context, defaultDisplayName: String): NodeIdentity {
            val prefs = openPrefs(ctx)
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
