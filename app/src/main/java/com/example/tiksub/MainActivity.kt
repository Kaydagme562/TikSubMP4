package com.example.tiksub

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {
    private lateinit var pick: Button
    private lateinit var export: Button
    private lateinit var status: TextView
    private lateinit var preview: TextView
    private val worker = Executors.newSingleThreadExecutor()
    private var cues = emptyList<Cue>()
    private var busy = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) generate() else status.text = "Không có quyền lưu vào Movies trên Android 8/9."
    }
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && !busy) {
            setBusy(true)
            worker.execute {
                try {
                    val raw = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("Không đọc được file")
                    val result = SubtitleParser.parse(raw)
                    runOnUiThread {
                        if (!isDestroyed) {
                            cues = result
                            preview.text = result.joinToString("\n\n") { c ->
                                val ms = c.startMs
                                "${String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", ms/3600000, ms/60000%60, ms/1000%60, ms%1000)} | ${c.text}"
                            }
                            status.text = "Đã nạp ${result.size} câu."
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread { if (!isDestroyed) { cues = emptyList(); preview.text = ""; status.text = "Lỗi đọc file: ${e.javaClass.simpleName}: ${e.message}" } }
                } finally { runOnUiThread { if (!isDestroyed) setBusy(false) } }
            }
        }
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        pick = findViewById(R.id.pick); export = findViewById(R.id.export)
        status = findViewById(R.id.status); preview = findViewById(R.id.preview)
        pick.setOnClickListener { picker.launch(arrayOf("*/*")) }
        export.setOnClickListener {
            if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
                permission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            else generate()
        }
    }
    private fun setBusy(value: Boolean) {
        busy = value; pick.isEnabled = !value; export.isEnabled = !value && cues.isNotEmpty()
        if (value) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); export.text = "Xuất video MP4 giọng đọc" }
    }
    private fun generate() {
        if (busy || cues.isEmpty()) return
        val snapshot = cues.toList(); setBusy(true); status.text = "Đang khởi tạo TTS…"
        worker.execute {
            try {
                val result = CoverVideoGenerator(applicationContext) { message ->
                    runOnUiThread { if (!isDestroyed) { status.text = message; export.text = "Đang xử lý…" } }
                }.generate(snapshot)
                runOnUiThread { if (!isDestroyed) status.text = "Đã lưu: ${result.path}\n${result.uri}\n${result.notes}" }
            } catch (e: Exception) {
                runOnUiThread { if (!isDestroyed) status.text = "Lỗi: ${e.javaClass.simpleName}: ${e.message}" }
            } finally { runOnUiThread { if (!isDestroyed) setBusy(false) } }
        }
    }
    override fun onDestroy() { worker.shutdownNow(); super.onDestroy() }
}
