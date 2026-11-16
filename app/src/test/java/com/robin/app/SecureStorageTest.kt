package com.robin.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.robin.app.data.SecureStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SecureStorageTest {

    private lateinit var testSecretKey: SecretKey

    @Before
    fun setupKey() {
        val keyGen = KeyGenerator.getInstance("AES")
        keyGen.init(256)
        testSecretKey = keyGen.generateKey()
    }

    @Test
    fun testEncryptAndDecryptRoundTrip() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = SecureStorage(context) { testSecretKey }

        val key = "test_openai_key"
        val rawSecret = "sk-proj-abc123xyz789_SecretTokenValue"

        storage.putEncrypted(key, rawSecret)
        val decrypted = storage.getDecrypted(key)

        assertEquals("Decrypted value must match original secret", rawSecret, decrypted)

        // Verify that the stored raw shared preferences string is encrypted and NOT plaintext
        val prefs = context.getSharedPreferences("robin_secure", Context.MODE_PRIVATE)
        val storedRaw = prefs.getString(key, null)
        assertTrue("Stored preference must not be null", storedRaw != null)
        assertTrue("Stored preference must contain delimiter ]", storedRaw?.contains("]") == true)
        assertNotEquals("Stored preference must be ciphertext, not plaintext", rawSecret, storedRaw)

        // Remove key
        storage.remove(key)
        assertEquals("", storage.getDecrypted(key, defaultValue = ""))
    }

    @Test
    fun testEmptyOrBlankClearsEntry() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val storage = SecureStorage(context) { testSecretKey }

        val key = "blank_test_key"
        storage.putEncrypted(key, "something")
        assertEquals("something", storage.getDecrypted(key))

        storage.putEncrypted(key, "")
        assertEquals("default", storage.getDecrypted(key, defaultValue = "default"))
    }
}
