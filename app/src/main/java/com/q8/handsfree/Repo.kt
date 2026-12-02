package com.q8.handsfree

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.abs

data class Contact(val name: String, val number: String)

/** type: 1 = incoming, 2 = outgoing, 3 = missed */
data class CallEntry(val number: String, val name: String, val type: Int, val time: Long)

object Repo {
    private lateinit var dir: File
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var contacts: List<Contact> = emptyList()
        private set
    @Volatile var phoneHistory: List<CallEntry> = emptyList()
        private set
    @Volatile var localHistory: List<CallEntry> = emptyList()
        private set

    fun init(c: Context) {
        dir = c.filesDir
        contacts = loadContacts()
        phoneHistory = loadCalls("phone_calls.json")
        localHistory = loadCalls("local_calls.json")
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    private fun notifyChanged() {
        main.post { for (l in listeners) l() }
    }

    fun setContacts(list: List<Contact>) {
        contacts = list.sortedBy { it.name.lowercase() }
        val arr = JSONArray()
        for (c in contacts) arr.put(JSONObject().put("n", c.name).put("p", c.number))
        write("contacts.json", arr.toString())
        notifyChanged()
    }

    fun setPhoneHistory(list: List<CallEntry>) {
        phoneHistory = list.sortedByDescending { it.time }.take(500)
        write("phone_calls.json", callsToJson(phoneHistory))
        notifyChanged()
    }

    fun addLocal(e: CallEntry) {
        if (Demo.active) return
        localHistory = (listOf(e) + localHistory).take(300)
        write("local_calls.json", callsToJson(localHistory))
        notifyChanged()
    }

    /** In-memory sample data (used only for demo/screenshots, never saved). */
    fun setDemo(c: List<Contact>, h: List<CallEntry>) {
        contacts = c.sortedBy { it.name.lowercase() }
        phoneHistory = h
        localHistory = emptyList()
        notifyChanged()
    }

    fun recents(): List<CallEntry> {
        val all = (phoneHistory + localHistory).sortedByDescending { it.time }
        val out = ArrayList<CallEntry>()
        for (e in all) {
            val dup = out.any { norm(it.number) == norm(e.number) && abs(it.time - e.time) < 120_000 }
            if (!dup) out.add(e)
            if (out.size >= 300) break
        }
        return out
    }

    fun nameFor(number: String): String? {
        if (number.isBlank()) return null
        val n = norm(number)
        if (n.isEmpty()) return null
        return contacts.firstOrNull { norm(it.number) == n }?.name
    }

    fun norm(s: String): String {
        val d = s.filter { it.isDigit() }
        return if (d.length > 9) d.takeLast(9) else d
    }

    private fun write(name: String, text: String) {
        try {
            File(dir, name).writeText(text)
        } catch (_: Exception) {
        }
    }

    private fun read(name: String): String? = try {
        val f = File(dir, name)
        if (f.exists()) f.readText() else null
    } catch (_: Exception) {
        null
    }

    private fun loadContacts(): List<Contact> {
        val t = read("contacts.json") ?: return emptyList()
        return try {
            val arr = JSONArray(t)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                Contact(o.optString("n"), o.optString("p"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun callsToJson(list: List<CallEntry>): String {
        val arr = JSONArray()
        for (c in list) {
            arr.put(JSONObject().put("p", c.number).put("n", c.name).put("t", c.type).put("d", c.time))
        }
        return arr.toString()
    }

    private fun loadCalls(name: String): List<CallEntry> {
        val t = read(name) ?: return emptyList()
        return try {
            val arr = JSONArray(t)
            (0 until arr.length()).map {
                val o = arr.getJSONObject(it)
                CallEntry(o.optString("p"), o.optString("n"), o.optInt("t"), o.optLong("d"))
            }
        } catch (_: Exception) {
            emptyList()
        }
    }
}
