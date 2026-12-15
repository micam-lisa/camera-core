package org.micam.lisa.core

import android.util.Log

/**
 * Maximum-verbosity logging for micam-lisa camera apps.
 *
 * Enabled by default (debug-first project); toggle at runtime via
 * adb: `am start --es cmd verbose --ez on true|false` (MainActivity wires
 * this to [setEnabled]). Every call site is a one-liner `VerboseLog.i(...)`
 * / `VerboseLog.d(...)`; when disabled the cost is a volatile read.
 *
 * Tags remain stable per subsystem (CameraCore/EisEngine/...) so
 * `logcat -s CameraCore:V` style filtering keeps working — verbose lines
 * carry a `V/` prefix inside the message for easy grepping.
 */
object VerboseLog {

    @Volatile
    var enabled: Boolean = true // debug-first project; toggle via adb cmd verbose

    fun setVerboseEnabled(on: Boolean) {
        enabled = on
        Log.i(TAG, "verbose logging ${if (on) "ENABLED" else "DISABLED"}")
    }

    fun d(tag: String, msg: String) {
        if (enabled) Log.d(tag, "V/ $msg")
    }

    fun v(tag: String, msg: String) {
        if (enabled) Log.v(tag, "V/ $msg")
    }

    fun i(tag: String, msg: String) {
        if (enabled) Log.i(tag, "V/ $msg")
    }

    private const val TAG = "VerboseLog"
}
