// The app's settings, kept as the iOS app keeps them in its user defaults: Config's configuration as one JSON value
// (`umbra-wallet-config`), the prover's threads (`umbra-prover-threads`), the last proof made on this device
// (`umbra-prover-last-proof`) and the dApp addresses Config lists (`umbra-dapps`, a JSON array of texts). On the device
// they are one SharedPreferences file of the app's, which no backup takes (the app allows none); the JVM tests use a
// store in memory. Nothing in them is secret.
//
// Android's stand-in for the iOS app's `UserDefaults.standard`.

package umbra.app

import android.content.Context
import android.content.SharedPreferences

/** A store of settings by key: what the app reads and writes of `UserDefaults` on iOS. */
interface SettingsStore {
    fun string(key: String): String?

    fun setString(key: String, value: String)

    /** The integer kept under `key`; 0 when there is none (`UserDefaults.integer(forKey:)`). */
    fun int(key: String): Int

    fun setInt(key: String, value: Int)

    fun remove(key: String)
}

/** Settings in memory: the JVM tests', and the app's until the application gives its own. */
class MemorySettings : SettingsStore {
    private val values = HashMap<String, Any>()

    @Synchronized
    override fun string(key: String): String? = values[key] as? String

    @Synchronized
    override fun setString(key: String, value: String) {
        values[key] = value
    }

    @Synchronized
    override fun int(key: String): Int = values[key] as? Int ?: 0

    @Synchronized
    override fun setInt(key: String, value: Int) {
        values[key] = value
    }

    @Synchronized
    override fun remove(key: String) {
        values.remove(key)
    }
}

/** The settings in one of the app's SharedPreferences files. */
class PreferencesSettings(private val preferences: SharedPreferences) : SettingsStore {
    override fun string(key: String): String? = try {
        preferences.getString(key, null)
    } catch (e: ClassCastException) {
        null
    }

    override fun setString(key: String, value: String) {
        preferences.edit().putString(key, value).apply()
    }

    override fun int(key: String): Int = try {
        preferences.getInt(key, 0)
    } catch (e: ClassCastException) {
        0
    }

    override fun setInt(key: String, value: Int) {
        preferences.edit().putInt(key, value).apply()
    }

    override fun remove(key: String) {
        preferences.edit().remove(key).apply()
    }
}

/** Where the app's settings are kept: `use` gives the device's at the application's start. */
object Settings {
    /** The name of the SharedPreferences file. */
    const val FILE = "umbra-settings"

    @Volatile
    var store: SettingsStore = MemorySettings()

    /** Keeps the settings in the app's SharedPreferences file from now on. */
    fun use(context: Context) {
        store = PreferencesSettings(context.getSharedPreferences(FILE, Context.MODE_PRIVATE))
    }
}
