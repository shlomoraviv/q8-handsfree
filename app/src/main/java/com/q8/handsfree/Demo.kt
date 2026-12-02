package com.q8.handsfree

import android.content.Intent

/**
 * Demo mode – fills the UI with sample data so screenshots for the website can be produced
 * automatically on an emulator (GitHub Actions). Activated only by an explicit intent extra
 * (`--ez demo true`), never during normal use. Nothing is saved to storage.
 */
object Demo {
    @Volatile var active = false
        private set

    fun handle(i: Intent?): Boolean {
        if (i == null || !i.getBooleanExtra("demo", false)) return false
        if (!active) {
            active = true
            val now = System.currentTimeMillis()
            val min = 60_000L
            val contacts = listOf(
                Contact("אבא", "0501234567"),
                Contact("אמא", "0527654321"),
                Contact("משה כהן", "0541112233"),
                Contact("דוד לוי", "0533334444"),
                Contact("בית הכנסת", "039876543"),
                Contact("רבקה פרידמן", "0585556666"),
                Contact("יוסי אברהם", "0507778888"),
                Contact("מכולת השכונה", "026543210"),
                Contact("שרה גולדברג", "0549990000"),
                Contact("חיים רוזן", "0521212121")
            )
            val history = listOf(
                CallEntry("0501234567", "אבא", 1, now - 12 * min),
                CallEntry("0541112233", "משה כהן", 2, now - 47 * min),
                CallEntry("0527654321", "אמא", 3, now - 95 * min),
                CallEntry("039876543", "בית הכנסת", 2, now - 180 * min),
                CallEntry("0585556666", "רבקה פרידמן", 1, now - 26 * 60 * min),
                CallEntry("0547001122", "", 3, now - 28 * 60 * min),
                CallEntry("0533334444", "דוד לוי", 2, now - 50 * 60 * min)
            )
            Repo.setDemo(contacts, history)
        }
        when (i.getStringExtra("call")) {
            "incoming" -> HfState.update {
                calls = listOf(CallInfo("0501234567", CallState.INCOMING, false))
            }
            "active" -> HfState.update {
                calls = listOf(CallInfo("0541112233", CallState.ACTIVE, true))
            }
            else -> HfState.update { calls = emptyList() }
        }
        HfState.update {
            conn = Conn.CONNECTED
            deviceName = "Q8"
            signal = 4
            battery = 5
            mode = "ישיר (ללא רוט)"
            systemHfpAvailable = false
            audioOnPlayer = false
            lastError = ""
            syncMsg = "סונכרנו 10 אנשי קשר ו-7 שיחות"
        }
        return true
    }
}
