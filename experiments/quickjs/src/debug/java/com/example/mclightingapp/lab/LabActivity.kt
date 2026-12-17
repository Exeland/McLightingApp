package com.example.mclightingapp.lab

import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.appcompat.app.AppCompatActivity
import com.example.mclightingapp.ControlActivity
import com.example.mclightingapp.R
import com.example.mclightingapp.audio.AudioMonitorActivity
import com.example.mclightingapp.audio.CAPTURE_ONLY_EXTRA
import com.example.mclightingapp.realtime.AudioModulationActivity
import com.example.mclightingapp.realtime.RealtimeTestActivity

class LabActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val menu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val inset = (16 * resources.displayMetrics.density).toInt()
            setPadding(inset, inset, inset, inset)
        }

        fun addEntry(label: Int, destination: Intent) {
            menu.addView(Button(this).apply {
                setText(label)
                setOnClickListener { startActivity(destination) }
            })
        }

        addEntry(R.string.lab_capture_diagnostics, monitor(captureOnly = true))
        addEntry(R.string.lab_audio_analyzer, monitor(captureOnly = false))
        addEntry(R.string.lab_realtime, Intent(this, RealtimeTestActivity::class.java))
        addEntry(R.string.lab_modulation, Intent(this, AudioModulationActivity::class.java))
        addEntry(R.string.devices, Intent(this, ControlActivity::class.java))
        setContentView(ScrollView(this).apply { addView(menu) })
    }

    private fun monitor(captureOnly: Boolean) = Intent(this, AudioMonitorActivity::class.java)
        .putExtra(CAPTURE_ONLY_EXTRA, captureOnly)
}
