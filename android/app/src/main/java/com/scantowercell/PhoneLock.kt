package com.scantowercell

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.telephony.SubscriptionManager
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Locks the PHONE's own modem (e.g. a Glo SIM) to a band / channel picked from
 * a scan. Android only lets privileged code do this, so the actual work runs
 * as root via [RootLock]. Without root we can only open the hidden phone-info
 * / service menus.
 *
 * Every public method returns a JSONObject with "ok" plus details or "error".
 */
class PhoneLock(private val app: Application) {

    private val prefs = app.getSharedPreferences("phone_lock", Context.MODE_PRIVATE)

    // TelephonyManager.NETWORK_TYPE_BITMASK_LTE | NETWORK_TYPE_BITMASK_LTE_CA
    private val bitmaskLteOnly = (1L shl 12) or (1L shl 18)

    /** Cheap status — never invokes su. */
    fun info(): JSONObject = JSONObject().apply {
        put("ok", true)
        put("apiLevel", Build.VERSION.SDK_INT)
        put("supported", Build.VERSION.SDK_INT >= 30)
        put("chipset", chipset())
        put("rootKnown", prefs.contains("rooted"))
        put("rooted", prefs.getBoolean("rooted", false))
        put("active", activeLockJson() ?: JSONObject.NULL)
    }

    fun checkRoot(): JSONObject {
        val r = runShell("id", 30)
        val rooted = r.exit == 0 && r.stdout.contains("uid=0")
        prefs.edit().putBoolean("rooted", rooted).apply()
        return info().apply {
            if (!rooted) put("rootDetail", r.error ?: r.stdout.ifBlank { r.stderr }.take(300))
        }
    }

    fun lock(
        subIdOrNegative: Int,
        rat: String,
        band: Int,
        channel: Int,
        pci: Int,
        forceLteOnly: Boolean,
        label: String,
    ): JSONObject {
        if (Build.VERSION.SDK_INT < 30) return err("Cell/band lock needs Android 11 or newer.")
        val ratU = rat.uppercase()
        if (ratU !in setOf("LTE", "NR", "WCDMA")) return err("$rat cells can't be locked — only LTE, 5G NR and WCDMA.")
        if (band <= 0 && channel < 0) return err("Need a band or a channel to lock to.")
        val subId = resolveSubId(subIdOrNegative)

        var previousMask: Long? = null
        if (forceLteOnly && ratU == "LTE") {
            val n = runRootLock("setnet $subId $bitmaskLteOnly")
            if (!n.optBoolean("ok")) return n
            if (!n.isNull("previous")) previousMask = n.getLong("previous")
        }

        val res = runRootLock("lock $subId $ratU $band $channel")
        if (!res.optBoolean("ok")) return res
        if (res.opt("modemAccepted") == false) {
            res.put("ok", false)
            res.put("error", "The modem rejected the lock request (its RIL may not support channel selection).")
            return res
        }

        val edit = prefs.edit()
            .putInt("subId", subId).putString("rat", ratU).putInt("band", band)
            .putInt("channel", channel).putInt("pci", pci).putString("label", label)
            .putLong("sinceMs", System.currentTimeMillis())
        // Keep the ORIGINAL mask if we're re-locking on top of an existing lock.
        if (previousMask != null && !prefs.contains("prevMask")) edit.putLong("prevMask", previousMask)
        edit.apply()
        res.put("active", activeLockJson())
        return res
    }

    fun unlock(subIdOrNegative: Int): JSONObject {
        val subId = if (subIdOrNegative < 0 && prefs.contains("subId")) prefs.getInt("subId", -1)
                    else resolveSubId(subIdOrNegative)
        val res = runRootLock("unlock $subId")
        if (!res.optBoolean("ok")) return res
        if (prefs.contains("prevMask")) {
            val n = runRootLock("setnet $subId ${prefs.getLong("prevMask", 0)}")
            if (!n.optBoolean("ok")) res.put("warning", "Unlocked, but restoring network mode failed: ${n.optString("error")}")
        }
        prefs.edit().clear().putBoolean("rooted", true).apply()
        res.put("active", JSONObject.NULL)
        return res
    }

    fun query(subIdOrNegative: Int): JSONObject =
        runRootLock("get ${resolveSubId(subIdOrNegative)}").apply { put("active", activeLockJson() ?: JSONObject.NULL) }

    /** Opens the hidden phone-info / service-mode menu. Root makes non-exported ones reachable. */
    fun openEngineeringMenu(): JSONObject {
        val candidates = listOf(
            "com.android.phone/com.android.phone.settings.RadioInfo",
            "com.android.settings/com.android.settings.RadioInfo",
            "com.sec.android.RilServiceModeApp/com.sec.android.RilServiceModeApp.ServiceModeApp",
        )
        for (c in candidates) {
            try {
                val i = Intent(Intent.ACTION_MAIN).setComponent(ComponentName.unflattenFromString(c))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                app.startActivity(i)
                return JSONObject().put("ok", true).put("opened", c)
            } catch (_: Exception) { /* not exported / absent */ }
        }
        if (prefs.getBoolean("rooted", false)) {
            for (c in candidates) {
                val r = runShell("am start -n $c", 15)
                if (r.exit == 0 && !r.stdout.contains("Error") && !r.stderr.contains("Error")) {
                    return JSONObject().put("ok", true).put("opened", c).put("viaRoot", true)
                }
            }
        }
        // Last resort: dialer with the testing code typed in.
        return try {
            app.startActivity(
                Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode("*#*#4636#*#*")))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            JSONObject().put("ok", true).put("opened", "dialer")
                .put("hint", "If the menu didn't open, retype *#*#4636#*#* (Samsung: *#2263# for band selection).")
        } catch (e: Exception) {
            err("Could not open any engineering menu: ${e.message}")
        }
    }

    // --- internals ---

    private fun activeLockJson(): JSONObject? {
        if (!prefs.contains("rat")) return null
        return JSONObject().apply {
            put("subId", prefs.getInt("subId", -1))
            put("rat", prefs.getString("rat", null))
            put("band", prefs.getInt("band", 0))
            put("channel", prefs.getInt("channel", -1))
            put("pci", prefs.getInt("pci", -1))
            put("label", prefs.getString("label", ""))
            put("sinceMs", prefs.getLong("sinceMs", 0))
            put("forcedLteOnly", prefs.contains("prevMask"))
        }
    }

    private fun resolveSubId(v: Int): Int =
        if (v >= 0) v else SubscriptionManager.getDefaultDataSubscriptionId()

    private fun chipset(): String {
        val soc = if (Build.VERSION.SDK_INT >= 31) "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}".trim() else ""
        return soc.ifBlank { Build.HARDWARE ?: "unknown" }
    }

    private fun runRootLock(args: String): JSONObject {
        val apk = app.applicationInfo.sourceDir
        val cmd = "CLASSPATH='$apk' /system/bin/app_process /system/bin com.scantowercell.RootLock $args"
        val r = runShell(cmd, 40)
        if (r.error != null) return err(r.error)
        val line = r.stdout.lineSequence().firstOrNull { it.startsWith("RESULT:") }
            ?: return err(
                if (r.stderr.contains("denied", true) || r.stdout.contains("denied", true) || r.exit == 1 && r.stdout.isBlank())
                    "Root access denied. Grant this app superuser in Magisk/KernelSU."
                else "Root helper gave no result (exit ${r.exit}): ${(r.stderr + r.stdout).take(400)}"
            )
        return try { JSONObject(line.removePrefix("RESULT:")) } catch (e: Exception) { err("Bad helper output: $line") }
    }

    private data class ShellResult(val exit: Int, val stdout: String, val stderr: String, val error: String?)

    private fun runShell(cmd: String, timeoutSec: Long): ShellResult {
        return try {
            val p = ProcessBuilder("su", "-c", cmd).start()
            p.outputStream.close()
            var out = ""
            var errText = ""
            val tOut = Thread { out = p.inputStream.bufferedReader().readText() }.apply { start() }
            val tErr = Thread { errText = p.errorStream.bufferedReader().readText() }.apply { start() }
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroy()
                return ShellResult(-1, out, errText, "Timed out waiting for root (did you answer the superuser prompt?)")
            }
            tOut.join(2000); tErr.join(2000)
            ShellResult(p.exitValue(), out, errText, null)
        } catch (e: java.io.IOException) {
            ShellResult(-1, "", "", "This phone is not rooted (no 'su' binary found).")
        }
    }

    private fun err(msg: String) = JSONObject().put("ok", false).put("error", msg)
}
