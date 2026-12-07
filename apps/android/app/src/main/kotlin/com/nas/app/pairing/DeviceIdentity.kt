package com.nas.app.pairing

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.util.Base64
import androidx.annotation.VisibleForTesting
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

data class Identity(
    val deviceId: String,
    val deviceName: String,
    val pubkeyHex: String,
    val requiresRepair: Boolean = false
)

object DeviceIdentity {
    private const val PREF_NAME = "nas_identity"
    private const val KEY_DEVICE_ID = "device_id"
    private const val KEY_DEVICE_NAME = "device_name"
    private const val KEY_PUBKEY = "pubkey"
    private const val KEY_ENC_PRIV = "enc_priv_key"
    private const val KEY_ENC_IV = "enc_priv_iv"
    private const val KEY_REQUIRES_REPAIR = "requires_repair"

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val MASTER_KEY_ALIAS = "nasend_ed25519_master_key"

    /**
     * Test-only override for master key generation in JVM unit-test environments
     * where AndroidKeyStore is absent. In production, this is null and calls fail closed.
     */
    @VisibleForTesting
    var testMasterKeyProvider: ((Context) -> SecretKey)? = null

    fun getOrCreate(context: Context): Identity {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val deviceId = prefs.getString(KEY_DEVICE_ID, null)
        val deviceName = prefs.getString(KEY_DEVICE_NAME, null)
        val existingPubkey = prefs.getString(KEY_PUBKEY, null)
        val existingEncPriv = prefs.getString(KEY_ENC_PRIV, null)
        val existingEncIv = prefs.getString(KEY_ENC_IV, null)
        val persistedRepairState = prefs.getBoolean(KEY_REQUIRES_REPAIR, false)

        // Check if valid protected identity already exists
        if (deviceId != null && existingPubkey != null && existingEncPriv != null && existingEncIv != null) {
            val seed = loadPrivateKeySeed(context)
            if (seed != null) {
                try {
                    val privParams = Ed25519PrivateKeyParameters(seed, 0)
                    val expectedPubkey = privParams.generatePublicKey().encoded.joinToString("") { "%02x".format(it) }
                    if (existingPubkey.equals(expectedPubkey, ignoreCase = true)) {
                        return Identity(
                            deviceId = deviceId,
                            deviceName = deviceName ?: Build.MODEL ?: "Nasend Device",
                            pubkeyHex = existingPubkey.lowercase(),
                            requiresRepair = persistedRepairState
                        )
                    }
                } finally {
                    seed.fill(0)
                }
            }
        }

        // Determine if this is a legacy random-byte identity that lacked a protected private key or corrupted key
        val isLegacy = existingPubkey != null && existingEncPriv == null
        val isCorruptOrReplaced = existingPubkey != null

        // Invalidate legacy trust records when identity material changes
        if (isCorruptOrReplaced) {
            invalidateLegacyTrust()
        }

        // Generate a real Ed25519 keypair
        val kpg = Ed25519KeyPairGenerator()
        kpg.init(Ed25519KeyGenerationParameters(SecureRandom()))
        val keyPair = kpg.generateKeyPair()

        val privParams = keyPair.private as Ed25519PrivateKeyParameters
        val pubParams = keyPair.public as Ed25519PublicKeyParameters

        val privBytes = privParams.encoded // 32 bytes
        val pubkeyHex = pubParams.encoded.joinToString("") { "%02x".format(it) }

        // Protect private key seed with platform facilities (Android Keystore / hardware-backed AES-GCM)
        val (iv, ciphertext) = encryptWithKeystore(context, privBytes)
        privBytes.fill(0) // Wipe from memory

        val finalDeviceId = deviceId ?: UUID.randomUUID().toString()
        val finalDeviceName = deviceName ?: Build.MODEL ?: "Nasend Device"
        val requiresRepair = isLegacy || isCorruptOrReplaced

        prefs.edit()
            .putString(KEY_DEVICE_ID, finalDeviceId)
            .putString(KEY_DEVICE_NAME, finalDeviceName)
            .putString(KEY_PUBKEY, pubkeyHex)
            .putString(KEY_ENC_PRIV, Base64.getEncoder().encodeToString(ciphertext))
            .putString(KEY_ENC_IV, Base64.getEncoder().encodeToString(iv))
            .putBoolean(KEY_REQUIRES_REPAIR, requiresRepair)
            .apply()

        return Identity(
            deviceId = finalDeviceId,
            deviceName = finalDeviceName,
            pubkeyHex = pubkeyHex,
            requiresRepair = requiresRepair
        )
    }

    private fun invalidateLegacyTrust() {
        try {
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                try {
                    com.nas.app.NasApplication.instance.database.trustedDeviceDao().revokeAll()
                } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    /**
     * Signs an arbitrary message with the platform-protected Ed25519 private key.
     * Returns a 128-character lowercase hex string signature.
     */
    fun sign(context: Context, message: ByteArray): String {
        val seed = loadPrivateKeySeed(context)
            ?: throw IllegalStateException("Private key seed not available. Device requires re-initialization.")
        try {
            val privParams = Ed25519PrivateKeyParameters(seed, 0)
            val signer = Ed25519Signer()
            signer.init(true, privParams)
            signer.update(message, 0, message.size)
            val sig = signer.generateSignature()
            return sig.joinToString("") { "%02x".format(it) }
        } finally {
            seed.fill(0) // zeroize seed in memory
        }
    }

    /**
     * Verifies an Ed25519 signature against an expected public key.
     */
    fun verifySignature(pubkeyHex: String, message: ByteArray, signatureHex: String): Boolean {
        return try {
            val pubkeyBytes = validatePublicKey(pubkeyHex)
            val cleanSig = signatureHex.trim().lowercase()
            if (cleanSig.length != 128) return false

            val sigBytes = cleanSig.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            if (sigBytes.size != 64) return false

            val pubParams = Ed25519PublicKeyParameters(pubkeyBytes, 0)
            val verifier = Ed25519Signer()
            verifier.init(false, pubParams)
            verifier.update(message, 0, message.size)
            verifier.verifySignature(sigBytes)
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Validates that a public key is exactly 64 hex characters (32 bytes)
     * and represents a valid Ed25519 curve point.
     */
    fun validatePublicKey(pubkeyHex: String): ByteArray {
        val clean = pubkeyHex.trim().lowercase()
        require(clean.length == 64) { "Invalid public key length: expected 64 hex characters, got ${clean.length}" }
        val bytes = clean.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        require(bytes.size == 32) { "Invalid public key byte length: expected 32, got ${bytes.size}" }
        Ed25519PublicKeyParameters(bytes, 0)
        return bytes
    }

    fun sha256(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(input.toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    private fun loadPrivateKeySeed(context: Context): ByteArray? {
        val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
        val encPrivBase64 = prefs.getString(KEY_ENC_PRIV, null) ?: return null
        val encIvBase64 = prefs.getString(KEY_ENC_IV, null) ?: return null

        return try {
            val ciphertext = Base64.getDecoder().decode(encPrivBase64)
            val iv = Base64.getDecoder().decode(encIvBase64)
            decryptWithKeystore(context, iv, ciphertext)
        } catch (_: Exception) {
            null
        }
    }

    private fun encryptWithKeystore(context: Context, plaintext: ByteArray): Pair<ByteArray, ByteArray> {
        val secretKey = getOrCreateMasterKey(context)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return Pair(iv, ciphertext)
    }

    private fun decryptWithKeystore(context: Context, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        val secretKey = getOrCreateMasterKey(context)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        val spec = GCMParameterSpec(128, iv)
        cipher.init(Cipher.DECRYPT_MODE, secretKey, spec)
        return cipher.doFinal(ciphertext)
    }

    private fun getOrCreateMasterKey(context: Context): SecretKey {
        testMasterKeyProvider?.let { provider ->
            return provider(context)
        }

        return try {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(MASTER_KEY_ALIAS)) {
                val entry = keyStore.getEntry(MASTER_KEY_ALIAS, null) as KeyStore.SecretKeyEntry
                return entry.secretKey
            }

            val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            val spec = KeyGenParameterSpec.Builder(
                MASTER_KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()

            keyGenerator.init(spec)
            keyGenerator.generateKey()
        } catch (e: Exception) {
            throw SecurityException(
                "Hardware-backed Android Keystore is required for identity protection but is unavailable.",
                e
            )
        }
    }
}
