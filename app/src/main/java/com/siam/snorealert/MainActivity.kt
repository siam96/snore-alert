package com.siam.snorealert

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView

class MainActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var meter: TextView
    private lateinit var button: Button
    private lateinit var report: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val refresh = object : Runnable {
        override fun run() {
            status.text = SnoreService.status
            meter.text = "এখন শব্দ: ${SnoreService.level}   |   সর্বোচ্চ (৮ সেকেন্ডে): ${SnoreService.peak}"
            button.text = if (SnoreService.running) "Stop" else "Start"
            val log = getSharedPreferences(SnoreService.PREFS, MODE_PRIVATE)
                .getString("log", "") ?: ""
            val lines = log.lines().filter { it.isNotBlank() }
            report.text = "নাক ডেকেছে: ${lines.size} বার\n\n" + lines.reversed().joinToString("\n")
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences(SnoreService.PREFS, MODE_PRIVATE)
        val pad = (20 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad * 2, pad, pad)
        }
        fun label(value: String, size: Float) = TextView(this).apply {
            text = value
            textSize = size
            setPadding(0, pad / 2, 0, pad / 2)
        }
        fun number(title: String, key: String, default: Int, max: Int) {
            root.addView(label(title, 16f))
            root.addView(EditText(this).apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setText(prefs.getInt(key, default).toString())
                addTextChangedListener(object : TextWatcher {
                    override fun afterTextChanged(text: Editable?) {
                        val value = text.toString().toIntOrNull() ?: return
                        prefs.edit().putInt(key, value.coerceIn(1, max)).apply()
                    }
                    override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                    override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                })
            })
        }
        fun sensitivity() {
            root.addView(label("সংবেদনশীলতা", 16f))
            root.addView(Spinner(this).apply {
                adapter = ArrayAdapter(
                    this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                    listOf("কম", "মাঝারি", "বেশি")
                )
                setSelection(prefs.getInt("sensitivity", 1))
                onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                    override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                        prefs.edit().putInt("sensitivity", pos).apply()
                    }
                    override fun onNothingSelected(p: AdapterView<*>?) {}
                }
            })
        }

        root.addView(label("Snore Alert", 28f))
        status = label("", 18f)
        root.addView(status)
        meter = label("", 16f)
        root.addView(meter)
        button = Button(this).apply { setOnClickListener { toggle() } }
        root.addView(button)

        number("কতবার নাক ডাকলে অ্যালার্ট (১–৫০)", "count", 2, 50)
        number("ভাইব্রেশন কত সেকেন্ড (১–৬০)", "seconds", 5, 60)
        number("কত জোরে হলে গুনবে (১–৯০)", "loudness", 50, 90)
        sensitivity()

        root.addView(Button(this).apply {
            text = "ভাইব্রেশন পরীক্ষা"
            setOnClickListener { SnoreService.vibrate(this@MainActivity, prefs.getInt("seconds", 5)) }
        })

        root.addView(Switch(this).apply {
            text = "না থামলে রিংটোন বাজাও"
            textSize = 16f
            isChecked = prefs.getBoolean("ringtone", false)
            setPadding(0, pad, 0, pad)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("ringtone", on).apply() }
        })

        report = label("", 15f)
        root.addView(report)
        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun toggle() {
        if (SnoreService.running) {
            stopService(Intent(this, SnoreService::class.java))
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(wanted.toTypedArray(), 1)
            return
        }
        startForegroundService(Intent(this, SnoreService::class.java))
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startForegroundService(Intent(this, SnoreService::class.java))
        }
    }

    override fun onResume() {
        super.onResume()
        handler.post(refresh)
    }

    override fun onPause() {
        handler.removeCallbacks(refresh)
        super.onPause()
    }
}
