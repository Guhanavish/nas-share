package com.nas.app

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import com.nas.app.pairing.DeviceIdentity
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.security.SecureRandom
import javax.crypto.spec.SecretKeySpec

class DeviceIdentityTest {

    private lateinit var testContext: Context
    private val memoryStore = mutableMapOf<String, Any?>()

    @Before
    fun setUp() {
        memoryStore.clear()
        val fakePrefs = createFakeSharedPreferences(memoryStore)
        testContext = object : ContextWrapper(null) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences {
                return fakePrefs
            }
            override fun getApplicationContext(): Context {
                return this
            }
        }

        // Set up test-only master key provider
        val testKeyBytes = ByteArray(32).apply { SecureRandom().nextBytes(this) }
        val testKey = SecretKeySpec(testKeyBytes, "AES")
        DeviceIdentity.testMasterKeyProvider = { testKey }
    }

    @After
    fun tearDown() {
        DeviceIdentity.testMasterKeyProvider = null
    }

    @Test
    fun testProductionFailsClosedWithoutKeystore() {
        // Clear test provider to simulate production environment without AndroidKeyStore
        DeviceIdentity.testMasterKeyProvider = null

        assertThrows(SecurityException::class.java) {
            DeviceIdentity.getOrCreate(testContext)
        }
    }

    @Test
    fun testIdentityPersistenceAndSignatureVerification() {
        val identity1 = DeviceIdentity.getOrCreate(testContext)
        assertNotNull(identity1.deviceId)
        assertNotNull(identity1.pubkeyHex)
        assertEquals(64, identity1.pubkeyHex.length)
        assertFalse(identity1.requiresRepair)

        // Sign test message
        val message = "nasend-auth-challenge-test-payload".toByteArray(Charsets.UTF_8)
        val signature = DeviceIdentity.sign(testContext, message)
        assertEquals(128, signature.length)

        // Verify with persisted public key
        assertTrue(DeviceIdentity.verifySignature(identity1.pubkeyHex, message, signature))

        // Verify failure with tampered message
        val tamperedMsg = "tampered-payload".toByteArray(Charsets.UTF_8)
        assertFalse(DeviceIdentity.verifySignature(identity1.pubkeyHex, tamperedMsg, signature))

        // Simulate process restart: call getOrCreate again
        val identity2 = DeviceIdentity.getOrCreate(testContext)
        assertEquals(identity1.deviceId, identity2.deviceId)
        assertEquals(identity1.pubkeyHex, identity2.pubkeyHex)
        assertFalse(identity2.requiresRepair)
    }

    @Test
    fun testCorruptProtectedKeyFailsSafelyAndRequiresRepair() {
        // Initial setup
        val identity1 = DeviceIdentity.getOrCreate(testContext)

        // Corrupt the encrypted private key in preferences
        memoryStore["enc_priv_key"] = "corrupted_base64_data_invalid"

        // Restart with corrupted key: should generate replacement and set requiresRepair = true
        val repairedIdentity = DeviceIdentity.getOrCreate(testContext)
        assertTrue(repairedIdentity.requiresRepair)
        assertNotEquals(identity1.pubkeyHex, repairedIdentity.pubkeyHex)

        // Ensure requiresRepair persists across subsequent restarts
        val restartAgain = DeviceIdentity.getOrCreate(testContext)
        assertTrue(restartAgain.requiresRepair)
    }

    private fun createFakeSharedPreferences(store: MutableMap<String, Any?>): SharedPreferences {
        val editorHandler = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "putString" -> {
                    store[args[0] as String] = args[1]
                    proxy
                }
                "putBoolean" -> {
                    store[args[0] as String] = args[1]
                    proxy
                }
                "apply", "commit" -> true
                else -> proxy
            }
        }
        val editor = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
            editorHandler
        ) as SharedPreferences.Editor

        val prefsHandler = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "getString" -> store[args[0] as String] as? String ?: args[1]
                "getBoolean" -> store[args[0] as String] as? Boolean ?: args[1]
                "edit" -> editor
                else -> null
            }
        }
        return Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
            prefsHandler
        ) as SharedPreferences
    }
}
