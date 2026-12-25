package ph.toms.conductor.settings

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import ph.toms.conductor.security.SecretCipher

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DeviceConfigServerChangeTest {

    private val cipher = object : SecretCipher {
        override fun encrypt(plain: ByteArray) = ByteArray(12) + plain.map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
        override fun decrypt(blob: ByteArray): ByteArray? = blob.copyOfRange(12, blob.size).map { (it.toInt() xor 0x5A).toByte() }.toByteArray()
    }

    private val app: Context = ApplicationProvider.getApplicationContext()
    private fun config(context: Context = app) = PrefsDeviceConfig(context, cipher)

    @Before fun setUp() {
        app.getSharedPreferences("toms_device", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun enrolled() = config().also {
        it.setServerUrl("https://old.example")
        it.setDeviceToken("dev-1.old")
    }

    @Test fun `a different host, port or scheme drops the token, also after a restart`() {
        for (address in listOf("https://new.example", "https://old.example:8443", "http://old.example", "")) {
            val c = enrolled()
            c.setServerUrl(address)
            assertNull(address, c.deviceToken.value)
            assertNull(address, config().deviceToken.value)
        }
    }

    @Test fun `the same address written differently keeps the token`() {
        val c = enrolled()
        c.setServerUrl("HTTPS://OLD.example:443/")
        assertEquals("dev-1.old", c.deviceToken.value)
        assertEquals("dev-1.old", config().deviceToken.value)
    }

    @Test fun `a plain text token not yet migrated does not follow a new address either`() {
        app.getSharedPreferences("toms_device", Context.MODE_PRIVATE).edit()
            .putString("server_url", "https://old.example").putString("device_token", "dev-1.plain").commit()
        config().setServerUrl("https://new.example")
        assertNull(config().deviceToken.value)
    }

    @Test fun `address and token are saved together`() {
        enrolled().setServerAndToken("https://new.example", "dev-1.new")
        assertEquals("https://new.example", config().serverUrl.value)
        assertEquals("dev-1.new", config().deviceToken.value)
    }

    @Test fun `a failed save leaves both the old address and the old token`() {
        enrolled()
        val failing = FailOnce(app.getSharedPreferences("toms_device", Context.MODE_PRIVATE))
        val c = config(object : ContextWrapper(app) {
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = failing
        })
        failing.fail = true

        assertThrows(IOException::class.java) { c.setServerAndToken("https://new.example", "dev-1.new") }

        assertEquals("https://old.example", c.serverUrl.value)
        assertEquals("dev-1.old", c.deviceToken.value)
        assertEquals("https://old.example", config().serverUrl.value)
        assertEquals("dev-1.old", config().deviceToken.value)
    }

    /** The next commit applies the change in memory, as Android does, and then reports that it failed. */
    private class FailOnce(private val real: SharedPreferences) : SharedPreferences by real {
        var fail = false

        override fun edit(): SharedPreferences.Editor {
            val editor = real.edit()
            return object : SharedPreferences.Editor by editor {
                override fun putString(key: String?, value: String?) = apply { editor.putString(key, value) }
                override fun remove(key: String?) = apply { editor.remove(key) }
                override fun commit(): Boolean {
                    val ok = editor.commit()
                    return if (fail) false.also { fail = false } else ok
                }
            }
        }
    }
}
