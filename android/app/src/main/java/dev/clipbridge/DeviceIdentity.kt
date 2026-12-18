package dev.clipbridge

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.*
import java.security.spec.ECGenParameterSpec

internal const val IDENTITY_ALIAS = "dev.clipbridge.identity.v1"

internal fun deviceIdentity(): KeyPair {
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    val privateKey = store.getKey(IDENTITY_ALIAS, null) as? PrivateKey
    if (privateKey != null) return KeyPair(store.getCertificate(IDENTITY_ALIAS).publicKey, privateKey)
    val spec = KeyGenParameterSpec.Builder(IDENTITY_ALIAS, KeyProperties.PURPOSE_SIGN)
        .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
        .setDigests(KeyProperties.DIGEST_SHA256)
        .build()
    return KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
        .apply { initialize(spec) }.generateKeyPair()
}
