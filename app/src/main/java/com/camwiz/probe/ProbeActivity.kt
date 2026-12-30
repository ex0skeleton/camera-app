package com.camwiz.probe

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import com.camwiz.probe.databinding.ActivityMainBinding
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ProbeActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var lastOutput: ProbeOutput? = null
    private var isRunning = false
    private val liveLogLines = mutableListOf<String>()
    private var userScrolledUp = false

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

        // Edge-to-edge safe insets so header never overlaps status bar on Android 15/16/17
        val baseLeft = binding.rootContainer.paddingLeft
        val baseTop = binding.rootContainer.paddingTop
        val baseRight = binding.rootContainer.paddingRight
        val baseBottom = binding.rootContainer.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { view, windowInsets ->
            val bars = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                baseLeft + bars.left,
                baseTop + bars.top,
                baseRight + bars.right,
                baseBottom + bars.bottom
            )
            windowInsets
        }

        // Track whether user scrolled up so auto-scroll never fights manual reading/selection
        binding.scrollLog.setOnScrollChangeListener { v, _, scrollY, _, oldScrollY ->
            val child = binding.scrollLog.getChildAt(0)
            val atBottom = child == null || (scrollY + v.height >= child.height - 60)
            if (scrollY < oldScrollY && !atBottom) {
                userScrolledUp = true
            } else if (atBottom) {
                userScrolledUp = false
            }
        }

        // Avoid scroll stealing focus weirdly; keep selection smooth
        binding.tvLog.setTextIsSelectable(true)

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
            val output = ensureExportableOutput()
            ReportExporter.saveToDownloads(
                this,
                "CamWiz_CameraProbe",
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
            val output = ensureExportableOutput()
            ReportExporter.saveToDownloads(
                this,
                "CamWiz_CameraProbe",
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
            val output = ensureExportableOutput()
            try {
                ReportExporter.shareJson(this, output.json)
            } catch (t: Throwable) {
                toast("Share failed: ${t.message}")
            }
        }

        binding.btnCopy.setOnClickListener {
            val output = ensureExportableOutput()
            ReportExporter.copyToClipboard(this, "CamWiz Probe Report", output.txtSummary)
            toast("Report copied to clipboard")
        }

        binding.btnCopyLogQuick.setOnClickListener {
            val text = binding.tvLog.text?.toString().orEmpty()
            if (text.isBlank()) {
                toast("Log is empty")
            } else {
                ReportExporter.copyToClipboard(this, "CamWiz Console Log", text)
                toast("Console log copied")
            }
        }

        binding.btnScrollBottom.setOnClickListener {
            userScrolledUp = false
            scrollToBottom()
        }
    }

    private fun startProbe() {
        isRunning = true
        userScrolledUp = false
        liveLogLines.clear()
        lastOutput = null
        binding.btnRunProbe.isEnabled = false
        binding.btnRunProbe.text = "RUNNING PROBE..."
        binding.progressBar.visibility = View.VISIBLE
        binding.tvStatusBadge.text = "RUNNING"
        binding.tvStatusBadge.setTextColor(getColor(R.color.status_warn))
        setExportEnabled(false)
        binding.tvLog.text = ""

        val engine = CamWizProbeEngine(applicationContext) { line ->
            runOnUiThread { appendLog(line) }
        }

        lifecycleScope.launch {
            try {
                val output = engine.runFullProbe()
                lastOutput = output
                binding.tvSummary.text = output.uiSummaryCard
                binding.tvStatusBadge.text = if (output.errorCount == 0) "DONE" else "DONE (WARN)"
                binding.tvStatusBadge.setTextColor(
                    getColor(if (output.errorCount == 0) R.color.status_ok else R.color.status_warn)
                )
                binding.tvExportHint.text =
                    "Ready! JSON = ${output.json.length / 1024} KB · TXT = ${output.txtSummary.length / 1024} KB"
                setExportEnabled(true)
            } catch (t: Throwable) {
                val trace = t.stackTraceToString()
                appendLog("FATAL: $trace")
                lastOutput = buildFallbackOutput(t, trace)
                binding.tvSummary.text = "Probe hit an unexpected error (${t.javaClass.simpleName}).\nYou can still SAVE / SHARE / COPY the debug log!"
                binding.tvStatusBadge.text = "ERROR"
                binding.tvStatusBadge.setTextColor(getColor(R.color.status_fail))
                binding.tvExportHint.text = "Partial error report ready — tap SAVE JSON or SHARE JSON."
                setExportEnabled(true)
                toast("Error captured — export log enabled")
            } finally {
                isRunning = false
                binding.btnRunProbe.isEnabled = true
                binding.btnRunProbe.text = "RE-RUN PROBE + LIVE TESTS"
                binding.progressBar.visibility = View.INVISIBLE
            }
        }
    }

    private fun ensureExportableOutput(): ProbeOutput {
        return lastOutput ?: buildFallbackOutput(null, null)
    }

    private fun buildFallbackOutput(err: Throwable?, stackTrace: String?): ProbeOutput {
        val ts = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date())
        val json = JSONObject().apply {
            put("appName", "CamWiz")
            put("appVersion", BuildConfig.VERSION_NAME)
            put("timestampIso", ts)
            put("partialFailure", true)
            put("device", JSONObject().apply {
                put("manufacturer", Build.MANUFACTURER)
                put("model", Build.MODEL)
                put("device", Build.DEVICE)
                put("androidRelease", Build.VERSION.RELEASE)
                put("sdkInt", Build.VERSION.SDK_INT)
            })
            if (err != null) put("fatalError", "${err.javaClass.name}: ${err.message}")
            if (stackTrace != null) put("stackTrace", stackTrace)
            put("runtimeLog", JSONArray(liveLogLines))
        }.toString(2)

        val txt = buildString {
            appendLine("=== CAMWIZ PROBE FALLBACK DEBUG LOG ===")
            appendLine("Timestamp: $ts")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}) Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            if (stackTrace != null) {
                appendLine()
                appendLine("--- FATAL ERROR ---")
                appendLine(stackTrace)
            }
            appendLine()
            appendLine("--- CONSOLE LOG ---")
            liveLogLines.forEach { appendLine(it) }
        }

        return ProbeOutput(
            json = json,
            txtSummary = txt,
            uiSummaryCard = "Fallback debug report ready.",
            passedCount = 0,
            warningCount = 0,
            errorCount = if (err != null) 1 else 0
        )
    }

    private fun appendLog(line: String) {
        liveLogLines.add(line)
        val current = binding.tvLog.text
        if (current.isNullOrEmpty()) {
            binding.tvLog.text = line
        } else {
            binding.tvLog.append("\n$line")
        }
        // Only auto-scroll while running AND user hasn't scrolled up to read/select
        if (isRunning && !userScrolledUp) {
            scrollToBottom()
        }
    }

    private fun scrollToBottom() {
        binding.scrollLog.post {
            val child = binding.scrollLog.getChildAt(0) ?: return@post
            val targetY = (child.height - binding.scrollLog.height).coerceAtLeast(0)
            binding.scrollLog.scrollTo(0, targetY)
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
