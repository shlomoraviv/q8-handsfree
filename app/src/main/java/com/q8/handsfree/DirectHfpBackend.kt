package com.q8.handsfree

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * "Direct" mode – works WITHOUT root and without system HFP-client support.
 * The app itself implements the Hands-Free (HF) side of the Bluetooth HFP protocol over an
 * RFCOMM socket to the phone's Audio-Gateway service (AT commands). This gives dialing,
 * answering, rejecting, hanging up, caller-ID, call state, signal and battery.
 * Voice audio (SCO) can only be routed by the system Bluetooth stack, so in this mode the
 * conversation audio normally stays on the phone itself.
 */
@SuppressLint("MissingPermission")
class DirectHfpBackend(private val device: BluetoothDevice) : Backend {

    companion object {
        val HFP_AG_UUID: UUID = UUID.fromString("0000111f-0000-1000-8000-00805f9b34fb")
        // HF features: 3-way calling(1) | CLI presentation(2) | remote volume(4) | enhanced call status(5)
        const val HF_FEATURES = 2 or 4 or 16 or 32
    }

    override val name = "direct"

    @Volatile private var running = false
    @Volatile private var socket: BluetoothSocket? = null
    private var loopThread: Thread? = null
    private val wake = Object()
    private val results = LinkedBlockingQueue<String>()
    private val cmdLock = Any()
    private val exec = Executors.newSingleThreadExecutor()

    private val indNames = ArrayList<String>()
    private val indVals = HashMap<String, Int>()
    @Volatile private var agFeatures = 0
    @Volatile private var curNumber = ""
    @Volatile private var curOutgoing = false
    @Volatile private var waitingNumber = ""
    @Volatile private var ringing = false
    private val clccBuf = ArrayList<CallInfo>()
    @Volatile private var collectingClcc = false
    private var volume = 10

    override fun start() {
        running = true
        loopThread = Thread({ loop() }, "hfp-direct").also { it.start() }
    }

    override fun stop() {
        running = false
        closeSock()
        synchronized(wake) { wake.notifyAll() }
        exec.shutdownNow()
    }

    override fun kick() {
        if (HfState.conn != Conn.CONNECTED) synchronized(wake) { wake.notifyAll() }
    }

    private fun loop() {
        var delay = 2000L
        while (running) {
            var ok = false
            try {
                HfState.update { conn = Conn.CONNECTING; mode = "ישיר (ללא רוט)" }
                ok = session()
            } catch (e: Exception) {
                if (running) HfState.update { lastError = "חיבור ישיר: " + (e.message ?: e.javaClass.simpleName) }
            }
            closeSock()
            resetCalls()
            HfState.update { conn = Conn.DISCONNECTED; calls = emptyList() }
            if (!running) break
            delay = if (ok) 2000L else minOf(delay * 2, 30_000L)
            synchronized(wake) {
                try {
                    wake.wait(delay)
                } catch (_: InterruptedException) {
                }
            }
        }
    }

    private fun session(): Boolean {
        val s = openSocket()
        socket = s
        indNames.clear(); indVals.clear(); agFeatures = 0
        val reader = Thread({ readLoop(s) }, "hfp-reader")
        reader.start()
        if (!slc()) throw IOException("הטלפון לא השלים את חיבור הדיבורית (SLC)")
        HfState.update { conn = Conn.CONNECTED; lastError = ""; audioOnPlayer = false }
        post { postSlc() }
        reader.join()
        return true
    }

    private fun openSocket(): BluetoothSocket {
        var last: Exception? = null
        for (secure in listOf(true, false)) {
            var s: BluetoothSocket? = null
            try {
                s = if (secure) device.createRfcommSocketToServiceRecord(HFP_AG_UUID)
                else device.createInsecureRfcommSocketToServiceRecord(HFP_AG_UUID)
                s.connect()
                return s
            } catch (e: Exception) {
                last = e
                try {
                    s?.close()
                } catch (_: Exception) {
                }
            }
        }
        throw last ?: IOException("connect failed")
    }

    private fun closeSock() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
    }

    private fun readLoop(s: BluetoothSocket) {
        val line = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        try {
            val ins = s.inputStream
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                for (i in 0 until n) {
                    val b = buf[i]
                    if (b == '\r'.code.toByte() || b == '\n'.code.toByte()) {
                        if (line.size() > 0) {
                            val text = String(line.toByteArray(), Charsets.UTF_8).trim()
                            line.reset()
                            if (text.isNotEmpty()) {
                                try {
                                    handleLine(text)
                                } catch (_: Exception) {
                                }
                            }
                        }
                    } else {
                        line.write(b.toInt())
                    }
                }
            }
        } catch (_: IOException) {
        }
        results.offer("DISCONNECTED")
    }

    private fun handleLine(line: String) {
        when {
            line == "OK" || line == "ERROR" || line.startsWith("+CME ERROR") ||
                line == "NO CARRIER" || line == "BUSY" || line == "NO ANSWER" -> results.offer(line)
            line.startsWith("+BRSF:") -> agFeatures = line.substringAfter(':').trim().toIntOrNull() ?: 0
            line.startsWith("+CIND:") -> parseCind(line.substringAfter(':'))
            line.startsWith("+CIEV:") -> {
                val p = line.substringAfter(':').split(',')
                val idx = p.getOrNull(0)?.trim()?.toIntOrNull()
                val v = p.getOrNull(1)?.trim()?.toIntOrNull()
                if (idx != null && v != null) {
                    indNames.getOrNull(idx - 1)?.let { onIndicator(it, v) }
                }
            }
            line == "RING" -> {
                ringing = true
                if (ind("callsetup") < 0) publish()
            }
            line.startsWith("+CLIP:") -> {
                val num = quoted(line).firstOrNull() ?: ""
                if (num.isNotEmpty()) {
                    curNumber = num; curOutgoing = false
                }
                ringing = true
                publish()
            }
            line.startsWith("+CCWA:") -> {
                waitingNumber = quoted(line).firstOrNull() ?: ""
                if (waitingNumber.isEmpty()) waitingNumber = "?"
                publish()
            }
            line.startsWith("+CLCC:") -> if (collectingClcc) parseClcc(line.substringAfter(':'))
            line.startsWith("+VGS:") -> volume = line.substringAfter(':').trim().toIntOrNull() ?: volume
        }
    }

    private fun quoted(s: String): List<String> =
        Regex("\"([^\"]*)\"").findAll(s).map { it.groupValues[1] }.toList()

    private fun parseCind(s: String) {
        if (s.contains('(')) {
            indNames.clear()
            Regex("\"([^\"]+)\"").findAll(s).forEach { indNames.add(it.groupValues[1].lowercase()) }
        } else {
            s.split(',').forEachIndexed { i, v ->
                indNames.getOrNull(i)?.let { indVals[it] = v.trim().toIntOrNull() ?: 0 }
            }
            pushIndicators()
        }
    }

    private fun ind(name: String): Int {
        indVals[name]?.let { return it }
        if (name == "callsetup") indVals["call_setup"]?.let { return it }
        return -1
    }

    private fun onIndicator(name0: String, v: Int) {
        val name = if (name0 == "call_setup") "callsetup" else name0
        indVals[name] = v
        when (name) {
            "signal", "battchg", "service" -> pushIndicators()
            "call", "callsetup", "callheld" -> {
                if (ind("callsetup") <= 0) waitingNumber = ""
                if (ind("call") != 1 && ind("callsetup") <= 0) {
                    ringing = false
                    publish()
                    curNumber = ""; curOutgoing = false
                } else {
                    publish()
                    post { refreshCalls() }
                }
            }
        }
    }

    private fun pushIndicators() {
        val sig = ind("signal"); val bat = ind("battchg"); val srv = ind("service")
        HfState.update { signal = sig; battery = bat; service = srv }
    }

    private fun resetCalls() {
        curNumber = ""; curOutgoing = false; waitingNumber = ""; ringing = false
    }

    /** Build the call list from the standard indicators. */
    private fun publish() {
        val call = ind("call"); val setup = ind("callsetup"); val held = ind("callheld")
        val list = ArrayList<CallInfo>()
        if (call == 1) list.add(CallInfo(curNumber, if (held == 2) CallState.HELD else CallState.ACTIVE, curOutgoing))
        when (setup) {
            1 -> if (call == 1) {
                if (waitingNumber.isNotEmpty()) list.add(CallInfo(waitingNumber.replace("?", ""), CallState.WAITING, false))
            } else list.add(CallInfo(curNumber, CallState.INCOMING, false))
            2 -> list.add(CallInfo(curNumber, CallState.DIALING, true))
            3 -> list.add(CallInfo(curNumber, CallState.ALERTING, true))
        }
        if (setup < 0 && call != 1 && ringing) list.add(CallInfo(curNumber, CallState.INCOMING, false))
        HfState.update { calls = list }
    }

    private fun enhancedStatus() = (agFeatures and (1 shl 6)) != 0

    private fun refreshCalls() {
        if (!enhancedStatus()) return
        synchronized(clccBuf) { clccBuf.clear() }
        collectingClcc = true
        val ok = send("AT+CLCC", 3000)
        collectingClcc = false
        if (!ok) return
        val list = synchronized(clccBuf) { clccBuf.toList() }
        val idle = ind("call") != 1 && ind("callsetup") <= 0
        if (list.isNotEmpty()) {
            val active = list.firstOrNull { it.state == CallState.ACTIVE || it.state == CallState.DIALING || it.state == CallState.ALERTING || it.state == CallState.INCOMING }
            if (active != null && active.number.isNotEmpty()) {
                curNumber = active.number; curOutgoing = active.outgoing
            }
            HfState.update { calls = list }
        } else if (idle) {
            HfState.update { calls = emptyList() }
        }
    }

    private fun parseClcc(s: String) {
        val p = s.split(',')
        if (p.size < 3) return
        val idx = p[0].trim().toIntOrNull() ?: 0
        val dir = p[1].trim().toIntOrNull() ?: 0
        val st = when (p[2].trim().toIntOrNull()) {
            0 -> CallState.ACTIVE
            1 -> CallState.HELD
            2 -> CallState.DIALING
            3 -> CallState.ALERTING
            4 -> CallState.INCOMING
            5 -> CallState.WAITING
            else -> CallState.ACTIVE
        }
        val num = quoted(s).firstOrNull() ?: ""
        synchronized(clccBuf) { clccBuf.add(CallInfo(num.ifEmpty { curNumber }, st, dir == 0, idx)) }
    }

    private fun send(cmd: String, timeout: Long = 5000): Boolean {
        val s = socket ?: return false
        synchronized(cmdLock) {
            results.clear()
            try {
                s.outputStream.write("$cmd\r".toByteArray())
                s.outputStream.flush()
            } catch (e: IOException) {
                return false
            }
            val r = results.poll(timeout, TimeUnit.MILLISECONDS)
            return r == "OK"
        }
    }

    private fun slc(): Boolean {
        send("AT+BRSF=$HF_FEATURES")
        if (!send("AT+CIND=?")) return false
        if (!send("AT+CIND?")) return false
        if (!send("AT+CMER=3,0,0,1")) return false
        if ((agFeatures and 1) != 0) send("AT+CHLD=?")
        return true
    }

    private fun postSlc() {
        send("AT+CLIP=1")
        send("AT+CCWA=1")
        send("AT+CMEE=1")
        publish()
        refreshCalls()
    }

    private fun post(r: () -> Unit) {
        try {
            exec.execute {
                try {
                    r()
                } catch (_: Exception) {
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    override fun dial(number: String) {
        curNumber = number; curOutgoing = true
        post {
            if (!send("ATD$number;", 15000)) {
                HfState.update { lastError = "החיוג נכשל" }
                if (ind("callsetup") <= 0 && ind("call") != 1) curNumber = ""
            }
        }
    }

    override fun answer() = post {
        val c = HfState.calls
        if (c.any { it.state == CallState.ACTIVE } && c.any { it.state == CallState.WAITING }) send("AT+CHLD=2")
        else send("ATA")
    }

    override fun reject() = post {
        val c = HfState.calls
        if (c.any { it.state == CallState.ACTIVE } && c.any { it.state == CallState.WAITING }) send("AT+CHLD=0")
        else send("AT+CHUP")
    }

    override fun hangup() = post { send("AT+CHUP") }

    override fun dtmf(c: Char) = post { send("AT+VTS=$c") }

    override fun volume(up: Boolean) = post {
        volume = (volume + if (up) 2 else -2).coerceIn(0, 15)
        send("AT+VGS=$volume")
    }
}
