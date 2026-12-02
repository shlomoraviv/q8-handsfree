package com.q8.handsfree

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.Timer
import java.util.UUID
import kotlin.concurrent.schedule

/**
 * Minimal PBAP client (Phone Book Access Profile) implemented directly over OBEX/RFCOMM.
 * Works without root: downloads contacts and call history from the phone.
 */
@SuppressLint("MissingPermission")
class PbapClient(private val device: BluetoothDevice) {
    companion object {
        val PSE_UUID: UUID = UUID.fromString("0000112f-0000-1000-8000-00805f9b34fb")
        val TARGET = byteArrayOf(
            0x79, 0x61, 0x35, 0xF0.toByte(), 0xF0.toByte(), 0xC5.toByte(), 0x11, 0xD8.toByte(),
            0x09, 0x66, 0x08, 0x00, 0x20, 0x0C, 0x9A.toByte(), 0x66
        )
        const val MAX_PKT = 0x2000
    }

    private var sock: BluetoothSocket? = null
    private lateinit var ins: InputStream
    private lateinit var outs: OutputStream
    private var connId: ByteArray? = null

    private class Resp(val code: Int, val headers: List<Pair<Int, ByteArray>>)

    fun open() {
        var last: Exception? = null
        for (secure in listOf(true, false)) {
            var s: BluetoothSocket? = null
            try {
                s = if (secure) device.createRfcommSocketToServiceRecord(PSE_UUID)
                else device.createInsecureRfcommSocketToServiceRecord(PSE_UUID)
                s.connect()
                sock = s
                break
            } catch (e: Exception) {
                last = e
                try {
                    s?.close()
                } catch (_: Exception) {
                }
            }
        }
        val s = sock ?: throw (last ?: IOException("PBAP connect failed"))
        ins = s.inputStream
        outs = s.outputStream
        val prefix = byteArrayOf(0x10, 0x00, (MAX_PKT shr 8).toByte(), (MAX_PKT and 0xFF).toByte())
        write(packet(0x80, prefix, hdrBytes(0x46, TARGET)))
        val r = readResp(true)
        if ((r.code and 0x7F) != 0x20) throw IOException("הטלפון סירב לגישה לאנשי הקשר (0x%02X)".format(r.code))
        connId = r.headers.firstOrNull { it.first == 0xCB }?.second
    }

    fun close() {
        try {
            write(packet(0x81, ByteArray(0), connIdHdr()))
            readResp(false)
        } catch (_: Exception) {
        }
        try {
            sock?.close()
        } catch (_: Exception) {
        }
    }

    fun pull(name: String, type: String): ByteArray {
        val body = ByteArrayOutputStream()
        val appParams = byteArrayOf(0x07, 0x01, 0x00) // Format = vCard 2.1
        var headers = connIdHdr() + hdrUnicode(0x01, name) +
            hdrBytes(0x42, (type + "\u0000").toByteArray(Charsets.US_ASCII)) + hdrBytes(0x4C, appParams)
        while (true) {
            write(packet(0x83, ByteArray(0), headers))
            val r = readResp(false)
            for ((hi, data) in r.headers) if (hi == 0x48 || hi == 0x49) body.write(data)
            when (r.code and 0x7F) {
                0x10 -> headers = connIdHdr()
                0x20 -> return body.toByteArray()
                else -> throw IOException("OBEX 0x%02X".format(r.code))
            }
        }
    }

    private fun connIdHdr(): ByteArray {
        val id = connId ?: return ByteArray(0)
        return byteArrayOf(0xCB.toByte()) + id
    }

    private fun packet(op: Int, prefix: ByteArray, headers: ByteArray): ByteArray {
        val len = 3 + prefix.size + headers.size
        return byteArrayOf(op.toByte(), (len shr 8).toByte(), (len and 0xFF).toByte()) + prefix + headers
    }

    private fun hdrBytes(hi: Int, data: ByteArray): ByteArray {
        val l = data.size + 3
        return byteArrayOf(hi.toByte(), (l shr 8).toByte(), (l and 0xFF).toByte()) + data
    }

    private fun hdrUnicode(hi: Int, s: String): ByteArray = hdrBytes(hi, (s + "\u0000").toByteArray(Charsets.UTF_16BE))

    private fun write(b: ByteArray) {
        outs.write(b)
        outs.flush()
    }

    private fun readN(n: Int): ByteArray {
        val b = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = ins.read(b, off, n - off)
            if (r < 0) throw IOException("PBAP disconnected")
            off += r
        }
        return b
    }

    private fun readResp(isConnect: Boolean): Resp {
        val h = readN(3)
        val code = h[0].toInt() and 0xFF
        val len = ((h[1].toInt() and 0xFF) shl 8) or (h[2].toInt() and 0xFF)
        val rest = if (len > 3) readN(len - 3) else ByteArray(0)
        var p = if (isConnect) 4 else 0
        val list = ArrayList<Pair<Int, ByteArray>>()
        while (p < rest.size) {
            val hi = rest[p].toInt() and 0xFF
            when (hi and 0xC0) {
                0x00, 0x40 -> {
                    if (p + 3 > rest.size) break
                    val l = ((rest[p + 1].toInt() and 0xFF) shl 8) or (rest[p + 2].toInt() and 0xFF)
                    if (l < 3 || p + l > rest.size) break
                    list.add(hi to rest.copyOfRange(p + 3, p + l))
                    p += l
                }
                0x80 -> {
                    if (p + 2 > rest.size) break
                    list.add(hi to byteArrayOf(rest[p + 1])); p += 2
                }
                else -> {
                    if (p + 5 > rest.size) break
                    list.add(hi to rest.copyOfRange(p + 1, p + 5)); p += 5
                }
            }
        }
        return Resp(code, list)
    }
}

data class VCard(var name: String = "", val numbers: MutableList<String> = ArrayList(), var callType: Int = 0, var time: Long = 0)

object VCardParser {
    fun parse(data: ByteArray): List<VCard> {
        val text = String(data, Charsets.UTF_8)
        val lines = ArrayList<String>()
        for (l in text.split(Regex("\r\n|\n|\r"))) {
            if (lines.isNotEmpty() && (l.startsWith(" ") || l.startsWith("\t"))) {
                lines[lines.size - 1] = lines.last() + l.substring(1); continue
            }
            if (lines.isNotEmpty() && lines.last().endsWith("=") && lines.last().contains("QUOTED-PRINTABLE", true)) {
                lines[lines.size - 1] = lines.last().dropLast(1) + l; continue
            }
            lines.add(l)
        }
        val cards = ArrayList<VCard>()
        var cur: VCard? = null
        var nValue: String? = null
        for (line in lines) {
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val left = line.substring(0, colon)
            val value = line.substring(colon + 1)
            val parts = left.split(';')
            var prop = parts[0].uppercase(Locale.ROOT)
            if (prop.contains('.')) prop = prop.substringAfterLast('.')
            val params = parts.drop(1).map { it.uppercase(Locale.ROOT) }
            when (prop) {
                "BEGIN" -> if (value.trim().equals("VCARD", true)) {
                    cur = VCard(); nValue = null
                }
                "END" -> if (value.trim().equals("VCARD", true)) {
                    val c = cur
                    if (c != null) {
                        val nv = nValue
                        if (c.name.isBlank() && nv != null) c.name = nameFromN(nv)
                        cards.add(c)
                    }
                    cur = null
                }
                "FN" -> cur?.name = decode(value, params).trim()
                "N" -> nValue = decode(value, params)
                "TEL" -> {
                    val num = decode(value, params).filter { it.isDigit() || it == '+' || it == '*' || it == '#' }
                    if (num.isNotEmpty()) cur?.numbers?.add(num)
                }
                "X-IRMC-CALL-DATETIME" -> {
                    val c = cur
                    if (c != null) {
                        c.callType = when {
                            params.any { it.contains("MISSED") } -> 3
                            params.any { it.contains("RECEIVED") } -> 1
                            params.any { it.contains("DIALED") } -> 2
                            else -> 0
                        }
                        c.time = parseTime(value.trim())
                    }
                }
            }
        }
        return cards
    }

    private fun nameFromN(n: String): String {
        val p = n.split(';')
        val family = p.getOrNull(0)?.trim() ?: ""
        val given = p.getOrNull(1)?.trim() ?: ""
        return "$given $family".trim()
    }

    private fun decode(v: String, params: List<String>): String {
        val cs: Charset = params.firstOrNull { it.startsWith("CHARSET=") }?.substringAfter("=")
            ?.let { try { Charset.forName(it) } catch (_: Exception) { null } } ?: Charsets.UTF_8
        val qp = params.any { it == "QUOTED-PRINTABLE" || it == "ENCODING=QUOTED-PRINTABLE" }
        val raw = if (qp) {
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < v.length) {
                val ch = v[i]
                if (ch == '=' && i + 2 < v.length) {
                    val hex = v.substring(i + 1, i + 3).toIntOrNull(16)
                    if (hex != null) {
                        out.write(hex); i += 3; continue
                    }
                }
                out.write(ch.toString().toByteArray(Charsets.UTF_8))
                i++
            }
            String(out.toByteArray(), cs)
        } else v
        return raw.replace("\\,", ",").replace("\\;", ";").replace("\\n", " ")
    }

    private fun parseTime(s: String): Long {
        val utc = s.endsWith("Z")
        val t = s.removeSuffix("Z")
        for (fmt in listOf("yyyyMMdd'T'HHmmss", "yyyyMMdd'T'HHmm", "yyyyMMdd")) {
            try {
                val f = SimpleDateFormat(fmt, Locale.US)
                if (utc) f.timeZone = TimeZone.getTimeZone("UTC")
                return f.parse(t)?.time ?: continue
            } catch (_: Exception) {
            }
        }
        return 0L
    }
}

object PbapSync {
    @Volatile var running = false

    @SuppressLint("MissingPermission")
    fun sync(device: BluetoothDevice) {
        if (running) return
        running = true
        HfState.update { syncMsg = "מסנכרן אנשי קשר… (אשרו בטלפון את הגישה אם מופיעה בקשה)" }
        Thread({
            var msg = ""
            var client: PbapClient? = null
            val watchdog = Timer()
            try {
                val c = PbapClient(device)
                client = c
                watchdog.schedule(120_000) { try { c.close() } catch (_: Exception) {} }
                c.open()
                val contacts = LinkedHashMap<String, Contact>()
                var gotBook = false
                for (path in listOf("telecom/pb.vcf", "SIM1/telecom/pb.vcf")) {
                    try {
                        val cards = VCardParser.parse(c.pull(path, "x-bt/phonebook"))
                        gotBook = true
                        cards.forEachIndexed { idx, card ->
                            if (path == "telecom/pb.vcf" && idx == 0 && card.name.isBlank()) return@forEachIndexed
                            for (num in card.numbers) {
                                val key = Repo.norm(num)
                                if (key.isNotEmpty() && !contacts.containsKey(key)) {
                                    contacts[key] = Contact(card.name.ifBlank { num }, num)
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                val history = ArrayList<CallEntry>()
                var gotHistory = false
                for ((path, type) in listOf("telecom/ich.vcf" to 1, "telecom/och.vcf" to 2, "telecom/mch.vcf" to 3)) {
                    try {
                        val cards = VCardParser.parse(c.pull(path, "x-bt/phonebook"))
                        gotHistory = true
                        for (card in cards) {
                            val num = card.numbers.firstOrNull() ?: ""
                            history.add(CallEntry(num, card.name, if (card.callType > 0) card.callType else type, card.time))
                        }
                    } catch (_: Exception) {
                    }
                }
                if (!gotHistory) {
                    try {
                        val cards = VCardParser.parse(c.pull("telecom/cch.vcf", "x-bt/phonebook"))
                        gotHistory = true
                        for (card in cards) {
                            history.add(CallEntry(card.numbers.firstOrNull() ?: "", card.name, card.callType, card.time))
                        }
                    } catch (_: Exception) {
                    }
                }
                if (gotBook && contacts.isNotEmpty()) Repo.setContacts(contacts.values.toList())
                if (gotHistory) Repo.setPhoneHistory(history)
                Prefs.lastSync = System.currentTimeMillis()
                msg = when {
                    !gotBook && !gotHistory -> "הטלפון לא שיתף אנשי קשר/שיחות"
                    else -> "סונכרנו ${contacts.size} אנשי קשר ו-${history.size} שיחות"
                }
            } catch (e: Exception) {
                msg = "סנכרון נכשל: " + (e.message ?: e.javaClass.simpleName)
            } finally {
                watchdog.cancel()
                try {
                    client?.close()
                } catch (_: Exception) {
                }
                running = false
            }
            val m = msg
            HfState.update { syncMsg = m }
        }, "pbap-sync").start()
    }
}
