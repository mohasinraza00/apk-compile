package com.example.netshare

import android.Manifest
import android.app.Activity
import android.content.*
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.*
import android.text.InputType
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private val blue = Color.parseColor("#2563EB")
    private val green = Color.parseColor("#16A34A")
    private val red = Color.parseColor("#DC2626")
    private val dark = Color.parseColor("#0F172A")
    private val grey = Color.parseColor("#64748B")
    private val light = Color.parseColor("#F1F5F9")
    private val handler = Handler(Looper.getMainLooper())
    private var update: () -> Unit = {}
    private val tick = object : Runnable {
        override fun run() { update(); handler.postDelayed(this, 1000) }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun shape(c: Int, r: Int = 16) = GradientDrawable().apply { setColor(c); cornerRadius = dp(r).toFloat() }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun text(s: String, size: Float, c: Int = dark, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(c); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun LinearLayout.put(v: android.view.View, top: Int = 0) =
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
    private fun LinearLayout.card(title: String) = column().also {
        it.background = shape(Color.WHITE); it.elevation = dp(2).toFloat()
        it.setPadding(dp(18), dp(16), dp(18), dp(18))
        it.put(text(title, 16f, dark, true))
        put(it, 14)
    }

    override fun onCreate(b: Bundle?) {
        setTheme(android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        super.onCreate(b)
        window.statusBarColor = blue
        window.decorView.systemUiVisibility = 0
        val prefs = getSharedPreferences("cfg", MODE_PRIVATE)
        val root = column()

        // হেডার
        val header = column().apply { setBackgroundColor(blue); setPadding(dp(22), dp(22), dp(22), dp(24)) }
        header.put(text("NetShare BD", 26f, Color.WHITE, true))
        header.put(text("Wi-Fi ইন্টারনেট শেয়ার করুন", 14f, Color.parseColor("#DBEAFE")), 2)
        root.put(header)
        val body = column().apply { setPadding(dp(16), 0, dp(16), dp(24)) }
        root.put(body)

        val status = body.card("অবস্থা")
        val state = text("", 15f)
        state.setTextIsSelectable(true)
        status.put(state, 8)

        val form = body.card("হটস্পট সেটিংস")
        fun field(label: String, key: String, def: String, type: Int) = EditText(this).also {
            form.put(text(label, 13f, grey), 12)
            it.inputType = type; it.setText(prefs.getString(key, def)); it.textSize = 16f
            it.setTextColor(dark); it.background = shape(light, 10); it.setPadding(dp(14), dp(12), dp(14), dp(12))
            form.put(it, 4)
        }
        val name = field("হটস্পটের নাম", "name", "MyShare", InputType.TYPE_CLASS_TEXT)
        val hidden = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val shown = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val pass = field("পাসওয়ার্ড (কমপক্ষে ৮ অক্ষর)", "pass", "12345678", hidden)
        form.put(CheckBox(this).apply {
            text = "পাসওয়ার্ড দেখুন"; setTextColor(grey)
            setOnCheckedChangeListener { _, on -> pass.inputType = if (on) shown else hidden }
        }, 4)
        val limit = field("প্রতি ডিভাইসের লিমিট, MB (0 = আনলিমিটেড)", "limit", "0", InputType.TYPE_CLASS_NUMBER)
        val band5 = Switch(this).apply {
            text = "5 GHz ব্যান্ড"; textSize = 15f; setTextColor(dark); isChecked = prefs.getBoolean("band5", false)
        }
        form.put(band5, 16)

        val button = Button(this).apply { textSize = 17f; setTextColor(Color.WHITE); isAllCaps = false }
        body.addView(button, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(18) })

        val bg = Button(this).apply { text = "ব্যাকগ্রাউন্ডে চালু রাখার অনুমতি দিন"; isAllCaps = false }
        body.put(bg, 10)
        bg.setOnClickListener {
            if (getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
                Toast.makeText(this, "অনুমতি আগেই দেওয়া আছে", Toast.LENGTH_SHORT).show()
            else startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                android.net.Uri.parse("package:$packageName")))
        }

        val help = body.card("অন্য ডিভাইসে কানেক্ট করার নিয়ম")
        help.put(text("১. হটস্পটে কানেক্ট করুন\n২. Wi-Fi সেটিংসে Proxy → Manual দিন\n৩. Host: 192.168.49.1\n৪. Port: ${ProxyService.PORT}", 14f, grey), 8)

        button.setOnClickListener {
            if (ProxyService.state.startsWith("চালু")) {
                stopService(Intent(this, ProxyService::class.java))
                return@setOnClickListener
            }
            val n = name.text.toString().trim()
            val p = pass.text.toString()
            if (n.isEmpty() || n.toByteArray().size > 20 || p.length !in 8..63) {
                Toast.makeText(this, "নাম ১–২০ বাইট, পাসওয়ার্ড ৮–৬৩ অক্ষর দিন", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            val need = if (Build.VERSION.SDK_INT >= 33)
                arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES, Manifest.permission.POST_NOTIFICATIONS)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
            if (checkSelfPermission(need[0]) != 0) {
                requestPermissions(need, 1)
                Toast.makeText(this, "অনুমতি দিয়ে আবার চাপুন", Toast.LENGTH_LONG).show()
                return@setOnClickListener
            }
            prefs.edit().putString("name", n).putString("pass", p)
                .putString("limit", limit.text.toString()).putBoolean("band5", band5.isChecked).apply()
            startForegroundService(Intent(this, ProxyService::class.java))
        }

        update = {
            val on = ProxyService.state.startsWith("চালু")
            val report = ProxyService.report()
            if (state.text.toString() != report) state.text = report
            state.setTextColor(if (on) green else grey)
            button.text = if (on) "■  বন্ধ করুন" else "▶  চালু করুন"
            button.backgroundTintList = null
            button.background = shape(if (on) red else blue, 28)
            button.gravity = Gravity.CENTER
        }

        setContentView(ScrollView(this).apply { setBackgroundColor(light); addView(root) })
    }

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { handler.removeCallbacks(tick); super.onPause() }
}
