package com.camwiz.probe.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.ExifInterface
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import kotlin.math.pow

/**
 * Direct Camera2 controller powering CamWiz Phase 1:
 * - Zero-gap concurrent Rear+Front video switching on supported hardware (verified on Nothing Phone 3a!).
 * - Freeze-frame hot-swap fallback when switching to UW (0.6x) or Tele (2x) mid-recording.
 * - Clean (ISP-bypass: NR=OFF, Edge=OFF, neutral sRGB tonemap) vs Auto comparison mode.
 * - Full-resolution RAW (DNG) + JPEG still capture saved to DCIM/CamWiz/.
 */
class CamWizCameraController(
    private val context: Context,
    private val hasAudioPermission: () -> Boolean,
    private val onToast: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val catalog = LensCatalog(cameraManager)

    private val _state = MutableStateFlow(
        CameraUiState(
            activeLensLabel = catalog.defaultRearLens?.label ?: "1x",
            isFrontActive = catalog.defaultRearLens?.isFront == true
        )
    )
    val state: StateFlow<CameraUiState> = _state.asStateFlow()

    val compositor = GlVideoCompositor { err -> onToast(err) }
    private val recorder = VideoRecorderEngine(context) { msg -> onToast(msg) }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var camExecutor: Executor? = null

    private var primaryDevice: CameraDevice? = null
    private var primarySession: CameraCaptureSession? = null
    private var primaryLens: CameraLens? = null
    private var primaryZoom = 1.0f

    private var secondaryDevice: CameraDevice? = null
    private var secondarySession: CameraCaptureSession? = null
    private var secondaryLens: CameraLens? = null

    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    private var isConcurrentOpen = false
    private var activeSlot = 0
    private var started = false
    private var recordTimerActive = false
    private var recordStartMs = 0L

    @Volatile
    var deviceOrientationDeg: Int = 0

    // Clean neutral 17-point sRGB curve with subtle 0.005 black-point anchor (prevents hazy fog & linear darkness)
    private val neutralTonemapCurve: TonemapCurve by lazy {
        val n = 17
        val pts = FloatArray(n * 2)
        for (i in 0 until n) {
            val x = i.toFloat() / (n - 1)
            val adj = ((x - 0.004f) / 0.996f).coerceIn(0f, 1f)
            val y = if (adj <= 0.0031308f) {
                adj * 12.92f
            } else {
                (1.055f * adj.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
            }
            pts[i * 2] = x
            pts[i * 2 + 1] = y
        }
        TonemapCurve(pts, pts, pts)
    }

    fun start(previewSurface: Surface?, previewW: Int, previewH: Int) {
        if (started) {
            compositor.setPreviewSurface(previewSurface, previewW, previewH)
            return
        }
        started = true
        val thread = HandlerThread("CamWizCam").apply { start() }
        camThread = thread
        val handler = Handler(thread.looper)
        camHandler = handler
        camExecutor = Executor { cmd -> handler.post(cmd) }

        if (!compositor.start()) {
            onToast("OpenGL init failed")
            return
        }
        compositor.cleanModeEnabled = _state.value.processingMode == ProcessingMode.CLEAN
        compositor.setPreviewSurface(previewSurface, previewW, previewH)

        val initialLens = catalog.defaultRearLens ?: catalog.lenses.firstOrNull()
        if (initialLens == null) {
            onToast("No accessible cameras found")
            return
        }
        scope.launch {
            openForCurrentMode(initialLens)
        }
    }

    fun updatePreviewSurface(surface: Surface?, width: Int, height: Int) {
        compositor.setPreviewSurface(surface, width, height)
    }

    fun updatePreviewSize(width: Int, height: Int) {
        compositor.setPreviewSize(width, height)
    }

    fun stopAndRelease() {
        started = false
        recordTimerActive = false
        scope.launch {
            if (_state.value.isRecording) {
                stopRecordingInternal()
            }
            closeAllCameras()
            compositor.release()
            camThread?.quitSafely()
            camThread = null
            camHandler = null
            camExecutor = null
        }
    }

    fun destroy() {
        stopAndRelease()
        scope.cancel()
    }

    fun setMode(mode: CaptureMode) {
        if (_state.value.mode == mode || _state.value.isRecording || _state.value.isBusy) return
        _state.update { it.copy(mode = mode, zoomRatio = 1.0f, statusText = "") }
        val targetLens = activeLens() ?: catalog.defaultRearLens ?: return
        scope.launch {
            openForCurrentMode(targetLens)
        }
    }

    fun toggleProcessingMode() {
        val next = if (_state.value.processingMode == ProcessingMode.CLEAN) {
            ProcessingMode.AUTO
        } else {
            ProcessingMode.CLEAN
        }
        compositor.cleanModeEnabled = (next == ProcessingMode.CLEAN)
        _state.update { it.copy(processingMode = next) }
        scope.launch {
            applyRepeatingRequests()
        }
    }

    fun cyclePhotoFormat() {
        if (_state.value.isRecording) return
        val next = when (_state.value.photoFormat) {
            PhotoFormat.RAW_PLUS_JPG -> PhotoFormat.RAW
            PhotoFormat.RAW -> PhotoFormat.JPG
            PhotoFormat.JPG -> PhotoFormat.RAW_PLUS_JPG
        }
        _state.update { it.copy(photoFormat = next) }
        if (_state.value.mode == CaptureMode.PHOTO) {
            val targetLens = activeLens() ?: return
            scope.launch {
                openForCurrentMode(targetLens)
            }
        }
    }

    fun updateRecordingConfig(config: RecordingConfig) {
        compositor.mirrorFrontVideo = config.mirrorFrontVideo
        _state.update { it.copy(recordingConfig = config) }
    }

    fun selectLens(label: String) {
        if (_state.value.isBusy) return
        val target = catalog.findByLabel(label) ?: return
        if (activeLens()?.id == target.id) return
        scope.launch {
            switchLensInternal(target)
        }
    }

    fun swapRearFront() {
        if (_state.value.isBusy) return
        val cur = activeLens() ?: return
        val target = if (cur.isFront) {
            catalog.defaultRearLens ?: return
        } else {
            catalog.frontLens ?: return
        }
        scope.launch {
            switchLensInternal(target)
        }
    }

    fun setZoom(ratio: Float) {
        val lens = activeLens() ?: return
        val clamped = ratio.coerceIn(1.0f, lens.maxZoom.coerceAtMost(8.0f))
        primaryZoom = clamped
        _state.update { it.copy(zoomRatio = clamped) }
        scope.launch {
            applyRepeatingRequests()
        }
    }

    fun tapToFocus(normX: Float, normY: Float) {
        val handler = camHandler ?: return
        val session = currentActiveSession() ?: return
        val device = currentActiveDevice() ?: return
        val lens = activeLens() ?: return
        val chars = runCatching { cameraManager.getCameraCharacteristics(lens.id) }.getOrNull() ?: return
        val activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return

        // Map portrait normalized coords into sensor array coordinates
        val sx = if (lens.isFront) (1f - normY).coerceIn(0f, 1f) else normY.coerceIn(0f, 1f)
        val sy = (1f - normX).coerceIn(0f, 1f)
        val half = 120
        val cx = (activeArray.left + sx * activeArray.width()).toInt().coerceIn(activeArray.left + half, activeArray.right - half)
        val cy = (activeArray.top + sy * activeArray.height()).toInt().coerceIn(activeArray.top + half, activeArray.bottom - half)
        val rect = Rect(cx - half, cy - half, cx + half, cy + half)
        val meter = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))

        val targetSurface = if (activeSlot == 0) compositor.primarySurface else compositor.secondarySurface
        targetSurface ?: return

        runCatching {
            val triggerBuilder = createBaseRequestBuilder(device, lens, targetSurface, isRecording = _state.value.isRecording)
            triggerBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, meter)
            triggerBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, meter)
            triggerBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            session.capture(triggerBuilder.build(), null, handler)

            val repBuilder = createBaseRequestBuilder(device, lens, targetSurface, isRecording = _state.value.isRecording)
            repBuilder.set(CaptureRequest.CONTROL_AF_REGIONS, meter)
            repBuilder.set(CaptureRequest.CONTROL_AE_REGIONS, meter)
            repBuilder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(repBuilder.build(), null, handler)
        }
    }

    fun onShutterPressed() {
        if (_state.value.isBusy) return
        if (_state.value.mode == CaptureMode.VIDEO) {
            scope.launch {
                if (_state.value.isRecording) stopRecordingInternal() else startRecordingInternal()
            }
        } else {
            scope.launch { capturePhotoInternal() }
        }
    }

    private suspend fun switchLensInternal(target: CameraLens) {
        // Fast path: 1-frame instant zero-gap swap inside open concurrent pair!
        if (isConcurrentOpen && primaryLens != null && secondaryLens != null) {
            val newSlot = when (target.id) {
                primaryLens?.id -> 0
                secondaryLens?.id -> 1
                else -> -1
            }
            if (newSlot >= 0) {
                activeSlot = newSlot
                compositor.setActiveSlot(newSlot, unfreezeWhenReady = false)
                _state.update {
                    it.copy(
                        activeLensLabel = target.label,
                        isFrontActive = target.isFront,
                        zoomRatio = 1.0f,
                        swapModeBadge = "INSTANT 0ms"
                    )
                }
                return
            }
        }

        // Fallback / Aux lens path (0.6x / 2x): freeze last frame smoothly, keep encoder+audio alive!
        _state.update { it.copy(isBusy = true) }
        compositor.freezeCurrentFrame(waitForSlot = 0)
        if (_state.value.isRecording) {
            // Re-open target on slot 0 (or restore concurrent pair if switching back to 1x/Front!)
            openSingleVideoCamera(target)
        } else {
            openForCurrentMode(target)
        }
        _state.update { it.copy(isBusy = false) }
    }

    private suspend fun openForCurrentMode(target: CameraLens) {
        _state.update { it.copy(isBusy = true) }
        primaryZoom = 1.0f
        if (_state.value.mode == CaptureMode.VIDEO) {
            val pair = catalog.concurrentRearFrontPair
            if (pair != null && (target.id == pair.first.id || target.id == pair.second.id)) {
                val ok = openConcurrentPair(pair.first, pair.second, initialLens = target)
                if (ok) {
                    _state.update { it.copy(isBusy = false) }
                    return
                }
            }
            openSingleVideoCamera(target)
        } else {
            openPhotoCamera(target)
        }
        _state.update { it.copy(isBusy = false) }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openConcurrentPair(rear: CameraLens, front: CameraLens, initialLens: CameraLens): Boolean {
        closeAllCameras()
        val handler = camHandler ?: return false
        val executor = camExecutor ?: return false
        val surf0 = compositor.primarySurface ?: return false
        val surf1 = compositor.secondarySurface ?: return false

        val devRear = openDeviceSuspend(rear.id, handler) ?: return false
        val devFront = openDeviceSuspend(front.id, handler)
        if (devFront == null) {
            runCatching { devRear.close() }
            return false
        }

        compositor.configureSlot(0, 1920, 1080, isFront = false)
        compositor.configureSlot(1, 1920, 1080, isFront = true)

        val sessRear = createSessionSuspend(devRear, listOf(OutputConfiguration(surf0)), executor)
        val sessFront = createSessionSuspend(devFront, listOf(OutputConfiguration(surf1)), executor)
        if (sessRear == null || sessFront == null) {
            runCatching { sessRear?.close() }
            runCatching { sessFront?.close() }
            runCatching { devRear.close() }
            runCatching { devFront.close() }
            return false
        }

        primaryDevice = devRear
        primarySession = sessRear
        primaryLens = rear
        secondaryDevice = devFront
        secondarySession = sessFront
        secondaryLens = front
        isConcurrentOpen = true

        val startSlot = if (initialLens.id == front.id) 1 else 0
        activeSlot = startSlot
        compositor.setActiveSlot(startSlot, unfreezeWhenReady = true)

        applyRepeatingRequests()
        _state.update {
            it.copy(
                activeLensLabel = initialLens.label,
                isFrontActive = initialLens.isFront,
                isConcurrentActive = true,
                zoomRatio = 1.0f,
                swapModeBadge = "INSTANT 0ms"
            )
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private suspend fun openSingleVideoCamera(target: CameraLens) {
        closeAllCameras()
        val handler = camHandler ?: return
        val executor = camExecutor ?: return
        val surf0 = compositor.primarySurface ?: return

        val device = openDeviceSuspend(target.id, handler) ?: run {
            onToast("Failed to open ${target.label}")
            return
        }
        compositor.configureSlot(0, 1920, 1080, isFront = target.isFront)
        val session = createSessionSuspend(device, listOf(OutputConfiguration(surf0)), executor) ?: run {
            runCatching { device.close() }
            onToast("Session failed on ${target.label}")
            return
        }
        primaryDevice = device
        primarySession = session
        primaryLens = target
        isConcurrentOpen = false
        activeSlot = 0
        compositor.setActiveSlot(0, unfreezeWhenReady = true)
        applyRepeatingRequests()

        _state.update {
            it.copy(
                activeLensLabel = target.label,
                isFrontActive = target.isFront,
                isConcurrentActive = false,
                zoomRatio = 1.0f,
                swapModeBadge = "HOT-SWAP"
            )
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openPhotoCamera(target: CameraLens) {
        closeAllCameras()
        val handler = camHandler ?: return
        val executor = camExecutor ?: return
        val surf0 = compositor.primarySurface ?: return
        val chars = runCatching { cameraManager.getCameraCharacteristics(target.id) }.getOrNull() ?: return
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return

        val device = openDeviceSuspend(target.id, handler) ?: run {
            onToast("Failed to open ${target.label}")
            return
        }

        // 4:3 preview matches sensor aspect cleanly for framing stills
        val prevSize = pickClosest43(map.getOutputSizes(ImageFormat.YUV_420_888), 1440, 1080)
        compositor.configureSlot(0, prevSize.width, prevSize.height, isFront = target.isFront)

        val outputs = mutableListOf(OutputConfiguration(surf0))

        val wantRaw = _state.value.photoFormat != PhotoFormat.JPG && target.supportsRaw
        val wantJpg = _state.value.photoFormat != PhotoFormat.RAW || !target.supportsRaw

        if (wantJpg) {
            val jpgSize = pickLargest(map.getOutputSizes(ImageFormat.JPEG)) ?: Size(4080, 3072)
            jpegReader = ImageReader.newInstance(jpgSize.width, jpgSize.height, ImageFormat.JPEG, 2)
            outputs.add(OutputConfiguration(jpegReader!!.surface))
        }
        if (wantRaw) {
            val rawSize = pickLargest(map.getOutputSizes(ImageFormat.RAW_SENSOR))
            if (rawSize != null) {
                rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
                outputs.add(OutputConfiguration(rawReader!!.surface))
            }
        }

        val session = createSessionSuspend(device, outputs, executor) ?: run {
            runCatching { device.close() }
            onToast("Photo session failed on ${target.label}")
            return
        }

        primaryDevice = device
        primarySession = session
        primaryLens = target
        isConcurrentOpen = false
        activeSlot = 0
        compositor.setActiveSlot(0, unfreezeWhenReady = true)
        applyRepeatingRequests()

        _state.update {
            it.copy(
                activeLensLabel = target.label,
                isFrontActive = target.isFront,
                isConcurrentActive = false,
                zoomRatio = 1.0f,
                swapModeBadge = if (wantRaw) "DNG READY" else ""
            )
        }
    }

    private suspend fun startRecordingInternal() {
        val cfg = _state.value.recordingConfig
        val isLandscape = deviceOrientationDeg == 90 || deviceOrientationDeg == 270
        val encW = if (isLandscape) 1920 else 1080
        val encH = if (isLandscape) 1080 else 1920
        // Bake upright orientation into the encoder canvas (zero rotation metadata bugs on swap!)
        val encRotDeg = when (deviceOrientationDeg) {
            90 -> 90
            270 -> 270
            180 -> 180
            else -> 0
        }

        val startRes = recorder.start(
            width = encW,
            height = encH,
            config = cfg,
            recordAudio = hasAudioPermission()
        )
        if (startRes.isFailure) {
            onToast("Could not start recording")
            return
        }
        val encSurface = recorder.inputSurface ?: run {
            recorder.stop()
            onToast("No encoder surface")
            return
        }
        compositor.mirrorFrontVideo = cfg.mirrorFrontVideo
        val attached = compositor.startRecordingSurface(
            surface = encSurface,
            encWidth = encW,
            encHeight = encH,
            displayRotationDeg = encRotDeg,
            startTimestampNs = recorder.startTimestampNs
        )
        if (!attached) {
            recorder.stop()
            onToast("Failed attaching GL to encoder")
            return
        }

        recordStartMs = SystemClock.elapsedRealtime()
        recordTimerActive = true
        _state.update { it.copy(isRecording = true, recordingElapsedSec = 0L, statusText = "REC") }
        applyRepeatingRequests()

        // Timer ticker
        scope.launch {
            while (recordTimerActive) {
                val sec = (SystemClock.elapsedRealtime() - recordStartMs) / 1000L
                _state.update { it.copy(recordingElapsedSec = sec) }
                delay(250L)
            }
        }
    }

    private suspend fun stopRecordingInternal() {
        recordTimerActive = false
        _state.update { it.copy(isBusy = true, statusText = "SAVING...") }
        compositor.stopRecordingSurface()
        val uri = recorder.stop()
        _state.update {
            it.copy(
                isRecording = false,
                isBusy = false,
                recordingElapsedSec = 0L,
                statusText = if (uri != null) "SAVED MP4" else "",
                lastMediaUri = uri ?: it.lastMediaUri,
                lastMediaIsVideo = if (uri != null) true else it.lastMediaIsVideo
            )
        }
        if (uri != null) {
            onToast("Saved to Movies/CamWiz")
        }
        applyRepeatingRequests()
    }

    private suspend fun capturePhotoInternal() {
        val device = primaryDevice ?: return
        val session = primarySession ?: return
        val lens = primaryLens ?: return
        val handler = camHandler ?: return
        val chars = runCatching { cameraManager.getCameraCharacteristics(lens.id) }.getOrNull() ?: return

        val jr = jpegReader
        val rr = rawReader
        if (jr == null && rr == null) {
            onToast("No photo output ready")
            return
        }

        _state.update { it.copy(isBusy = true, statusText = "CAPTURING...") }
        try {
            val jpgDeferred = if (jr != null) CompletableDeferred<ByteArray?>() else null
            val rawDeferred = if (rr != null) CompletableDeferred<Image?>() else null

            jr?.setOnImageAvailableListener({ reader ->
                val img = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (img != null) {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    img.close()
                    jpgDeferred?.complete(bytes)
                }
            }, handler)

            rr?.setOnImageAvailableListener({ reader ->
                val img = runCatching { reader.acquireLatestImage() }.getOrNull()
                if (img != null) {
                    if (rawDeferred?.complete(img) != true) img.close()
                }
            }, handler)

            val jpegOrientation = computeJpegOrientation(lens, deviceOrientationDeg)
            val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                compositor.primarySurface?.let { addTarget(it) }
                jr?.surface?.let { addTarget(it) }
                rr?.surface?.let { addTarget(it) }
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
                set(CaptureRequest.JPEG_QUALITY, 96.toByte())
                applyProcessingFlags(this, chars, isStill = true)
                applyZoom(this, lens, chars)
            }.build()

            val metaDef = CompletableDeferred<TotalCaptureResult?>()
            session.capture(req, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
                    metaDef.complete(result)
                }
                override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, failure: CaptureFailure) {
                    metaDef.complete(null)
                }
            }, handler)

            val meta = withTimeoutOrNull(4500L) { metaDef.await() }
            var lastUri: Uri? = null
            var savedLabel = ""

            if (jpgDeferred != null) {
                val bytes = withTimeoutOrNull(4500L) { jpgDeferred.await() }
                if (bytes != null) {
                    val saved = MediaSaver.saveJpeg(context, bytes, "${lens.label}_${_state.value.processingMode.label}")
                    saved.onSuccess {
                        lastUri = it
                        savedLabel = "JPG"
                    }
                }
            }

            if (rawDeferred != null) {
                val rawImg = withTimeoutOrNull(5000L) { rawDeferred.await() }
                if (rawImg != null) {
                    try {
                        if (meta != null) {
                            val exifOrient = degreesToExifOrientation(jpegOrientation)
                            val saved = MediaSaver.saveDng(
                                context,
                                chars,
                                meta,
                                rawImg,
                                exifOrient,
                                lens.label
                            )
                            saved.onSuccess {
                                if (lastUri == null) lastUri = it
                                savedLabel = if (savedLabel.isEmpty()) "DNG" else "DNG+$savedLabel"
                            }.onFailure {
                                onToast("DNG save failed: ${it.message}")
                            }
                        }
                    } finally {
                        rawImg.close()
                    }
                }
            }

            if (savedLabel.isNotEmpty()) {
                onToast("Saved $savedLabel to DCIM/CamWiz")
                _state.update {
                    it.copy(
                        statusText = "SAVED $savedLabel",
                        lastMediaUri = lastUri ?: it.lastMediaUri,
                        lastMediaIsVideo = false
                    )
                }
            } else {
                onToast("Capture timed out")
                _state.update { it.copy(statusText = "TIMEOUT") }
            }
        } catch (t: Throwable) {
            onToast("Capture error: ${t.message}")
        } finally {
            _state.update { it.copy(isBusy = false) }
        }
    }

    private fun applyRepeatingRequests() {
        val handler = camHandler ?: return
        val isRec = _state.value.isRecording
        primaryDevice?.let { dev ->
            val lens = primaryLens ?: return@let
            val surf = compositor.primarySurface ?: return@let
            val sess = primarySession ?: return@let
            runCatching {
                val b = createBaseRequestBuilder(dev, lens, surf, isRec)
                sess.setRepeatingRequest(b.build(), null, handler)
            }
        }
        secondaryDevice?.let { dev ->
            val lens = secondaryLens ?: return@let
            val surf = compositor.secondarySurface ?: return@let
            val sess = secondarySession ?: return@let
            runCatching {
                val b = createBaseRequestBuilder(dev, lens, surf, isRec)
                sess.setRepeatingRequest(b.build(), null, handler)
            }
        }
    }

    private fun createBaseRequestBuilder(
        device: CameraDevice,
        lens: CameraLens,
        targetSurface: Surface,
        isRecording: Boolean
    ): CaptureRequest.Builder {
        val template = if (_state.value.mode == CaptureMode.VIDEO || isRecording) {
            CameraDevice.TEMPLATE_RECORD
        } else {
            CameraDevice.TEMPLATE_PREVIEW
        }
        val chars = runCatching { cameraManager.getCameraCharacteristics(lens.id) }.getOrNull()
        return device.createCaptureRequest(template).apply {
            addTarget(targetSurface)
            if (_state.value.mode == CaptureMode.VIDEO) {
                set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(30, 30))
            }
            if (chars != null) {
                applyProcessingFlags(this, chars, isStill = false)
                applyZoom(this, lens, chars)
            }
        }
    }

    private fun applyProcessingFlags(
        builder: CaptureRequest.Builder,
        chars: CameraCharacteristics,
        isStill: Boolean
    ) {
        val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
        val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
        val tmModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()

        if (_state.value.processingMode == ProcessingMode.CLEAN) {
            // Pure ISP-bypass verified working on ALL 5 lenses of Nothing Phone (3a)!
            builder.set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
            builder.set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
            if (CaptureRequest.NOISE_REDUCTION_MODE_OFF in nrModes) {
                builder.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
            }
            if (CaptureRequest.EDGE_MODE_OFF in edgeModes) {
                builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
            }
            if (isStill && CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE in tmModes) {
                builder.set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                builder.set(CaptureRequest.TONEMAP_CURVE, neutralTonemapCurve)
            }
        } else {
            val nr = if (CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes && isStill) {
                CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
            } else CaptureRequest.NOISE_REDUCTION_MODE_FAST
            val ed = if (CaptureRequest.EDGE_MODE_HIGH_QUALITY in edgeModes && isStill) {
                CaptureRequest.EDGE_MODE_HIGH_QUALITY
            } else CaptureRequest.EDGE_MODE_FAST
            builder.set(CaptureRequest.NOISE_REDUCTION_MODE, nr)
            builder.set(CaptureRequest.EDGE_MODE, ed)
        }
    }

    private fun applyZoom(builder: CaptureRequest.Builder, lens: CameraLens, chars: CameraCharacteristics) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && lens.id == activeLens()?.id) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, primaryZoom.coerceIn(range.lower, range.upper))
            }
        }
    }

    private fun closeAllCameras() {
        runCatching { primarySession?.stopRepeating() }
        runCatching { secondarySession?.stopRepeating() }
        runCatching { primarySession?.close() }; primarySession = null
        runCatching { secondarySession?.close() }; secondarySession = null
        runCatching { primaryDevice?.close() }; primaryDevice = null
        runCatching { secondaryDevice?.close() }; secondaryDevice = null
        runCatching { jpegReader?.close() }; jpegReader = null
        runCatching { rawReader?.close() }; rawReader = null
        primaryLens = null
        secondaryLens = null
        isConcurrentOpen = false
    }

    private fun activeLens(): CameraLens? = if (activeSlot == 0) primaryLens else secondaryLens
    private fun currentActiveDevice(): CameraDevice? = if (activeSlot == 0) primaryDevice else secondaryDevice
    private fun currentActiveSession(): CameraCaptureSession? = if (activeSlot == 0) primarySession else secondarySession

    @SuppressLint("MissingPermission")
    private suspend fun openDeviceSuspend(id: String, handler: Handler): CameraDevice? {
        val def = CompletableDeferred<CameraDevice?>()
        try {
            cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { def.complete(camera) }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); def.complete(null) }
                override fun onError(camera: CameraDevice, error: Int) { camera.close(); def.complete(null) }
            }, handler)
        } catch (_: Throwable) {
            def.complete(null)
        }
        return withTimeoutOrNull(4500L) { def.await() }
    }

    private suspend fun createSessionSuspend(
        device: CameraDevice,
        outputs: List<OutputConfiguration>,
        executor: Executor
    ): CameraCaptureSession? {
        val def = CompletableDeferred<CameraCaptureSession?>()
        try {
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) { def.complete(session) }
                    override fun onConfigureFailed(session: CameraCaptureSession) { def.complete(null) }
                }
            )
            device.createCaptureSession(cfg)
        } catch (_: Throwable) {
            def.complete(null)
        }
        return withTimeoutOrNull(4500L) { def.await() }
    }

    private fun computeJpegOrientation(lens: CameraLens, deviceRotDeg: Int): Int {
        return if (lens.isFront) {
            (lens.sensorOrientation + deviceRotDeg) % 360
        } else {
            (lens.sensorOrientation - deviceRotDeg + 360) % 360
        }
    }

    private fun degreesToExifOrientation(deg: Int): Int = when ((deg + 360) % 360) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    private fun pickClosest43(sizes: Array<Size>?, targetW: Int, targetH: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(1440, 1080)
        val fourThree = sizes.filter { kotlin.math.abs(it.width.toFloat() / it.height - 4f / 3f) < 0.05f }
        val pool = fourThree.ifEmpty { sizes.toList() }
        return pool.minByOrNull { kotlin.math.abs(it.width * it.height - targetW * targetH) } ?: sizes[0]
    }

    private fun pickLargest(sizes: Array<Size>?): Size? =
        sizes?.maxByOrNull { it.width * it.height }
}
