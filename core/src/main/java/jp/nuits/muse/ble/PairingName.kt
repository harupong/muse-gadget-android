package jp.nuits.muse.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log

/** Only an accepted rename gives the SDK a name to restore. */
internal class PairingName private constructor(private val original: String, private val temporary: String) {
    companion object {
        fun change(original: String?, temporary: String, setName: (String) -> Boolean): PairingName? {
            if (original.isNullOrBlank() || original == temporary) return null
            return try {
                if (setName(temporary)) PairingName(original, temporary) else null
            } catch (_: SecurityException) {
                null
            }
        }
    }

    /** Do not undo a name chosen by the user during pairing. */
    fun restore(current: String?, setName: (String) -> Boolean): Boolean {
        if (!current.isNullOrBlank() && current != temporary && current != original) return true
        return setName(original)
    }
}

/** Runs on the main looper, retaining only application context while Bluetooth is off. */
@SuppressLint("MissingPermission")
internal class RestoreAdapterName(
    private val app: Context,
    private val adapter: BluetoothAdapter,
    private val saved: PairingName,
) : BroadcastReceiver() {
    private var registered = false

    fun start() {
        if (restoreIfEnabled()) return
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(this, filter, Context.RECEIVER_EXPORTED)
        else app.registerReceiver(this, filter)
        registered = true
        // Bluetooth may have become ready while the receiver was being registered.
        restoreIfEnabled()
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (registered && intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) restoreIfEnabled()
    }

    private fun restoreIfEnabled(): Boolean {
        try {
            if (!adapter.isEnabled) return false
            if (!saved.restore(adapter.name, adapter::setName)) {
                if (!adapter.isEnabled) return false
                Log.w("MuseBLE", "Bluetooth adapter refused to restore the device name")
            }
        } catch (_: SecurityException) {
            Log.w("MuseBLE", "Bluetooth permission revoked before restoring the device name")
        }
        if (registered) {
            registered = false
            app.unregisterReceiver(this)
        }
        return true
    }
}
