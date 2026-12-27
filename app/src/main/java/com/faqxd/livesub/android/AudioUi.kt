package com.faqxd.livesub.android

import android.app.AlertDialog
import android.content.Context
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.faqxd.livesub.android.audio.AudioControls
import com.faqxd.livesub.android.audio.AudioState

/** Audio status text, main-screen bridge and the manual controls dialog. */
object AudioUi {
    private var listener: ((String) -> Unit)? = null
    private var current = ""

    fun publish(text: String) { current = text; listener?.invoke(text) }

    fun listen(value: ((String) -> Unit)?) { listener = value; value?.invoke(current) }

    fun label(context: Context, state: AudioState, confidence: Int): String {
        val name = context.resources.getStringArray(R.array.audio_states)[state.ordinal]
        return context.getString(R.string.audio_state_format, name, confidence)
    }

    fun load(context: Context) {
        val p = context.getSharedPreferences("nabd_audio", Context.MODE_PRIVATE)
        AudioControls.auto = p.getBoolean("auto", true)
        AudioControls.gainDb = p.getInt("gain", 0)
        AudioControls.noise = p.getInt("noise", 0)
        AudioControls.clarity = p.getInt("clarity", 0)
    }

    fun showControls(context: Context) {
        load(context)
        val pad = (20 * context.resources.displayMetrics.density).toInt()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, 0)
        }
        val auto = Switch(context).apply {
            setText(R.string.audio_auto)
            isChecked = AudioControls.auto
            setOnCheckedChangeListener { _, on -> AudioControls.auto = on; save(context) }
        }
        box.addView(auto)
        fun slider(title: Int, min: Int, max: Int, value: Int, set: (Int) -> Unit) {
            val text = TextView(context)
            fun show(v: Int) { text.text = context.getString(title, v) }
            show(value)
            box.addView(text)
            box.addView(SeekBar(context).apply {
                this.max = max - min
                progress = value - min
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        set(progress + min); show(progress + min); save(context)
                    }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
            })
        }
        slider(R.string.audio_gain, -12, 12, AudioControls.gainDb) { AudioControls.gainDb = it }
        slider(R.string.audio_noise, 0, 100, AudioControls.noise) { AudioControls.noise = it }
        slider(R.string.audio_clarity, 0, 100, AudioControls.clarity) { AudioControls.clarity = it }
        AlertDialog.Builder(context)
            .setTitle(R.string.audio_controls)
            .setView(box)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    private fun save(context: Context) {
        context.getSharedPreferences("nabd_audio", Context.MODE_PRIVATE).edit()
            .putBoolean("auto", AudioControls.auto)
            .putInt("gain", AudioControls.gainDb)
            .putInt("noise", AudioControls.noise)
            .putInt("clarity", AudioControls.clarity)
            .apply()
    }
}
