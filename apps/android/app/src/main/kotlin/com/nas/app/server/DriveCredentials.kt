package com.nas.app.server

import android.content.Context
import com.nas.app.pairing.DeviceIdentity
import java.security.SecureRandom

/**
 * Credentials used by Windows File Explorer when it opens this device as a
 * WebDAV network drive. The password is generated once and kept on the device;
 * it is only handed out to devices that completed the 8-character pairing.
 */
class DriveCredentials(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("nasend_drive", Context.MODE_PRIVATE)

    companion object {
        private const val KEY_PASSWORD = "webdav_password"
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    }

    fun username(): String = DeviceIdentity.getOrCreate(appContext).deviceId

    fun password(): String {
        val stored = prefs.getString(KEY_PASSWORD, null)
        if (!stored.isNullOrBlank()) return stored
        return rotate()
    }

    fun rotate(): String {
        val random = SecureRandom()
        val chars = CharArray(19)
        for (i in chars.indices) {
            if (i == 4 || i == 9 || i == 14) {
                chars[i] = '-'
            } else {
                chars[i] = ALPHABET[random.nextInt(ALPHABET.length)]
            }
        }
        val generated = String(chars)
        prefs.edit().putString(KEY_PASSWORD, generated).apply()
        return generated
    }
}
