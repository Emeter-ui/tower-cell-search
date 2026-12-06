package com.scantowercell

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.telephony.AccessNetworkConstants.AccessNetworkType
import android.telephony.RadioAccessSpecifier
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Root-side helper. It is NOT used inside the app process — PhoneLock runs it as
 *
 *   su -c "CLASSPATH=<this apk> app_process /system/bin com.scantowercell.RootLock <cmd> ..."
 *
 * Running as uid 0 lets us call the hidden ITelephony binder methods that need
 * MODIFY_PHONE_STATE (root/system uids pass every permission check):
 *
 *  - setSystemSelectionChannels  → restricts the modem to a band and/or a list
 *    of channels (EARFCN / NR-ARFCN / UARFCN). Empty list = no restriction.
 *    This is the AOSP API that goes down to IRadio.setSystemSelectionChannels,
 *    which Qualcomm's RIL implements. It cannot pin a PCI.
 *  - setAllowedNetworkTypesForReason → optional "LTE only" etc.
 *
 * Commands (all print exactly one line "RESULT:{json}"):
 *   lock   <subId> <ran:LTE|NR|WCDMA> <band|0> <channel|-1>
 *   unlock <subId>
 *   get    <subId>
 *   setnet <subId> <bitmask>          (allowed network types, reason USER)
 */
object RootLock {

    private const val ALLOWED_REASON_USER = 0

    @JvmStatic
    fun main(args: Array<String>) {
        val out = JSONObject()
        try {
            val tel = telephony()
            when (args.getOrNull(0)) {
                "lock" -> {
                    val subId = args[1].toInt()
                    val ran = ranOf(args[2])
                    val band = args[3].toInt()
                    val channel = args[4].toInt()
                    val spec = RadioAccessSpecifier(
                        ran,
                        if (band > 0) intArrayOf(band) else IntArray(0),
                        if (channel >= 0) intArrayOf(channel) else IntArray(0),
                    )
                    out.put("modemAccepted", setChannels(tel, subId, listOf(spec)))
                    out.put("current", getChannels(tel, subId))
                    out.put("ok", true)
                }
                "unlock" -> {
                    val subId = args[1].toInt()
                    out.put("modemAccepted", setChannels(tel, subId, emptyList()))
                    out.put("current", getChannels(tel, subId))
                    out.put("ok", true)
                }
                "get" -> {
                    val subId = args[1].toInt()
                    out.put("current", getChannels(tel, subId))
                    out.put("allowedNetworkTypes", getAllowed(tel, subId) ?: JSONObject.NULL)
                    out.put("ok", true)
                }
                "setnet" -> {
                    val subId = args[1].toInt()
                    val mask = args[2].toLong()
                    val prev = getAllowed(tel, subId)
                    val m = findMethod(tel, "setAllowedNetworkTypesForReason")
                        ?: throw IllegalStateException("setAllowedNetworkTypesForReason not available (needs Android 12+)")
                    val r = m.invoke(tel, subId, ALLOWED_REASON_USER, mask)
                    out.put("previous", prev ?: JSONObject.NULL)
                    out.put("result", r?.toString() ?: JSONObject.NULL)
                    out.put("ok", true)
                }
                else -> throw IllegalArgumentException("unknown command ${args.getOrNull(0)}")
            }
        } catch (t: Throwable) {
            val root = generateSequence(t) { it.cause }.last()
            out.put("ok", false)
            out.put("error", "${root.javaClass.simpleName}: ${root.message}")
        }
        println("RESULT:$out")
        System.out.flush()
        // Binder threads are non-daemon; exit explicitly.
        System.exit(0)
    }

    private fun ranOf(s: String): Int = when (s.uppercase()) {
        "LTE" -> AccessNetworkType.EUTRAN
        "NR" -> AccessNetworkType.NGRAN
        "WCDMA" -> AccessNetworkType.UTRAN
        else -> throw IllegalArgumentException("RAT $s cannot be locked")
    }

    private fun telephony(): Any {
        val sm = Class.forName("android.os.ServiceManager")
        val binder = sm.getMethod("getService", String::class.java).invoke(null, "phone") as? IBinder
            ?: throw IllegalStateException("phone service not found")
        val stub = Class.forName("com.android.internal.telephony.ITelephony\$Stub")
        return stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!
    }

    private fun findMethod(target: Any, name: String): Method? =
        target.javaClass.methods.firstOrNull { it.name == name }

    /**
     * Returns true/false as reported by the modem, or null if the call was sent
     * but no confirmation arrived within the timeout.
     */
    private fun setChannels(tel: Any, subId: Int, specs: List<RadioAccessSpecifier>): Any {
        val m = findMethod(tel, "setSystemSelectionChannels")
            ?: throw IllegalStateException("setSystemSelectionChannels not available (needs Android 11+)")
        val latch = CountDownLatch(1)
        var result: Boolean? = null
        val callback = booleanConsumer { v -> result = v; latch.countDown() }
        m.invoke(tel, specs, subId, callback)
        if (callback == null || !latch.await(10, TimeUnit.SECONDS)) return JSONObject.NULL
        return result ?: JSONObject.NULL
    }

    private fun getChannels(tel: Any, subId: Int): Any {
        val m = findMethod(tel, "getSystemSelectionChannels") ?: return JSONObject.NULL // Android 12+
        return try {
            @Suppress("UNCHECKED_CAST")
            val list = m.invoke(tel, subId) as? List<RadioAccessSpecifier> ?: return JSONArray()
            val arr = JSONArray()
            for (s in list) {
                arr.put(JSONObject().apply {
                    put("ran", s.radioAccessNetwork)
                    put("bands", JSONArray(s.bands?.toList() ?: emptyList<Int>()))
                    put("channels", JSONArray(s.channels?.toList() ?: emptyList<Int>()))
                })
            }
            arr
        } catch (t: Throwable) {
            JSONObject.NULL
        }
    }

    private fun getAllowed(tel: Any, subId: Int): Long? {
        val m = findMethod(tel, "getAllowedNetworkTypesForReason") ?: return null
        return try { (m.invoke(tel, subId, ALLOWED_REASON_USER) as Number).toLong() } catch (_: Throwable) { null }
    }

    /**
     * Builds an IBooleanConsumer (oneway AIDL, single method accept(boolean))
     * backed by a local Binder, so we learn whether the modem accepted the
     * request. Returns null if the hidden interface is missing — the
     * telephony service accepts a null callback.
     */
    private fun booleanConsumer(onResult: (Boolean) -> Unit): Any? {
        val descriptor = "com.android.internal.telephony.IBooleanConsumer"
        return try {
            val stub = Class.forName("$descriptor\$Stub")
            val binder = object : Binder() {
                override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
                    if (code == IBinder.FIRST_CALL_TRANSACTION) {
                        data.enforceInterface(descriptor)
                        onResult(data.readInt() != 0)
                        return true
                    }
                    return super.onTransact(code, data, reply, flags)
                }
            }
            stub.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
        } catch (_: Throwable) {
            null
        }
    }
}
