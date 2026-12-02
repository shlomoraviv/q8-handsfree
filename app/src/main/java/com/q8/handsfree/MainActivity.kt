package com.q8.handsfree

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {

    private lateinit var status: TextView
    private val pages = ArrayList<View>()
    private val navButtons = ArrayList<Button>()
    private val number = StringBuilder()
    private lateinit var numberView: TextView
    private lateinit var nameView: TextView
    private lateinit var recentsAdapter: RowAdapter
    private lateinit var contactsAdapter: RowAdapter
    private lateinit var recentsEmpty: TextView
    private lateinit var contactsEmpty: TextView
    private lateinit var syncInfo: TextView
    private lateinit var settingsBox: LinearLayout
    private var search = ""
    private var currentPage = 0

    private val stateListener: () -> Unit = { refreshStatus() }
    private val repoListener: () -> Unit = { refreshLists() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.layoutDirection = View.LAYOUT_DIRECTION_RTL
        setContentView(buildUi())
        if (applyDemo(intent)) return
        showPage(0)
        requestPerms()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        applyDemo(intent)
    }

    private fun applyDemo(i: Intent?): Boolean {
        if (!Demo.handle(i)) return false
        number.setLength(0)
        i?.getStringExtra("number")?.let { number.append(it) }
        updateNumber()
        showPage(i?.getIntExtra("page", 0) ?: 0)
        if (i?.getStringExtra("call") != null) {
            startActivity(Intent(this, CallActivity::class.java).putExtras(i))
        }
        return true
    }

    override fun onResume() {
        super.onResume()
        HfState.addListener(stateListener)
        Repo.addListener(repoListener)
        refreshStatus()
        refreshLists()
        if (currentPage == 3) buildSettings()
        if (hasBt() && !Demo.active) HandsfreeService.start(this)
    }

    override fun onPause() {
        HfState.removeListener(stateListener)
        Repo.removeListener(repoListener)
        super.onPause()
    }

    private fun hasBt() = Build.VERSION.SDK_INT < 31 ||
        checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val need = ArrayList<String>()
        if (Build.VERSION.SDK_INT >= 31) need.add(Manifest.permission.BLUETOOTH_CONNECT)
        if (Build.VERSION.SDK_INT >= 33) need.add(Manifest.permission.POST_NOTIFICATIONS)
        need.add(Manifest.permission.CALL_PHONE)
        need.add(Manifest.permission.READ_PHONE_STATE)
        need.add(Manifest.permission.ANSWER_PHONE_CALLS)
        val missing = need.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        else HandsfreeService.start(this)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasBt()) HandsfreeService.start(this, HandsfreeService.ACT_RESTART)
        else toast("ללא הרשאת Bluetooth האפליקציה לא יכולה לעבוד")
    }

    // ------------------------------------------------------------------ UI

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Ui.BG)
        }
        status = Ui.text(this, "", 18f, bold = true).apply {
            gravity = Gravity.CENTER
            val p = Ui.dp(this@MainActivity, 10)
            setPadding(p, p, p, p)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setOnClickListener {
                if (HfState.calls.isNotEmpty()) startActivity(Intent(this@MainActivity, CallActivity::class.java))
                else showPage(3)
            }
        }
        root.addView(status, Ui.lp(Ui.MATCH, Ui.WRAP))

        val content = android.widget.FrameLayout(this)
        pages.add(dialPage()); pages.add(recentsPage()); pages.add(contactsPage()); pages.add(settingsPage())
        for (p in pages) content.addView(p, android.widget.FrameLayout.LayoutParams(Ui.MATCH, Ui.MATCH))
        root.addView(content, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))

        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val titles = listOf("⌨️\nחיוג", "🕘\nאחרונות", "👤\nאנשי קשר", "⚙️\nהגדרות")
        titles.forEachIndexed { i, t ->
            val b = Ui.button(this, t, Ui.CARD, 15f) { showPage(i) }
            navButtons.add(b)
            nav.addView(b, Ui.lp(0, Ui.dp(this, 64), 1f, Ui.dp(this, 3)))
        }
        root.addView(nav, Ui.lp(Ui.MATCH, Ui.WRAP))
        return root
    }

    private fun showPage(i: Int) {
        currentPage = i
        pages.forEachIndexed { idx, v -> v.visibility = if (idx == i) View.VISIBLE else View.GONE }
        navButtons.forEachIndexed { idx, b -> b.background = Ui.bg(if (idx == i) Ui.BLUE else Ui.CARD) }
        if (i == 3) buildSettings()
        if (i == 1 || i == 2) refreshLists()
    }

    private fun dialPage(): View {
        val m = Ui.dp(this, 4)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(m * 2, m, m * 2, m)
        }
        numberView = Ui.text(this, "", 34f, bold = true).apply {
            gravity = Gravity.CENTER
            textDirection = View.TEXT_DIRECTION_LTR
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.START
        }
        nameView = Ui.text(this, "", 16f, Ui.SUB).apply { gravity = Gravity.CENTER; maxLines = 1 }
        root.addView(numberView, Ui.lp(Ui.MATCH, Ui.WRAP))
        root.addView(nameView, Ui.lp(Ui.MATCH, Ui.WRAP))

        val keys = listOf(listOf("1", "2", "3"), listOf("4", "5", "6"), listOf("7", "8", "9"), listOf("*", "0", "#"))
        val pad = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (row in keys) {
            val r = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutDirection = View.LAYOUT_DIRECTION_LTR
            }
            for (k in row) {
                val b = Ui.button(this, if (k == "0") "0 +" else k, Ui.CARD, 28f) { press(k) }
                if (k == "0") b.setOnLongClickListener { press("+"); true }
                r.addView(b, Ui.lp(0, Ui.MATCH, 1f, m))
            }
            pad.addView(r, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        }
        root.addView(pad, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val del = Ui.button(this, "⌫ מחק", Ui.CARD, 20f) { backspace() }
        del.setOnLongClickListener { number.setLength(0); updateNumber(); true }
        actions.addView(Ui.button(this, "📞 חייג", Ui.GREEN, 24f) { dialTyped() }, Ui.lp(0, Ui.dp(this, 68), 2f, m))
        actions.addView(del, Ui.lp(0, Ui.dp(this, 68), 1f, m))
        root.addView(actions, Ui.lp(Ui.MATCH, Ui.WRAP))
        updateNumber()
        return root
    }

    private fun press(k: String) {
        if (number.length < 30) number.append(k)
        updateNumber()
    }

    private fun backspace() {
        if (number.isNotEmpty()) number.setLength(number.length - 1)
        updateNumber()
    }

    private fun updateNumber() {
        numberView.text = if (number.isEmpty()) "" else number.toString()
        nameView.text = if (number.isEmpty()) "הקישו מספר (לחיצה על 'חייג' כשריק = חיוג חוזר)"
        else Repo.nameFor(number.toString()) ?: ""
    }

    private fun dialTyped() {
        if (number.isEmpty()) {
            val last = Prefs.lastDialed
            if (last.isNotEmpty()) {
                number.append(last); updateNumber()
            } else toast("הקישו מספר")
            return
        }
        placeCall(number.toString())
    }

    private fun placeCall(num: String) {
        val b = HandsfreeService.backend()
        if (b == null || HfState.conn != Conn.CONNECTED) {
            toast("הטלפון לא מחובר כרגע")
            return
        }
        Prefs.lastDialed = num
        b.dial(num)
        number.setLength(0); updateNumber()
        startActivity(Intent(this, CallActivity::class.java).putExtra("dialing", num))
    }

    private fun confirmDial(num: String, title: String) {
        if (num.isBlank()) return
        AlertDialog.Builder(this)
            .setTitle("להתקשר?")
            .setMessage(if (title != num) "$title\n$num" else num)
            .setPositiveButton("📞 חייג") { _, _ -> placeCall(num) }
            .setNegativeButton("ביטול", null)
            .show()
    }

    private fun recentsPage(): View {
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        recentsEmpty = Ui.text(this, "", 16f, Ui.SUB).apply {
            gravity = Gravity.CENTER
            val p = Ui.dp(this@MainActivity, 16); setPadding(p, p, p, p)
        }
        root.addView(recentsEmpty, Ui.lp(Ui.MATCH, Ui.WRAP))
        recentsAdapter = RowAdapter(this)
        val list = ListView(this).apply {
            adapter = recentsAdapter
            setOnItemClickListener { _, _, pos, _ -> recentsAdapter.items[pos].let { confirmDial(it.number, it.title) } }
        }
        root.addView(list, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        return root
    }

    private fun contactsPage(): View {
        val m = Ui.dp(this, 6)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(m, m, m, 0) }
        val searchBox = EditText(this).apply {
            hint = "🔍 חיפוש שם או מספר"
            setHintTextColor(Ui.SUB)
            setTextColor(Color.WHITE)
            textSize = 20f
            inputType = InputType.TYPE_CLASS_TEXT
            background = Ui.bg(Ui.CARD)
            setPadding(m * 2, m * 2, m * 2, m * 2)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    search = s?.toString()?.trim() ?: ""; refreshLists()
                }
            })
        }
        root.addView(searchBox, Ui.lp(Ui.MATCH, Ui.WRAP, 0f, m))
        contactsEmpty = Ui.text(this, "", 16f, Ui.SUB).apply { gravity = Gravity.CENTER; setPadding(m, m, m, m) }
        root.addView(contactsEmpty, Ui.lp(Ui.MATCH, Ui.WRAP))
        contactsAdapter = RowAdapter(this)
        val list = ListView(this).apply {
            adapter = contactsAdapter
            setOnItemClickListener { _, _, pos, _ -> contactsAdapter.items[pos].let { confirmDial(it.number, it.title) } }
        }
        root.addView(list, LinearLayout.LayoutParams(Ui.MATCH, 0, 1f))
        syncInfo = Ui.text(this, "", 14f, Ui.SUB).apply { gravity = Gravity.CENTER }
        root.addView(syncInfo, Ui.lp(Ui.MATCH, Ui.WRAP))
        root.addView(Ui.button(this, "🔄 סנכרון אנשי קשר ושיחות מהטלפון", Ui.BLUE, 17f) { syncNow() },
            Ui.lp(Ui.MATCH, Ui.dp(this, 56), 0f, m))
        return root
    }

    private fun syncNow() {
        val s = HandsfreeService.instance
        if (s == null) {
            toast("השירות לא פעיל"); return
        }
        s.syncNow()
    }

    private fun settingsPage(): View {
        val scroll = ScrollView(this)
        settingsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val p = Ui.dp(this@MainActivity, 10); setPadding(p, p, p, p)
        }
        scroll.addView(settingsBox)
        return scroll
    }

    private fun section(t: String) {
        settingsBox.addView(Ui.text(this, t, 19f, Color.WHITE, true).apply {
            setPadding(0, Ui.dp(this@MainActivity, 14), 0, Ui.dp(this@MainActivity, 4))
        })
    }

    private fun note(t: String) {
        settingsBox.addView(Ui.text(this, t, 14f, Ui.SUB))
    }

    private fun sBtn(t: String, color: Int = Ui.CARD, onClick: () -> Unit) {
        settingsBox.addView(Ui.button(this, t, color, 17f, onClick), Ui.lp(Ui.MATCH, Ui.dp(this, 56), 0f, Ui.dp(this, 4)))
    }

    private fun buildSettings() {
        settingsBox.removeAllViews()
        section("📱 הטלפון")
        note("טלפון נבחר: " + (deviceLabel() ?: "לא נבחר"))
        sBtn("בחירת הטלפון (Q8) מרשימת המכשירים", Ui.BLUE) { pickDevice() }
        sBtn("פתיחת הגדרות Bluetooth (צימוד טלפון חדש)") {
            startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
        }
        sBtn("🔁 התחברות מחדש") { HandsfreeService.start(this, HandsfreeService.ACT_RESTART); toast("מתחבר מחדש…") }

        section("🔌 מצב חיבור")
        val modes = arrayOf("אוטומטי (מומלץ)", "מערכת – שמע דרך הנגן", "ישיר – ללא רוט")
        note("מצב נוכחי: " + modes[Prefs.mode] + (if (HfState.mode.isNotEmpty()) "  •  פעיל: ${HfState.mode}" else ""))
        sBtn("שינוי מצב חיבור") {
            AlertDialog.Builder(this).setTitle("מצב חיבור")
                .setSingleChoiceItems(modes, Prefs.mode) { d, which ->
                    Prefs.mode = which; d.dismiss()
                    HandsfreeService.start(this, HandsfreeService.ACT_RESTART)
                    buildSettings()
                }.show()
        }
        sBtn(if (Prefs.autoAudio) "✅ העברת שמע אוטומטית לנגן בשיחה" else "⬜ העברת שמע אוטומטית לנגן בשיחה") {
            Prefs.autoAudio = !Prefs.autoAudio; buildSettings()
        }

        section("🛡️ יציבות")
        val pm = getSystemService(PowerManager::class.java)
        val ignoring = pm.isIgnoringBatteryOptimizations(packageName)
        sBtn(if (ignoring) "✅ פועל ברקע ללא הגבלת סוללה" else "⚠️ אפשר פעולה ברקע (ללא חיסכון סוללה)") {
            if (!ignoring) try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        val overlay = Settings.canDrawOverlays(this)
        sBtn(if (overlay) "✅ מסך שיחה נכנסת קופץ אוטומטית" else "⚠️ אפשר הקפצת מסך שיחה נכנסת") {
            if (!overlay) startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }

        section("🔓 אפשרויות רוט (לשמע מלא דרך הנגן)")
        note("אם הנגן לא תומך בדיבורית מערכת, ניתן להפעיל אותה עם רוט (Magisk/KernelSU). ללא רוט האפליקציה עובדת במצב ישיר.")
        sBtn("הפעלת דיבורית מערכת (עד הפעלה מחדש)") {
            rootTask("מפעיל…") { Root.enableTemporary() }
        }
        sBtn("התקנה קבועה (מודול Magisk + הרשאות מערכת)", Ui.ORANGE) {
            AlertDialog.Builder(this).setTitle("התקנה קבועה")
                .setMessage("ייווצר מודול Magisk שמפעיל את פרופיל הדיבורית של המערכת ומתקין את האפליקציה כאפליקציית מערכת. לאחר מכן נדרשת הפעלה מחדש של הנגן.")
                .setPositiveButton("התקן") { _, _ ->
                    rootTask("מתקין…") { Root.installModule(applicationInfo.sourceDir) }
                }
                .setNegativeButton("ביטול", null).show()
        }
        sBtn("כיבוי תפקיד AG בנגן (אם השיחות לא עוברות)") {
            rootTask("מבצע…") { Root.disableAg() }
        }
        sBtn("הסרת המודול") { rootTask("מסיר…") { Root.removeModule() } }
        sBtn("🔄 הפעלה מחדש של הנגן (רוט)") { Thread { Root.reboot() }.start() }

        section("🩺 אבחון")
        val diag = Ui.text(this, "טוען…", 13f, Ui.SUB).apply { textDirection = View.TEXT_DIRECTION_LOCALE }
        settingsBox.addView(diag)
        Thread {
            val hf = getprop("bluetooth.profile.hfp.hf.enabled")
            val pbap = getprop("bluetooth.profile.pbap.client.enabled")
            val ag = getprop("bluetooth.profile.hfp.ag.enabled")
            val priv = checkSelfPermission("android.permission.BLUETOOTH_PRIVILEGED") == PackageManager.PERMISSION_GRANTED
            val sys = when (HfState.systemHfpAvailable) { true -> "זמין ✅"; false -> "לא זמין ❌"; null -> "לא נבדק" }
            val audio = when (HfState.audioOnPlayer) { true -> "בנגן"; false -> "בטלפון"; null -> "לא ידוע" }
            val text = "דגם: ${Build.MANUFACTURER} ${Build.MODEL} • Android ${Build.VERSION.RELEASE}\n" +
                "גרסת אפליקציה: ${packageManager.getPackageInfo(packageName, 0).versionName}\n" +
                "דיבורית מערכת (HFP-HF): $sys\n" +
                "hfp.hf=$hf  pbap.client=$pbap  hfp.ag=$ag\n" +
                "הרשאת מערכת: ${if (priv) "יש ✅" else "אין"}\n" +
                "מצב פעיל: ${HfState.mode.ifEmpty { "-" }}\n" +
                "חיבור: ${HfState.conn}  •  שמע: $audio\n" +
                "שגיאה אחרונה: ${HfState.lastError.ifEmpty { "-" }}\n" +
                "סנכרון: ${HfState.syncMsg.ifEmpty { "-" }}"
            runOnUiThread { diag.text = text }
        }.start()
    }

    private fun getprop(k: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("getprop", k))
        p.inputStream.bufferedReader().readText().trim().ifEmpty { "(ריק)" }
    } catch (_: Throwable) {
        "?"
    }

    private fun rootTask(title: String, job: () -> String) {
        val dlg = AlertDialog.Builder(this).setTitle(title).setMessage("ממתין לאישור רוט…").setCancelable(false).show()
        Thread {
            val out = try {
                if (!Root.available()) "לא נמצאה גישת רוט בנגן." else job()
            } catch (t: Throwable) {
                "שגיאה: ${t.message}"
            }
            runOnUiThread {
                dlg.dismiss()
                AlertDialog.Builder(this).setTitle("תוצאה").setMessage(out.ifBlank { "בוצע" })
                    .setPositiveButton("אישור", null).show()
                HandsfreeService.start(this, HandsfreeService.ACT_RESTART)
                if (currentPage == 3) buildSettings()
            }
        }.start()
    }

    private fun deviceLabel(): String? {
        if (Demo.active) return "Q8"
        val addr = Prefs.deviceAddress ?: return null
        return try {
            val d = getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(addr)
            "${d.name ?: ""} ($addr)"
        } catch (_: Throwable) {
            addr
        }
    }

    private fun pickDevice() {
        if (!hasBt()) {
            requestPerms(); return
        }
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            toast("הפעילו Bluetooth בנגן"); startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); return
        }
        val devices: List<BluetoothDevice> = try { adapter.bondedDevices.toList() } catch (_: Throwable) { emptyList() }
        if (devices.isEmpty()) {
            AlertDialog.Builder(this).setTitle("אין מכשירים מצומדים")
                .setMessage("יש לצמד קודם את הטלפון לנגן:\n1. בטלפון Q8 הפעילו Bluetooth והפכו אותו לגלוי.\n2. בנגן פתחו הגדרות Bluetooth ובחרו את הטלפון.\n3. אשרו את הקוד בשני המכשירים.")
                .setPositiveButton("להגדרות Bluetooth") { _, _ -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
                .setNegativeButton("סגור", null).show()
            return
        }
        val names = devices.map { (it.name ?: "ללא שם") + "\n" + it.address }.toTypedArray()
        AlertDialog.Builder(this).setTitle("בחרו את הטלפון")
            .setItems(names) { _, which ->
                Prefs.deviceAddress = devices[which].address
                Prefs.lastSync = 0
                HandsfreeService.start(this, HandsfreeService.ACT_RESTART)
                buildSettings()
                toast("נבחר: ${devices[which].name ?: devices[which].address}")
            }.show()
    }

    // ------------------------------------------------------------------ refresh

    private fun refreshStatus() {
        val inCall = HfState.calls.isNotEmpty()
        val (text, color) = when {
            inCall -> "📞 בשיחה – לחצו לחזרה למסך השיחה" to Ui.BLUE
            HfState.conn == Conn.CONNECTED -> {
                val extra = StringBuilder()
                if (HfState.signal >= 0) extra.append("  📶").append(HfState.signal)
                if (HfState.battery >= 0) extra.append("  🔋").append(HfState.battery)
                "✅ מחובר: ${HfState.deviceName}$extra" to Ui.GREEN
            }
            HfState.conn == Conn.CONNECTING -> "⏳ מתחבר ל-${HfState.deviceName}…" to Ui.ORANGE
            else -> ("❌ לא מחובר" + if (HfState.lastError.isNotEmpty()) "\n${HfState.lastError}" else "") to Ui.RED
        }
        status.text = text
        status.setBackgroundColor(color)
        if (::syncInfo.isInitialized) syncInfo.text = HfState.syncMsg
    }

    private fun refreshLists() {
        if (!::recentsAdapter.isInitialized) return
        val rec = Repo.recents()
        recentsAdapter.items = rec.map { e ->
            val name = e.name.ifBlank { Repo.nameFor(e.number) ?: "" }
            val (icon, color, label) = when (e.type) {
                1 -> Triple("↙", Ui.GREEN, "נכנסת")
                2 -> Triple("↗", Ui.BLUE, "יוצאת")
                3 -> Triple("✗", Ui.RED, "לא נענתה")
                else -> Triple("•", Ui.SUB, "")
            }
            val title = name.ifBlank { e.number.ifBlank { "מספר לא מזוהה" } }
            val sub = listOf(label, if (name.isNotBlank()) e.number else "", formatTime(e.time)).filter { it.isNotBlank() }.joinToString(" • ")
            Row(icon, color, title, sub, e.number)
        }
        recentsEmpty.text = if (rec.isEmpty()) "אין שיחות אחרונות עדיין.\nהשיחות יופיעו כאן לאחר סנכרון עם הטלפון או לאחר שיחה." else ""
        recentsEmpty.visibility = if (rec.isEmpty()) View.VISIBLE else View.GONE

        val q = search
        val cs = Repo.contacts.filter { q.isEmpty() || it.name.contains(q, true) || it.number.contains(q) }
        contactsAdapter.items = cs.map { Row("👤", Ui.SUB, it.name, it.number, it.number) }
        contactsEmpty.text = when {
            Repo.contacts.isEmpty() -> "אין אנשי קשר עדיין. לחצו על 'סנכרון' למטה ואשרו בטלפון את הגישה לאנשי הקשר."
            cs.isEmpty() -> "לא נמצאו תוצאות"
            else -> ""
        }
        contactsEmpty.visibility = if (contactsEmpty.text.isEmpty()) View.GONE else View.VISIBLE
        syncInfo.text = HfState.syncMsg
    }

    private fun formatTime(t: Long): String {
        if (t <= 0) return ""
        val now = Calendar.getInstance()
        val c = Calendar.getInstance().apply { timeInMillis = t }
        val sameDay = now.get(Calendar.YEAR) == c.get(Calendar.YEAR) && now.get(Calendar.DAY_OF_YEAR) == c.get(Calendar.DAY_OF_YEAR)
        val fmt = if (sameDay) "HH:mm" else "dd/MM HH:mm"
        return SimpleDateFormat(fmt, Locale.getDefault()).format(Date(t))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
