package com.q8.handsfree

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings

@SuppressLint("MissingPermission")
class HandsfreeService : Service() {

    companion object {
        @Volatile var instance: HandsfreeService? = null
        const val ACT_ANSWER = "com.q8.handsfree.ANSWER"
        const val ACT_REJECT = "com.q8.handsfree.REJECT"
        const val ACT_HANGUP = "com.q8.handsfree.HANGUP"
        const val ACT_RESTART = "com.q8.handsfree.RESTART"
        const val NOTIF_STATUS = 1
        const val NOTIF_CALL = 2

        fun start(c: Context, action: String? = null) {
            val i = Intent(c, HandsfreeService::class.java)
            if (action != null) i.action = action
            try {
                c.startForegroundService(i)
            } catch (_: Throwable) {
            }
        }

        fun backend(): Backend? = instance?.backend
    }

    @Volatile var backend: Backend? = null
    @Volatile var currentDevice: BluetoothDevice? = null
    private lateinit var ctrl: Handler
    private lateinit var ringer: Ringer
    private var lastStatusText = ""
    private var lastConn: Conn? = null

    // call tracking for local call log
    private var tracking = false
    private var trackNumber = ""
    private var trackOutgoing = false
    private var trackAnswered = false
    private var trackStart = 0L
    private var lastPrimary: CallState? = null

    private val stateListener: () -> Unit = { onStateChanged() }

    private val btReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    when (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                        BluetoothAdapter.STATE_ON -> ctrl.postDelayed({ restartBackend() }, 2500)
                        BluetoothAdapter.STATE_OFF -> ctrl.post {
                            teardown()
                            HfState.update { lastError = "ה-Bluetooth בנגן כבוי" }
                        }
                    }
                }
                BluetoothDevice.ACTION_ACL_CONNECTED, BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val b = backend
                    if (b == null) ctrl.post { if (backend == null) setupBackend() } else b.kick()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        startForeground(NOTIF_STATUS, buildStatus("מתחבר…"))
        ctrl = Handler(HandlerThread("ctrl").apply { start() }.looper)
        ringer = Ringer(this)
        HfState.addListener(stateListener)
        val f = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
        }
        registerExported(this, btReceiver, f)
        ctrl.post { setupBackend() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACT_ANSWER -> {
                backend?.answer(); openCallScreen()
            }
            ACT_REJECT -> backend?.reject()
            ACT_HANGUP -> backend?.hangup()
            ACT_RESTART -> ctrl.post { restartBackend() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        HfState.removeListener(stateListener)
        try {
            unregisterReceiver(btReceiver)
        } catch (_: Throwable) {
        }
        ringer.stop()
        teardown()
        ctrl.looper.quitSafely()
        instance = null
        super.onDestroy()
    }

    fun syncNow() {
        val d = currentDevice
        if (d == null) {
            HfState.update { syncMsg = "לא נבחר טלפון" }
            return
        }
        PbapSync.sync(d)
    }

    private fun restartBackend() {
        teardown()
        setupBackend()
    }

    private fun teardown() {
        try {
            backend?.stop()
        } catch (_: Throwable) {
        }
        backend = null
        HfState.update { conn = Conn.DISCONNECTED; calls = emptyList() }
    }

    private fun hasBt(): Boolean =
        Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun setupBackend() {
        if (backend != null) return
        if (!hasBt()) {
            HfState.update { lastError = "חסרה הרשאת Bluetooth – פתחו את האפליקציה ואשרו הרשאות" }
            return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            HfState.update { lastError = "ה-Bluetooth בנגן כבוי"; conn = Conn.DISCONNECTED }
            return
        }
        val mode = Prefs.mode
        var proxy: Any? = null
        if (mode != Prefs.MODE_DIRECT) proxy = SystemHfpBackend.probe(this, 4000)
        val sysAvail = proxy != null
        HfState.update { systemHfpAvailable = sysAvail }
        val dev = resolveDevice(adapter, proxy)
        if (dev == null) {
            HfState.update { lastError = "לא נבחר טלפון. היכנסו ל'הגדרות' ובחרו את הטלפון."; deviceName = ""; conn = Conn.DISCONNECTED }
            proxy?.let { SystemHfpBackend.close(this, it) }
            return
        }
        currentDevice = dev
        val dn = try { dev.name ?: dev.address } catch (_: Throwable) { dev.address }
        HfState.update { deviceName = dn }
        val b: Backend = when {
            proxy != null -> SystemHfpBackend(this, dev, proxy)
            mode == Prefs.MODE_SYSTEM -> {
                HfState.update { lastError = "הנגן לא תומך בדיבורית מערכת. בחרו מצב 'אוטומטי'/'ישיר' או הפעילו ברוט." }
                return
            }
            else -> DirectHfpBackend(dev)
        }
        backend = b
        b.start()
    }

    private fun resolveDevice(adapter: BluetoothAdapter, proxy: Any?): BluetoothDevice? {
        val bonded = try { adapter.bondedDevices ?: emptySet() } catch (_: Throwable) { emptySet<BluetoothDevice>() }
        Prefs.deviceAddress?.let { addr -> bonded.firstOrNull { it.address == addr }?.let { return it } }
        if (proxy != null) {
            try {
                val list = Refl.call(proxy, "getConnectedDevices") as? List<*>
                val d = list?.firstOrNull() as? BluetoothDevice
                if (d != null) {
                    Prefs.deviceAddress = d.address; return d
                }
            } catch (_: Throwable) {
            }
        }
        val phones = bonded.filter {
            try { it.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.PHONE } catch (_: Throwable) { false }
        }
        if (phones.size == 1) {
            Prefs.deviceAddress = phones[0].address
            return phones[0]
        }
        return null
    }

    // ---------------- state handling (main thread) ----------------

    private fun onStateChanged() {
        val conn = HfState.conn
        val text = when (conn) {
            Conn.CONNECTED -> "מחובר ל-${HfState.deviceName}"
            Conn.CONNECTING -> "מתחבר ל-${HfState.deviceName}…"
            Conn.DISCONNECTED -> if (HfState.lastError.isNotEmpty()) "לא מחובר – ${HfState.lastError}" else "לא מחובר"
        }
        if (text != lastStatusText) {
            lastStatusText = text
            getSystemService(NotificationManager::class.java).notify(NOTIF_STATUS, buildStatus(text))
        }
        if (conn == Conn.CONNECTED && lastConn != Conn.CONNECTED) {
            val stale = System.currentTimeMillis() - Prefs.lastSync > 6 * 3600_000L
            if (stale || Repo.contacts.isEmpty()) ctrl.postDelayed({ syncNow() }, 3000)
        }
        lastConn = conn

        val primary = HfState.primaryCall
        val st = primary?.state
        if (primary != null) {
            if (!tracking) {
                tracking = true
                trackNumber = primary.number; trackOutgoing = primary.outgoing
                trackAnswered = false; trackStart = System.currentTimeMillis()
            }
            if (trackNumber.isEmpty() && primary.number.isNotEmpty()) trackNumber = primary.number
            if (st == CallState.ACTIVE) trackAnswered = true
        } else if (tracking) {
            tracking = false
            val type = if (trackOutgoing) 2 else if (trackAnswered) 1 else 3
            Repo.addLocal(CallEntry(trackNumber, Repo.nameFor(trackNumber) ?: "", type, trackStart))
        }

        if (st == CallState.INCOMING) ringer.start() else ringer.stop()
        val incoming = st == CallState.INCOMING || st == CallState.WAITING
        if (incoming && lastPrimary != st) showIncoming(primary!!)
        if (!incoming && (lastPrimary == CallState.INCOMING || lastPrimary == CallState.WAITING)) {
            getSystemService(NotificationManager::class.java).cancel(NOTIF_CALL)
        }
        if (st != null && lastPrimary == null && !incoming) openCallScreen()
        lastPrimary = st
    }

    private fun pi(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this, code, Intent(this, HandsfreeService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

    private fun buildStatus(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, App.CH_STATUS)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("דיבורית Q8")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .build()
    }

    private fun showIncoming(call: CallInfo) {
        val who = Repo.nameFor(call.number) ?: call.number.ifEmpty { "מספר לא מזוהה" }
        val full = PendingIntent.getActivity(
            this, 1,
            Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val answerPi = PendingIntent.getActivity(
            this, 12,
            Intent(this, CallActivity::class.java).setAction(ACT_ANSWER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, App.CH_CALLS)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(if (call.state == CallState.WAITING) "שיחה ממתינה" else "שיחה נכנסת")
            .setContentText(who)
            .setCategory(Notification.CATEGORY_CALL)
            .setOngoing(true)
            .setFullScreenIntent(full, true)
            .setContentIntent(full)
            .addAction(Notification.Action.Builder(null as Icon?, "✅ מענה", answerPi).build())
            .addAction(Notification.Action.Builder(null as Icon?, "⛔ דחייה", pi(ACT_REJECT, 11)).build())
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_CALL, n)
        openCallScreen()
    }

    private fun openCallScreen() {
        try {
            startActivity(Intent(this, CallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {
        }
    }
}

class Ringer(private val ctx: Context) {
    private var ringtone: Ringtone? = null
    private var vibrating = false

    fun start() {
        if (ringtone?.isPlaying == true) return
        try {
            val uri = RingtoneManager.getActualDefaultRingtoneUri(ctx, RingtoneManager.TYPE_RINGTONE)
                ?: Settings.System.DEFAULT_RINGTONE_URI
            val r = RingtoneManager.getRingtone(ctx, uri)
                ?: RingtoneManager.getRingtone(ctx, RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM))
            if (r != null) {
                r.audioAttributes = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()
                if (Build.VERSION.SDK_INT >= 28) r.isLooping = true
                r.play()
                ringtone = r
            }
        } catch (_: Throwable) {
        }
        try {
            if (!vibrating) {
                val v = ctx.getSystemService(Vibrator::class.java)
                if (v != null && v.hasVibrator()) {
                    v.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 800), 0))
                    vibrating = true
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun stop() {
        try {
            ringtone?.stop()
        } catch (_: Throwable) {
        }
        ringtone = null
        if (vibrating) {
            try {
                ctx.getSystemService(Vibrator::class.java)?.cancel()
            } catch (_: Throwable) {
            }
            vibrating = false
        }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        HandsfreeService.start(c)
    }
}
