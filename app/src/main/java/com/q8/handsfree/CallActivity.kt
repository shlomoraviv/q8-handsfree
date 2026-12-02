package com.q8.handsfree

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

class CallActivity : Activity() {

    private lateinit var nameV: TextView
    private lateinit var numberV: TextView
    private lateinit var stateV: TextView
    private lateinit var hintV: TextView
    private lateinit var incomingRow: LinearLayout
    private lateinit var activeBox: LinearLayout
    private lateinit var audioB: Button
    private lateinit var dtmfPad: LinearLayout
    private var openedAt = 0L
    private var sawCall = false
    private var activeSince = 0L
    private var dialNumber: String? = null
    private val handler = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { render() }
    private val ticker = object : Runnable {
        override fun run() {
            render()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        setContentView(buildUi())
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIntent(intent)
    }

    private fun handleIntent(i: Intent) {
        Demo.handle(i)
        openedAt = SystemClock.elapsedRealtime()
        sawCall = false
        i.getStringExtra("dialing")?.let { dialNumber = it }
        if (i.action == HandsfreeService.ACT_ANSWER) HandsfreeService.backend()?.answer()
        render()
    }

    override fun onResume() {
        super.onResume()
        HfState.addListener(listener)
        handler.post(ticker)
    }

    override fun onPause() {
        HfState.removeListener(listener)
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun buildUi(): View {
        val c = this
        val p = Ui.dp(c, 12)
        val root = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
            setPadding(p, p, p, p)
            gravity = Gravity.CENTER_HORIZONTAL
        }
        stateV = Ui.text(c, "", 20f, Ui.SUB).apply { gravity = Gravity.CENTER }
        nameV = Ui.text(c, "", 34f, Color.WHITE, true).apply { gravity = Gravity.CENTER; maxLines = 2 }
        numberV = Ui.text(c, "", 22f, Ui.SUB).apply { gravity = Gravity.CENTER; textDirection = View.TEXT_DIRECTION_LTR }
        hintV = Ui.text(c, "", 14f, Ui.ORANGE).apply { gravity = Gravity.CENTER }
        root.addView(stateV, Ui.lp(Ui.MATCH, Ui.WRAP, 0f, Ui.dp(c, 6)))
        root.addView(nameV, Ui.lp(Ui.MATCH, Ui.WRAP))
        root.addView(numberV, Ui.lp(Ui.MATCH, Ui.WRAP))
        root.addView(hintV, Ui.lp(Ui.MATCH, Ui.WRAP, 0f, Ui.dp(c, 4)))

        // DTMF keypad (hidden by default)
        dtmfPad = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        for (row in listOf("123", "456", "789", "*0#")) {
            val r = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL; layoutDirection = View.LAYOUT_DIRECTION_LTR }
            for (k in row) r.addView(Ui.button(c, k.toString(), Ui.CARD, 24f) { HandsfreeService.backend()?.dtmf(k) },
                Ui.lp(0, Ui.MATCH, 1f, Ui.dp(c, 3)))
            dtmfPad.addView(r, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        }
        val spacer = View(c)
        root.addView(spacer, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        root.addView(dtmfPad, LinearLayout.LayoutParams(Ui.MATCH, 0, 3f))

        val big = Ui.dp(c, 84)
        val m = Ui.dp(c, 6)
        incomingRow = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        incomingRow.addView(Ui.button(c, "📞\nמענה", Ui.GREEN, 24f) { HandsfreeService.backend()?.answer() }, Ui.lp(0, big, 1f, m))
        incomingRow.addView(Ui.button(c, "⛔\nדחייה", Ui.RED, 24f) { HandsfreeService.backend()?.reject() }, Ui.lp(0, big, 1f, m))
        root.addView(incomingRow, Ui.lp(Ui.MATCH, Ui.WRAP))

        activeBox = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val tools = LinearLayout(c).apply { orientation = LinearLayout.HORIZONTAL }
        tools.addView(Ui.button(c, "🔉", Ui.CARD, 24f) { HandsfreeService.backend()?.volume(false) }, Ui.lp(0, Ui.dp(c, 60), 1f, m))
        tools.addView(Ui.button(c, "⌨️", Ui.CARD, 24f) {
            dtmfPad.visibility = if (dtmfPad.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }, Ui.lp(0, Ui.dp(c, 60), 1f, m))
        tools.addView(Ui.button(c, "🔊", Ui.CARD, 24f) { HandsfreeService.backend()?.volume(true) }, Ui.lp(0, Ui.dp(c, 60), 1f, m))
        activeBox.addView(tools, Ui.lp(Ui.MATCH, Ui.WRAP))
        audioB = Ui.button(c, "", Ui.BLUE, 17f) { HandsfreeService.backend()?.switchAudio() }
        activeBox.addView(audioB, Ui.lp(Ui.MATCH, Ui.dp(c, 56), 0f, m))
        activeBox.addView(Ui.button(c, "📵 ניתוק", Ui.RED, 26f) {
            HandsfreeService.backend()?.hangup()
            if (HfState.calls.isEmpty()) finish()
        }, Ui.lp(Ui.MATCH, big, 0f, m))
        root.addView(activeBox, Ui.lp(Ui.MATCH, Ui.WRAP))
        return root
    }

    private fun render() {
        if (!::nameV.isInitialized) return
        val call = HfState.primaryCall
        val elapsed = SystemClock.elapsedRealtime() - openedAt
        if (call == null) {
            activeSince = 0
            if (sawCall || elapsed > 12_000 || (dialNumber == null && elapsed > 3000)) {
                finish(); return
            }
            val num = dialNumber ?: ""
            nameV.text = Repo.nameFor(num) ?: num
            numberV.text = if (Repo.nameFor(num) != null) num else ""
            stateV.text = if (dialNumber != null) "מחייג…" else ""
            incomingRow.visibility = View.GONE
            activeBox.visibility = View.VISIBLE
            audioB.visibility = View.GONE
            hintV.text = ""
            return
        }
        sawCall = true
        val num = call.number.ifEmpty { if (call.outgoing) dialNumber ?: "" else "" }
        val name = Repo.nameFor(num)
        nameV.text = name ?: num.ifEmpty { "מספר לא מזוהה" }
        numberV.text = if (name != null) num else ""
        if (call.state == CallState.ACTIVE) {
            if (activeSince == 0L) activeSince = SystemClock.elapsedRealtime() - if (Demo.active) 83_000L else 0L
        } else activeSince = 0
        stateV.text = when (call.state) {
            CallState.INCOMING -> "שיחה נכנסת"
            CallState.WAITING -> "שיחה ממתינה"
            CallState.DIALING -> "מחייג…"
            CallState.ALERTING -> "מצלצל…"
            CallState.ACTIVE -> "בשיחה  " + fmt((SystemClock.elapsedRealtime() - activeSince) / 1000)
            CallState.HELD -> "בהמתנה"
        }
        val incoming = call.state == CallState.INCOMING || call.state == CallState.WAITING
        incomingRow.visibility = if (incoming) View.VISIBLE else View.GONE
        activeBox.visibility = if (incoming && call.state == CallState.INCOMING) View.GONE else View.VISIBLE
        val b = HandsfreeService.backend()
        if (b != null && b.supportsAudioSwitch && (call.state == CallState.ACTIVE || call.state == CallState.ALERTING || call.state == CallState.DIALING)) {
            audioB.visibility = View.VISIBLE
            audioB.text = if (HfState.audioOnPlayer == true) "🔊 השמע בנגן – העבר לטלפון" else "📱 השמע בטלפון – העבר לנגן"
        } else audioB.visibility = View.GONE
        hintV.text = if (b != null && !b.supportsAudioSwitch && call.state == CallState.ACTIVE)
            "מצב ישיר: הדיבור מתבצע דרך הטלפון עצמו" else ""
    }

    private fun fmt(sec: Long): String = "%02d:%02d".format(sec / 60, sec % 60)
}
