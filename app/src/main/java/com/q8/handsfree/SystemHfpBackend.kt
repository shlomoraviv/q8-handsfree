package com.q8.handsfree

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Parcelable
import android.os.SystemClock
import android.telecom.TelecomManager
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object Refl {
    fun call(target: Any, name: String, vararg args: Any?): Any? {
        val m = target.javaClass.methods.firstOrNull { it.name == name && it.parameterTypes.size == args.size }
            ?: throw NoSuchMethodException(name)
        try {
            return m.invoke(target, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    fun get(target: Any, name: String): Any? = try {
        call(target, name)
    } catch (_: Throwable) {
        null
    }
}

fun registerExported(c: Context, r: BroadcastReceiver, f: IntentFilter) {
    if (Build.VERSION.SDK_INT >= 33) c.registerReceiver(r, f, Context.RECEIVER_EXPORTED)
    else c.registerReceiver(r, f)
}

/**
 * "System" mode – uses Android's own Bluetooth HFP-client (HEADSET_CLIENT) profile.
 * Works when the player's Bluetooth stack has the hands-free role enabled (some players
 * do by default; on others it can be enabled with root). In this mode the voice audio is
 * routed through the player's speaker and microphone.
 */
@SuppressLint("MissingPermission")
class SystemHfpBackend(
    private val ctx: Context,
    private val device: BluetoothDevice,
    private val proxy: Any
) : Backend {

    companion object {
        const val PROFILE = 16 // BluetoothProfile.HEADSET_CLIENT
        const val ACTION_CONN = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED"
        const val ACTION_AUDIO = "android.bluetooth.headsetclient.profile.action.AUDIO_STATE_CHANGED"
        const val ACTION_AG_EVENT = "android.bluetooth.headsetclient.profile.action.AG_EVENT"
        const val ACTION_CALL = "android.bluetooth.headsetclient.profile.action.AG_CALL_CHANGED"
        const val EXTRA_CALL = "android.bluetooth.headsetclient.extra.CALL"
        const val EXTRA_SIGNAL = "android.bluetooth.headsetclient.extra.NETWORK_SIGNAL_STRENGTH"
        const val EXTRA_BATTERY = "android.bluetooth.headsetclient.extra.BATTERY_LEVEL"
        const val EXTRA_NETWORK = "android.bluetooth.headsetclient.extra.NETWORK_STATUS"

        /** Returns the HEADSET_CLIENT proxy, or null if the profile is not available. Must not run on main thread. */
        fun probe(ctx: Context, timeoutMs: Long): Any? {
            val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
            val latch = CountDownLatch(1)
            var result: Any? = null
            val ok = try {
                adapter.getProfileProxy(ctx, object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, p: BluetoothProfile) {
                        result = p
                        latch.countDown()
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                }, PROFILE)
            } catch (_: Throwable) {
                false
            }
            if (!ok) return null
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            return result
        }

        fun close(ctx: Context, proxy: Any) {
            try {
                ctx.getSystemService(BluetoothManager::class.java)?.adapter
                    ?.closeProfileProxy(PROFILE, proxy as BluetoothProfile)
            } catch (_: Throwable) {
            }
        }
    }

    override val name = "system"
    override val supportsAudioSwitch = true

    private val thread = HandlerThread("hfp-system").apply { start() }
    private val handler = Handler(thread.looper)
    private val callsById = LinkedHashMap<Int, CallInfo>()
    @Volatile private var running = false
    private var pollWorks = true
    private var lastConnectAttempt = 0L
    private var audioRequested = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            handler.post { onBroadcast(i) }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                poll()
            } catch (_: Throwable) {
            }
            handler.postDelayed(this, if (HfState.calls.isEmpty()) 2000L else 1000L)
        }
    }

    override fun start() {
        running = true
        val f = IntentFilter().apply {
            addAction(ACTION_CONN); addAction(ACTION_AUDIO); addAction(ACTION_AG_EVENT); addAction(ACTION_CALL)
        }
        try {
            registerExported(ctx, receiver, f)
        } catch (_: Throwable) {
        }
        HfState.update { mode = "מערכת (שמע דרך הנגן)"; conn = Conn.CONNECTING }
        handler.post(tick)
    }

    override fun stop() {
        running = false
        try {
            ctx.unregisterReceiver(receiver)
        } catch (_: Throwable) {
        }
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        close(ctx, proxy)
    }

    override fun kick() {
        lastConnectAttempt = 0
    }

    private fun poll() {
        val state = try {
            (Refl.call(proxy, "getConnectionState", device) as? Int) ?: 0
        } catch (_: Throwable) {
            0
        }
        if (state != BluetoothProfile.STATE_CONNECTED) {
            HfState.update {
                conn = if (state == BluetoothProfile.STATE_CONNECTING) Conn.CONNECTING else Conn.DISCONNECTED
                calls = emptyList()
            }
            callsById.clear()
            val now = SystemClock.elapsedRealtime()
            if (state == BluetoothProfile.STATE_DISCONNECTED && now - lastConnectAttempt > 20_000) {
                lastConnectAttempt = now
                tryConnect()
            }
            return
        }
        if (HfState.conn != Conn.CONNECTED) HfState.update { conn = Conn.CONNECTED; lastError = "" }

        var list: List<CallInfo>? = null
        if (pollWorks) {
            try {
                val raw = Refl.call(proxy, "getCurrentCalls", device) as? List<*>
                if (raw != null) list = raw.mapNotNull { if (it != null) toCallInfo(it) else null }
                else pollWorks = false
            } catch (_: Throwable) {
                pollWorks = false
            }
        }
        if (list == null) {
            list = callsById.values.toList()
            if (list.isEmpty() && telecomInCall()) list = listOf(CallInfo("", CallState.ACTIVE, false))
        }
        val finalList = list
        HfState.update { calls = finalList }

        val audio = try {
            Refl.call(proxy, "getAudioState", device) as? Int
        } catch (_: Throwable) {
            null
        }
        HfState.update { audioOnPlayer = if (audio == null) null else audio == 2 }
        val active = finalList.any { it.state == CallState.ACTIVE }
        if (active && audio == 0 && Prefs.autoAudio && !audioRequested) {
            audioRequested = true
            try {
                Refl.call(proxy, "connectAudio", device)
            } catch (_: Throwable) {
            }
        }
        if (finalList.isEmpty()) audioRequested = false
    }

    private fun tryConnect() {
        try {
            Refl.call(proxy, "setConnectionPolicy", device, 100)
        } catch (_: Throwable) {
        }
        try {
            Refl.call(proxy, "connect", device)
        } catch (e: SecurityException) {
            HfState.update {
                lastError = "המערכת לא מאפשרת חיבור יזום ללא הרשאת מערכת. חברו את הטלפון מהגדרות ה-Bluetooth, או השתמשו בהתקנה הקבועה (רוט)."
            }
        } catch (_: Throwable) {
        }
    }

    private fun toCallInfo(o: Any): CallInfo? {
        val st = (Refl.get(o, "getState") as? Int) ?: return null
        val number = (Refl.get(o, "getNumber") as? String) ?: ""
        val outgoing = (Refl.get(o, "isOutgoing") as? Boolean) ?: false
        val id = (Refl.get(o, "getId") as? Int) ?: 0
        val state = when (st) {
            0 -> CallState.ACTIVE
            1 -> CallState.HELD
            2 -> CallState.DIALING
            3 -> CallState.ALERTING
            4 -> CallState.INCOMING
            5 -> CallState.WAITING
            6 -> CallState.HELD
            else -> return null
        }
        return CallInfo(number, state, outgoing, id)
    }

    @Suppress("DEPRECATION")
    private fun onBroadcast(i: Intent) {
        val d: BluetoothDevice? = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
        if (d != null && d.address != device.address) return
        when (i.action) {
            ACTION_CALL -> {
                val c = i.getParcelableExtra<Parcelable>(EXTRA_CALL) ?: return
                val id = (Refl.get(c, "getId") as? Int) ?: 0
                val st = Refl.get(c, "getState") as? Int
                if (st == 7) callsById.remove(id) else toCallInfo(c)?.let { callsById[id] = it }
                if (!pollWorks) {
                    val l = callsById.values.toList()
                    HfState.update { calls = l }
                }
            }
            ACTION_AG_EVENT -> {
                HfState.update {
                    if (i.hasExtra(EXTRA_SIGNAL)) signal = i.getIntExtra(EXTRA_SIGNAL, -1)
                    if (i.hasExtra(EXTRA_BATTERY)) battery = i.getIntExtra(EXTRA_BATTERY, -1)
                    if (i.hasExtra(EXTRA_NETWORK)) service = i.getIntExtra(EXTRA_NETWORK, -1)
                }
            }
            else -> try {
                poll()
            } catch (_: Throwable) {
            }
        }
    }

    private fun telecomInCall(): Boolean = try {
        ctx.getSystemService(TelecomManager::class.java).isInCall
    } catch (_: Throwable) {
        false
    }

    private fun telecom(): TelecomManager? = try {
        ctx.getSystemService(TelecomManager::class.java)
    } catch (_: Throwable) {
        null
    }

    override fun dial(number: String) {
        handler.post {
            val r = try {
                Refl.call(proxy, "dial", device, number)
            } catch (_: Throwable) {
                null
            }
            if (r == null) {
                // Fallback: place the call through Telecom using the Bluetooth phone account
                try {
                    val tm = telecom() ?: throw IllegalStateException()
                    val extras = Bundle()
                    val acct = try {
                        tm.callCapablePhoneAccounts.firstOrNull { it.componentName.packageName.contains("bluetooth") }
                    } catch (_: Throwable) {
                        null
                    }
                    if (acct != null) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, acct)
                    tm.placeCall(Uri.fromParts("tel", number, null), extras)
                } catch (t: Throwable) {
                    HfState.update { lastError = "החיוג נכשל: ${t.message ?: ""}" }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun answer() {
        handler.post {
            val ok = try {
                Refl.call(proxy, "acceptCall", device, 0) as? Boolean ?: false
            } catch (_: Throwable) {
                false
            }
            if (!ok) try {
                telecom()?.acceptRingingCall()
            } catch (_: Throwable) {
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun reject() {
        handler.post {
            val ok = try {
                Refl.call(proxy, "rejectCall", device) as? Boolean ?: false
            } catch (_: Throwable) {
                false
            }
            if (!ok) try {
                telecom()?.endCall()
            } catch (_: Throwable) {
            }
        }
    }

    @Suppress("DEPRECATION")
    override fun hangup() {
        handler.post {
            val ok = try {
                Refl.call(proxy, "terminateCall", device, null) as? Boolean ?: false
            } catch (_: Throwable) {
                false
            }
            if (!ok) try {
                telecom()?.endCall()
            } catch (_: Throwable) {
            }
        }
    }

    override fun dtmf(c: Char) {
        handler.post {
            try {
                Refl.call(proxy, "sendDTMF", device, c.code.toByte())
            } catch (_: Throwable) {
            }
        }
    }

    override fun volume(up: Boolean) {
        val am = ctx.getSystemService(AudioManager::class.java)
        am.adjustStreamVolume(
            AudioManager.STREAM_VOICE_CALL,
            if (up) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
    }

    override fun switchAudio() {
        handler.post {
            try {
                if (HfState.audioOnPlayer == true) Refl.call(proxy, "disconnectAudio", device)
                else Refl.call(proxy, "connectAudio", device)
            } catch (_: Throwable) {
            }
            audioRequested = true
        }
    }
}
