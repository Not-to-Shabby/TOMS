package ph.toms.conductor.ble

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PrefsRmBindingStore @Inject constructor(@ApplicationContext context: Context) : RmBindingStore {
    private val prefs = context.getSharedPreferences("toms_rm_machine", Context.MODE_PRIVATE)

    override var address: String?
        get() = prefs.getString("address", null)
        set(value) {
            prefs.edit().apply { if (value == null) remove("address") else putString("address", value) }.commit()
        }

    override var adoptionClosed: Boolean
        get() = prefs.getBoolean("adoption_closed", false)
        set(value) {
            prefs.edit().putBoolean("adoption_closed", value).commit()
        }
}
