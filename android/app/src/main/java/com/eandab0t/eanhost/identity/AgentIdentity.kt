package com.eandab0t.eanhost.identity

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters

/**
 * The shape EanHubClient needs from an identity, independent of how it
 * is stored. [NodeIdentity] is the real Android implementation
 * (SharedPreferences-backed); a plain-file JVM implementation lives in
 * the test sources so EanHubClient itself can be exercised against a
 * real EAN-Hub controller in a fast JVM test, with no Android runtime
 * involved — see src/test/java's InteropTest. Extracted for exactly
 * the reason the phase2.1 review asked for it: EanHubClient's own
 * networking/protocol logic had never actually been run against the
 * real Go controller before this, only compiled.
 */
interface AgentIdentity {
    var nodeId: String
    val displayName: String
    val publicKey: Ed25519PublicKeyParameters
    val privateKey: Ed25519PrivateKeyParameters
    fun save()
}
