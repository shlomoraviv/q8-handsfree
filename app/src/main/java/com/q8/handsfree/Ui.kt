package com.q8.handsfree

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

object Ui {
    val BG = Color.parseColor("#0F1720")
    val CARD = Color.parseColor("#1E2A36")
    val GREEN = Color.parseColor("#1FA855")
    val RED = Color.parseColor("#D93025")
    val BLUE = Color.parseColor("#1A73E8")
    val ORANGE = Color.parseColor("#E37400")
    val SUB = Color.parseColor("#9FB3C8")
    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    fun dp(c: Context, v: Int): Int = (v * c.resources.displayMetrics.density).toInt()

    fun bg(color: Int, radius: Float = 28f): GradientDrawable =
        GradientDrawable().apply { setColor(color); cornerRadius = radius }

    fun button(c: Context, text: String, color: Int, size: Float = 20f, onClick: () -> Unit): Button =
        Button(c).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = size
            isAllCaps = false
            background = bg(color)
            setPadding(dp(c, 6), dp(c, 6), dp(c, 6), dp(c, 6))
            setOnClickListener { onClick() }
        }

    fun text(c: Context, t: String, size: Float = 18f, color: Int = Color.WHITE, bold: Boolean = false): TextView =
        TextView(c).apply {
            text = t
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    fun lp(w: Int, h: Int, weight: Float = 0f, margin: Int = 0): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(w, h, weight).apply { setMargins(margin, margin, margin, margin) }
}

class Row(val icon: String, val iconColor: Int, val title: String, val sub: String, val number: String)

class RowAdapter(private val ctx: Context) : BaseAdapter() {
    var items: List<Row> = emptyList()
        set(v) {
            field = v; notifyDataSetChanged()
        }

    override fun getCount() = items.size
    override fun getItem(position: Int): Any = items[position]
    override fun getItemId(position: Int) = position.toLong()

    private class Holder(val icon: TextView, val title: TextView, val sub: TextView)

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        val view: View
        val h: Holder
        if (convertView == null) {
            val p = Ui.dp(ctx, 10)
            val root = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(p, p, p, p)
            }
            val icon = Ui.text(ctx, "", 26f).apply { gravity = Gravity.CENTER }
            root.addView(icon, LinearLayout.LayoutParams(Ui.dp(ctx, 44), Ui.WRAP))
            val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(p, 0, p, 0) }
            val title = Ui.text(ctx, "", 20f, bold = true).apply { maxLines = 1 }
            val sub = Ui.text(ctx, "", 14f, Ui.SUB).apply { maxLines = 1 }
            col.addView(title); col.addView(sub)
            root.addView(col, LinearLayout.LayoutParams(0, Ui.WRAP, 1f))
            h = Holder(icon, title, sub)
            root.tag = h
            view = root
        } else {
            view = convertView
            h = convertView.tag as Holder
        }
        val r = items[position]
        h.icon.text = r.icon
        h.icon.setTextColor(r.iconColor)
        h.title.text = r.title
        h.sub.text = r.sub
        return view
    }
}

object Root {
    fun available(): Boolean = try {
        val (code, out) = run("id")
        code == 0 && out.contains("uid=0")
    } catch (_: Throwable) {
        false
    }

    fun run(script: String): Pair<Int, String> {
        val p = ProcessBuilder("su").redirectErrorStream(true).start()
        p.outputStream.bufferedWriter().use { w ->
            w.write(script)
            w.write("\nexit\n")
        }
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    private const val PROPS =
        "for P in bluetooth.profile.hfp.hf.enabled bluetooth.profile.pbap.client.enabled; do\n" +
            "  resetprop \"\$P\" true 2>/dev/null || setprop \"\$P\" true\n" +
            "done\n"

    private const val RESTART_BT =
        "cmd bluetooth_manager disable 2>/dev/null || svc bluetooth disable\n" +
            "sleep 4\n" +
            "killall com.android.bluetooth 2>/dev/null; killall com.google.android.bluetooth 2>/dev/null\n" +
            "sleep 1\n" +
            "cmd bluetooth_manager enable 2>/dev/null || svc bluetooth enable\n" +
            "sleep 3\n"

    /** Temporarily enable the system hands-free (HFP client) + PBAP client roles until reboot. */
    fun enableTemporary(): String {
        val (_, out) = run(PROPS + RESTART_BT + "echo HF=\$(getprop bluetooth.profile.hfp.hf.enabled)\n")
        return out
    }

    fun disableAg(): String {
        val (_, out) = run(
            "resetprop bluetooth.profile.hfp.ag.enabled false 2>/dev/null || setprop bluetooth.profile.hfp.ag.enabled false\n" +
                RESTART_BT + "echo AG=\$(getprop bluetooth.profile.hfp.ag.enabled)\n"
        )
        return out
    }

    /** Permanent install as a Magisk/KernelSU module: system props + privileged app with BLUETOOTH_PRIVILEGED. */
    fun installModule(apkPath: String): String {
        val m = "/data/adb/modules/q8handsfree"
        val script = """
            rm -rf $m
            mkdir -p $m/system/priv-app/Q8Handsfree $m/system/etc/permissions
            cat > $m/module.prop <<'EOF'
            id=q8handsfree
            name=Q8 Handsfree enabler
            version=1.0
            versionCode=1
            author=q8handsfree
            description=Enables Bluetooth hands-free (HFP client) and PBAP client, installs Q8 Handsfree as a privileged app
            EOF
            cat > $m/system.prop <<'EOF'
            bluetooth.profile.hfp.hf.enabled=true
            bluetooth.profile.pbap.client.enabled=true
            EOF
            cp '$apkPath' $m/system/priv-app/Q8Handsfree/Q8Handsfree.apk
            cat > $m/system/etc/permissions/privapp-permissions-com.q8.handsfree.xml <<'EOF'
            <?xml version="1.0" encoding="utf-8"?>
            <permissions>
                <privapp-permissions package="com.q8.handsfree">
                    <permission name="android.permission.BLUETOOTH_PRIVILEGED"/>
                </privapp-permissions>
            </permissions>
            EOF
            chmod 755 $m $m/system $m/system/priv-app $m/system/priv-app/Q8Handsfree $m/system/etc $m/system/etc/permissions
            chmod 644 $m/module.prop $m/system.prop $m/system/priv-app/Q8Handsfree/Q8Handsfree.apk $m/system/etc/permissions/privapp-permissions-com.q8.handsfree.xml
            chcon -R u:object_r:system_file:s0 $m/system 2>/dev/null
            ls $m/system/priv-app/Q8Handsfree/ && echo INSTALL_OK
        """.trimIndent()
        val (_, out) = run(PROPS + script)
        return out
    }

    fun removeModule(): String = run("rm -rf /data/adb/modules/q8handsfree && echo REMOVED").second

    fun reboot() {
        try {
            run("svc power reboot || reboot")
        } catch (_: Throwable) {
        }
    }
}
