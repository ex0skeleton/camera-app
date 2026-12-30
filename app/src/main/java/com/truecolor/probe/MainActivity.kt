package com.truecolor.probe

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.truecolor.probe.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var lastOutput: ProbeOutput? = null
    private var isRunning = false

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camOk = grants[Manifest.permission.CAMERA] == true || hasPerm(Manifest.permission.CAMERA)
        val audOk = grants[Manifest.permission.RECORD_AUDIO] == true || hasPerm(Manifest.permission.RECORD_AUDIO)
        appendLog("Permissions result: CAMERA=$camOk, RECORD_AUDIO=$audOk")
        startProbe()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvDeviceHeader.text =
            "${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"

        // Surface previous crash log if present
        val crashFile = File(filesDir, "logs/last_crash.txt")
        if (crashFile.exists()) {
            appendLog("!!! Previous crash detected — it will be included in the JSON report.")
        }

        binding.btnRunProbe.setOnClickListener {
            if (isRunning) return@setOnClickListener
            val needed = mutableListOf<String>()
            if (!hasPerm(Manifest.permission.CAMERA)) needed.add(Manifest.permission.CAMERA)
            if (!hasPerm(Manifest.permission.RECORD_AUDIO)) needed.add(Manifest.permission.RECORD_AUDIO)
            if (needed.isNotEmpty()) {
                permLauncher.launch(needed.toTypedArray())
            } else {
                startProbe()
            }
        }

        binding.btnDownloadJson.setOnClickListener {
            val output = lastOutput ?: return@setOnClickListener
            ReportExporter.saveToDownloads(
                this,
                "Nothing3a_CameraProbe",
                "json",
                "application/json",
                output.json
            ).onSuccess { path ->
                binding.tvExportHint.text = "Saved: $path (${output.json.length / 1024} KB)"
                toast("Saved $path")
            }.onFailure { err ->
                binding.tvExportHint.text = "Save failed: ${err.message}"
                toast("Save failed: ${err.message}")
            }
        }

        binding.btnDownloadTxt.setOnClickListener {
            val output = lastOutput ?: return@setOnClickListener
            ReportExporter.saveToDownloads(
                this,
                "Nothing3a_CameraProbe",
                "txt",
                "text/plain",
                output.txtSummary
            ).onSuccess { path ->
                binding.tvExportHint.text = "Saved: $path (${output.txtSummary.length / 1024} KB)"
                toast("Saved $path")
            }.onFailure { err ->
                binding.tvExportHint.text = "Save failed: ${err.message}"
                toast("Save failed: ${err.message}")
            }
        }

        binding.btnShare.setOnClickListener {
            val output = lastOutput ?: return@setOnClickListener
            try {
                ReportExporter.shareJson(this, output.json)
            } catch (t: Throwable) {
                toast("Share failed: ${t.message}")
            }
        }

        binding.btnCopy.setOnClickListener {
            val output = lastOutput ?: return@setOnClickListener
            ReportExporter.copyToClipboard(this, "TrueColor Probe Summary", output.txtSummary)
            toast("Summary copied to clipboard")
        }
    }

    private fun startProbe() {
        isRunning = true
        binding.btnRunProbe.isEnabled = false
        binding.btnRunProbe.text = "RUNNING PROBE..."
        binding.progressBar.visibility = View.VISIBLE
        binding.tvStatusBadge.text = "RUNNING"
        binding.tvStatusBadge.setTextColor(getColor(R.color.status_warn))
        setExportEnabled(false)
        binding.tvLog.text = ""

        val engine = CameraProbeEngine(applicationContext) { line ->
            runOnUiThread { appendLog(line) }
        }

        lifecycleScope.launch {
            try {
                val output = engine.runFullProbe()
                lastOutput = output
                binding.tvSummary.text = output.uiSummaryCard
                binding.tvStatusBadge.text = if (output.errorCount == 0) "DONE" else "WARN/ERR"
                binding.tvStatusBadge.setTextColor(
                    getColor(if (output.errorCount == 0) R.color.status_ok else R.color.status_warn)
                )
                binding.tvExportHint.text =
                    "Ready! JSON = ${output.json.length / 1024} KB · TXT = ${output.txtSummary.length / 1024} KB"
                setExportEnabled(true)
            } catch (t: Throwable) {
                appendLog("FATAL: ${t.stackTraceToString()}")
                binding.tvStatusBadge.text = "FAILED"
                binding.tvStatusBadge.setTextColor(getColor(R.color.status_fail))
                toast("Probe failed: ${t.message}")
            } finally {
                isRunning = false
                binding.btnRunProbe.isEnabled = true
                binding.btnRunProbe.text = "RE-RUN PROBE + LIVE TESTS"
                binding.progressBar.visibility = View.INVISIBLE
            }
        }
    }

    private fun appendLog(line: String) {
        val current = binding.tvLog.text
        if (current.isNullOrEmpty()) {
            binding.tvLog.text = line
        } else {
            binding.tvLog.append("\n$line")
        }
        binding.scrollLog.post {
            binding.scrollLog.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun setExportEnabled(enabled: Boolean) {
        binding.btnDownloadJson.isEnabled = enabled
        binding.btnDownloadTxt.isEnabled = enabled
        binding.btnShare.isEnabled = enabled
        binding.btnCopy.isEnabled = enabled
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
