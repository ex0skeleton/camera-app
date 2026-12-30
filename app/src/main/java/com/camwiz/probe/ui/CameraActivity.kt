package com.camwiz.probe.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.ScaleGestureDetector
import android.view.SurfaceHolder
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.camwiz.probe.ProbeActivity
import com.camwiz.probe.R
import com.camwiz.probe.camera.CamWizCameraController
import com.camwiz.probe.camera.CaptureMode
import com.camwiz.probe.camera.MediaSaver
import com.camwiz.probe.camera.ProcessingMode
import com.camwiz.probe.camera.VideoCodec
import com.camwiz.probe.databinding.ActivityCameraBinding
import com.camwiz.probe.databinding.DialogSettingsBinding
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CameraActivity : AppCompatActivity() {

    private lateinit var binding: ActivityCameraBinding
    private lateinit var controller: CamWizCameraController
    private var orientationListener: OrientationEventListener? = null
    private var scaleDetector: ScaleGestureDetector? = null
    private var currentZoom = 1.0f
    private var surfaceReady = false
    private var surfaceW = 1080
    private var surfaceH = 1920
    private var lastThumbUriString: String? = null

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val camOk = grants[Manifest.permission.CAMERA] == true || hasPerm(Manifest.permission.CAMERA)
        if (camOk) {
            binding.permOverlay.visibility = View.GONE
            maybeStartCamera()
        } else {
            binding.permOverlay.visibility = View.VISIBLE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCameraBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Edge-to-edge safe margins so controls never touch status bar / display cutout / gesture pill
        ViewCompat.setOnApplyWindowInsetsListener(binding.cameraRoot) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            binding.topBar.setPadding(
                dp(16) + bars.left,
                dp(12) + bars.top,
                dp(16) + bars.right,
                dp(12)
            )
            (binding.infoRow.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                lp.topMargin = bars.top + dp(68)
                binding.infoRow.layoutParams = lp
            }
            binding.bottomDeck.setPadding(
                dp(16) + bars.left,
                0,
                dp(16) + bars.right,
                dp(16) + bars.bottom
            )
            insets
        }

        controller = CamWizCameraController(
            context = applicationContext,
            hasAudioPermission = { hasPerm(Manifest.permission.RECORD_AUDIO) },
            onToast = { msg -> runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() } }
        )

        setupLensPills()
        setupControls()
        setupGestures()
        setupOrientation()
        setupSurface()
        observeState()

        if (!hasPerm(Manifest.permission.CAMERA)) {
            binding.permOverlay.visibility = View.VISIBLE
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }
    }

    override fun onResume() {
        super.onResume()
        orientationListener?.enable()
        if (hasPerm(Manifest.permission.CAMERA)) {
            binding.permOverlay.visibility = View.GONE
            maybeStartCamera()
        }
    }

    override fun onPause() {
        orientationListener?.disable()
        controller.stopAndRelease()
        super.onPause()
    }

    override fun onDestroy() {
        controller.destroy()
        super.onDestroy()
    }

    private fun setupSurface() {
        binding.viewfinder.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                surfaceW = binding.viewfinder.width.coerceAtLeast(1)
                surfaceH = binding.viewfinder.height.coerceAtLeast(1)
                if (hasPerm(Manifest.permission.CAMERA)) {
                    controller.start(holder.surface, surfaceW, surfaceH)
                }
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceW = width.coerceAtLeast(1)
                surfaceH = height.coerceAtLeast(1)
                controller.updatePreviewSize(surfaceW, surfaceH)
            }

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                controller.updatePreviewSurface(null, 1, 1)
            }
        })
    }

    private fun maybeStartCamera() {
        if (surfaceReady && binding.viewfinder.holder.surface.isValid) {
            controller.start(binding.viewfinder.holder.surface, surfaceW, surfaceH)
        }
    }

    private fun setupLensPills() {
        binding.lensRow.removeAllViews()
        for (lens in controller.catalog.rearLenses) {
            val tv = TextView(this).apply {
                text = lens.label
                tag = lens.label
                textSize = 11.5f
                typeface = android.graphics.Typeface.MONOSPACE
                setPadding(dp(14), dp(6), dp(14), dp(6))
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener { controller.selectLens(lens.label) }
            }
            binding.lensRow.addView(
                tv,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun setupControls() {
        binding.btnGrantPerms.setOnClickListener {
            permLauncher.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO))
        }

        binding.btnProcessing.setOnClickListener {
            controller.toggleProcessingMode()
        }

        binding.btnCenterPill.setOnClickListener {
            if (controller.state.value.mode == CaptureMode.PHOTO) {
                controller.cyclePhotoFormat()
            }
        }

        binding.tabPhoto.setOnClickListener { controller.setMode(CaptureMode.PHOTO) }
        binding.tabVideo.setOnClickListener { controller.setMode(CaptureMode.VIDEO) }

        binding.btnShutter.setOnClickListener {
            val s = controller.state.value
            if (s.mode == CaptureMode.PHOTO) {
                triggerShutterFlash()
            }
            controller.onShutterPressed()
        }

        binding.btnSwap.setOnClickListener {
            controller.swapRearFront()
        }

        binding.btnSettings.setOnClickListener {
            showSettingsSheet()
        }

        binding.ivThumb.setOnClickListener {
            val uri = controller.state.value.lastMediaUri ?: return@setOnClickListener
            val isVid = controller.state.value.lastMediaIsVideo
            runCatching {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, if (isVid) "video/*" else "image/*")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(intent)
            }.onFailure {
                Toast.makeText(this, "No gallery app found", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                currentZoom = (currentZoom * detector.scaleFactor).coerceIn(1.0f, 8.0f)
                controller.setZoom(currentZoom)
                return true
            }
        })

        binding.viewfinder.setOnTouchListener { v, event ->
            scaleDetector?.onTouchEvent(event)
            if (event.action == MotionEvent.ACTION_UP && scaleDetector?.isInProgress != true) {
                val nx = (event.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                val ny = (event.y / v.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                showFocusRing(event.x, event.y)
                controller.tapToFocus(nx, ny)
            }
            true
        }
    }

    private fun setupOrientation() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                val snapped = when (orientation) {
                    in 45..134 -> 270
                    in 135..224 -> 180
                    in 225..314 -> 90
                    else -> 0
                }
                controller.deviceOrientationDeg = snapped
            }
        }
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect { s ->
                    currentZoom = s.zoomRatio

                    // Processing mode pill (monochrome inversion)
                    val isClean = s.processingMode == ProcessingMode.CLEAN
                    binding.btnProcessing.text = s.processingMode.label
                    binding.btnProcessing.setBackgroundResource(if (isClean) R.drawable.bg_pill_white else R.drawable.bg_pill_dark)
                    binding.btnProcessing.setTextColor(if (isClean) Color.BLACK else Color.WHITE)

                    // Center pill: photo format or live recording timer
                    if (s.mode == CaptureMode.VIDEO && s.isRecording) {
                        val m = s.recordingElapsedSec / 60L
                        val sec = s.recordingElapsedSec % 60L
                        binding.btnCenterPill.text = "● %02d:%02d".format(m, sec)
                        binding.btnCenterPill.setBackgroundResource(R.drawable.bg_pill_white)
                        binding.btnCenterPill.setTextColor(Color.BLACK)
                    } else if (s.mode == CaptureMode.VIDEO) {
                        binding.btnCenterPill.text = "1080P · ${s.recordingConfig.codec.label}"
                        binding.btnCenterPill.setBackgroundResource(R.drawable.bg_pill_dark)
                        binding.btnCenterPill.setTextColor(Color.WHITE)
                    } else {
                        binding.btnCenterPill.text = s.photoFormat.label
                        binding.btnCenterPill.setBackgroundResource(R.drawable.bg_pill_dark)
                        binding.btnCenterPill.setTextColor(Color.WHITE)
                    }

                    // Mode tabs
                    val isVideo = s.mode == CaptureMode.VIDEO
                    binding.tabPhoto.setTextColor(if (!isVideo) Color.WHITE else Color.parseColor("#8A8A8A"))
                    binding.tabVideo.setTextColor(if (isVideo) Color.WHITE else Color.parseColor("#8A8A8A"))
                    binding.tabPhoto.isEnabled = !s.isRecording
                    binding.tabVideo.isEnabled = !s.isRecording

                    // Shutter icon (circle idle vs rounded square while recording)
                    binding.shutterInner.setBackgroundResource(
                        if (s.isRecording) R.drawable.bg_shutter_recording else R.drawable.bg_shutter_idle
                    )
                    val innerSize = dp(if (s.isRecording) 30 else 58)
                    binding.shutterInner.layoutParams = binding.shutterInner.layoutParams.apply {
                        width = innerSize
                        height = innerSize
                    }

                    // Lens pills highlight
                    for (i in 0 until binding.lensRow.childCount) {
                        val tv = binding.lensRow.getChildAt(i) as? TextView ?: continue
                        val active = tv.tag == s.activeLensLabel
                        tv.setBackgroundResource(if (active) R.drawable.bg_pill_white else android.R.color.transparent)
                        tv.setTextColor(if (active) Color.BLACK else Color.WHITE)
                    }

                    // Swap mode & zoom badges
                    if (s.swapModeBadge.isNotEmpty()) {
                        binding.tvSwapBadge.visibility = View.VISIBLE
                        binding.tvSwapBadge.text = s.swapModeBadge
                    } else {
                        binding.tvSwapBadge.visibility = View.GONE
                    }
                    if (s.zoomRatio > 1.04f) {
                        binding.tvZoomBadge.visibility = View.VISIBLE
                        binding.tvZoomBadge.text = "%.1fx".format(s.zoomRatio)
                    } else {
                        binding.tvZoomBadge.visibility = View.GONE
                    }

                    // Status line
                    if (s.statusText.isNotEmpty() && !s.isRecording) {
                        binding.tvStatusLine.visibility = View.VISIBLE
                        binding.tvStatusLine.text = s.statusText
                    } else {
                        binding.tvStatusLine.visibility = View.INVISIBLE
                    }

                    // Disable settings during recording
                    binding.btnSettings.alpha = if (s.isRecording) 0.4f else 1.0f
                    binding.btnSettings.isEnabled = !s.isRecording

                    // Load latest thumbnail
                    val uriStr = s.lastMediaUri?.toString()
                    if (s.lastMediaUri != null && uriStr != lastThumbUriString) {
                        lastThumbUriString = uriStr
                        val bmp = withContext(Dispatchers.IO) {
                            MediaSaver.loadThumbnail(applicationContext, s.lastMediaUri, s.lastMediaIsVideo)
                        }
                        if (bmp != null) binding.ivThumb.setImageBitmap(bmp)
                    }
                }
            }
        }
    }

    private fun showSettingsSheet() {
        val dialog = BottomSheetDialog(this)
        val sheet = DialogSettingsBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)

        var cfg = controller.state.value.recordingConfig

        fun styleToggle(btn: MaterialButton, selected: Boolean) {
            btn.setBackgroundColor(if (selected) Color.WHITE else Color.TRANSPARENT)
            btn.setTextColor(if (selected) Color.BLACK else Color.WHITE)
            btn.strokeColor = android.content.res.ColorStateList.valueOf(
                if (selected) Color.WHITE else Color.parseColor("#4DFFFFFF")
            )
        }

        fun refresh() {
            styleToggle(sheet.optHevc, cfg.codec == VideoCodec.HEVC)
            styleToggle(sheet.optAvc, cfg.codec == VideoCodec.AVC)
            styleToggle(sheet.optBr20, cfg.bitrateMbps == 20)
            styleToggle(sheet.optBr30, cfg.bitrateMbps == 30)
            styleToggle(sheet.optBr50, cfg.bitrateMbps == 50)
            sheet.swUnprocessedAudio.isChecked = cfg.useUnprocessedAudio
            sheet.swMirrorFront.isChecked = cfg.mirrorFrontVideo
            val bp = controller.compositor.blackPoint
            styleToggle(sheet.optBpOff, bp <= 0.001f)
            styleToggle(sheet.optBpLow, bp in 0.005f..0.02f)
            styleToggle(sheet.optBpHigh, bp > 0.02f)
        }
        refresh()

        sheet.optHevc.setOnClickListener { cfg = cfg.copy(codec = VideoCodec.HEVC); controller.updateRecordingConfig(cfg); refresh() }
        sheet.optAvc.setOnClickListener { cfg = cfg.copy(codec = VideoCodec.AVC); controller.updateRecordingConfig(cfg); refresh() }
        sheet.optBr20.setOnClickListener { cfg = cfg.copy(bitrateMbps = 20); controller.updateRecordingConfig(cfg); refresh() }
        sheet.optBr30.setOnClickListener { cfg = cfg.copy(bitrateMbps = 30); controller.updateRecordingConfig(cfg); refresh() }
        sheet.optBr50.setOnClickListener { cfg = cfg.copy(bitrateMbps = 50); controller.updateRecordingConfig(cfg); refresh() }
        sheet.swUnprocessedAudio.setOnCheckedChangeListener { _, checked ->
            cfg = cfg.copy(useUnprocessedAudio = checked); controller.updateRecordingConfig(cfg)
        }
        sheet.swMirrorFront.setOnCheckedChangeListener { _, checked ->
            cfg = cfg.copy(mirrorFrontVideo = checked); controller.updateRecordingConfig(cfg)
        }
        sheet.optBpOff.setOnClickListener { controller.compositor.blackPoint = 0f; refresh() }
        sheet.optBpLow.setOnClickListener { controller.compositor.blackPoint = 0.014f; refresh() }
        sheet.optBpHigh.setOnClickListener { controller.compositor.blackPoint = 0.030f; refresh() }

        sheet.btnOpenProbe.setOnClickListener {
            dialog.dismiss()
            startActivity(Intent(this, ProbeActivity::class.java))
        }

        dialog.show()
    }

    private fun triggerShutterFlash() {
        binding.shutterFlash.alpha = 0.55f
        binding.shutterFlash.animate().alpha(0f).setDuration(160L).start()
    }

    private fun showFocusRing(x: Float, y: Float) {
        val half = dp(32)
        binding.focusRing.x = x - half
        binding.focusRing.y = y - half
        binding.focusRing.scaleX = 1.25f
        binding.focusRing.scaleY = 1.25f
        binding.focusRing.alpha = 1f
        binding.focusRing.visibility = View.VISIBLE
        binding.focusRing.animate()
            .scaleX(1f).scaleY(1f)
            .setDuration(150L)
            .withEndAction {
                binding.focusRing.animate().alpha(0f).setStartDelay(800L).setDuration(300L)
                    .withEndAction { binding.focusRing.visibility = View.GONE }
                    .start()
            }
            .start()
    }

    private fun hasPerm(p: String): Boolean =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
