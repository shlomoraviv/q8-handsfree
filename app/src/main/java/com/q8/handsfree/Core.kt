package com.q8.handsfree

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.util.concurrent.CopyOnWriteArrayList

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                HiddenApiBypass.addHiddenApiExemptions("")
            } catch (_: Throwable) {
            }
        }
        Prefs.init(this)
        Repo.init(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "מצב חיבור", NotificationManager.IMPORTANCE_LOW)
        )
        val calls = NotificationChannel(CH_CALLS, "שיחות נכנסות", NotificationManager.IMPORTANCE_HIGH)
        calls.setSound(null, null)
        calls.enableVibration(false)
        nm.createNotificationChannel(calls)
    }

    companion object {
        const val CH_STATUS = "status"
        const val CH_CALLS = "calls"
        lateinit var instance: App
    }
}

object Prefs {
    const val MODE_AUTO = 0
    const val MODE_SYSTEM = 1
    const val MODE_DIRECT = 2

    private lateinit var sp: SharedPreferences
    fun init(c: Context) {
        sp = c.getSharedPreferences("prefs", Context.MODE_PRIVATE)
    }

    var deviceAddress: String?
        get() = sp.getString("dev", null)
        set(v) = sp.edit().putString("dev", v).apply()
    var mode: Int
        get() = sp.getInt("mode", MODE_AUTO)
        set(v) = sp.edit().putInt("mode", v).apply()
    var lastSync: Long
        get() = sp.getLong("lastSync", 0L)
        set(v) = sp.edit().putLong("lastSync", v).apply()
    var autoAudio: Boolean
        get() = sp.getBoolean("autoAudio", true)
        set(v) = sp.edit().putBoolean("autoAudio", v).apply()
    var lastDialed: String
        get() = sp.getString("lastDialed", "") ?: ""
        set(v) = sp.edit().putString("lastDialed", v).apply()
}

enum class Conn { DISCONNECTED, CONNECTING, CONNECTED }

enum class CallState { INCOMING, WAITING, DIALING, ALERTING, ACTIVE, HELD }

data class CallInfo(val number: String, val state: CallState, val outgoing: Boolean, val id: Int = 0)

/** Global observable state shared between the service, backends and the UI. */
object HfState {
    private val main = Handler(Looper.getMainLooper())

    @Volatile var conn = Conn.DISCONNECTED
    @Volatile var deviceName = ""
    @Volatile var mode = ""
    @Volatile var audioOnPlayer: Boolean? = null
    @Volatile var calls: List<CallInfo> = emptyList()
    @Volatile var signal = -1
    @Volatile var battery = -1
    @Volatile var service = -1
    @Volatile var lastError = ""
    @Volatile var syncMsg = ""
    @Volatile var systemHfpAvailable: Boolean? = null

    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    @Synchronized
    fun update(block: HfState.() -> Unit) {
        block()
        main.post { for (l in listeners) l() }
    }

    val primaryCall: CallInfo?
        get() {
            val c = calls
            return c.firstOrNull { it.state == CallState.INCOMING }
                ?: c.firstOrNull { it.state == CallState.WAITING }
                ?: c.firstOrNull { it.state == CallState.DIALING || it.state == CallState.ALERTING }
                ?: c.firstOrNull { it.state == CallState.ACTIVE }
                ?: c.firstOrNull()
        }
}

interface Backend {
    val name: String
    val supportsAudioSwitch: Boolean get() = false
    fun start()
    fun stop()
    fun kick() {}
    fun dial(number: String)
    fun answer()
    fun reject()
    fun hangup()
    fun dtmf(c: Char)
    fun volume(up: Boolean) {}
    fun switchAudio() {}
}
