package org.micam.lisa.core

import android.util.Log

/**
 * Maximum-verbosity logging for micam-lisa camera apps, emitted to logcat.
 *
 * Enabled by default (debug-first project); toggle at runtime via
 * adb: `am start --es cmd verbose --ez on true|false` (MainActivity wires
 * this to [setVerboseEnabled] and mirrors it to the eis-engine controller).
 * Every call site is a one-liner `VerboseLog.i(...)` / `VerboseLog.d(...)` /
 * `VerboseLog.v(...)`; when disabled the cost is a volatile read.
 *
 * Tags remain stable per subsystem (CameraCore/EisEngine/AdbControl/...)
 * so filtering keeps working — verbose lines carry a `V/` prefix inside
 * the message for easy grepping (`grep 'V/'`). `v` maps to logcat VERBOSE
 * priority, `d` to DEBUG, `i` to INFO, so all of them show with:
 *
 *   adb logcat -s CameraCore:V EisEngine:V AdbControl:V MiCamLisa:V \
 *              VerboseLog:V FaceTrace:V PostProcess:V TimelapseMuxer:V \
 *              BarcodeAnalyzer:V FaceAnalyzer:V GestureAnalyzer:V \
 *              CaptureProbe:V Camera2Test:V
 *   adb logcat *:V | grep ' V/ '        # every app verbose line
 *
 * Helper: `camera-ui/scripts/capture-logcat.sh` (evidence bundle) and
 * `camera-ui/scripts/adb-control.sh logs` (live verbose stream).
 */
object VerboseLog {

    @Volatile
    var enabled: Boolean = true // debug-first project; toggle via adb cmd verbose

    fun setVerboseEnabled(on: Boolean) {
        enabled = on
        Log.i(TAG, "verbose logging ${if (on) "ENABLED" else "DISABLED"}")
    }

    fun v(tag: String, msg: String) {
        if (enabled) Log.v(tag, "V/ $msg")
    }

    fun d(tag: String, msg: String) {
        if (enabled) Log.d(tag, "V/ $msg")
    }

    fun i(tag: String, msg: String) {
        if (enabled) Log.i(tag, "V/ $msg")
    }

    fun w(tag: String, msg: String) {
        if (enabled) Log.w(tag, "V/ $msg")
    }

    fun e(tag: String, msg: String) {
        if (enabled) Log.e(tag, "V/ $msg")
    }

    private const val TAG = "VerboseLog"
}
