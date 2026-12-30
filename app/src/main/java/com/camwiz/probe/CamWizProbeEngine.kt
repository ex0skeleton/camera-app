package com.camwiz.probe

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceProfiles
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.TonemapCurve
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.CamcorderProfile
import android.media.ImageReader
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Rational
import android.util.Size
import android.view.WindowManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor

data class ProbeOutput(
    val json: String,
    val txtSummary: String,
    val uiSummaryCard: String,
    val passedCount: Int,
    val warningCount: Int,
    val errorCount: Int
)

class CamWizProbeEngine(
    private val context: Context,
    private val onLog: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val runtimeLog = mutableListOf<String>()
    private var warnings = 0
    private var errors = 0
    private var passed = 0

    private fun log(msg: String) {
        val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "[$ts] $msg"
        runtimeLog.add(line)
        onLog(line)
    }

    private fun ok(msg: String) {
        passed++
        log("OK   $msg")
    }

    private fun warn(msg: String) {
        warnings++
        log("WARN $msg")
    }

    private fun err(msg: String) {
        errors++
        log("ERR  $msg")
    }

    suspend fun runFullProbe(): ProbeOutput = withContext(Dispatchers.IO) {
        runtimeLog.clear()
        warnings = 0
        errors = 0
        passed = 0

        val startMs = SystemClock.elapsedRealtime()
        val root = JSONObject()
        root.put("probeSchemaVersion", "1.0.0")
        root.put("appVersion", BuildConfig.VERSION_NAME)
        root.put("timestampIso", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date()))

        log("Starting CamWiz Phase 0 Camera2 Probe...")
        log("Device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})")

        // 1. Device, display, thermal, permissions, features, props
        val deviceInfo = collectDeviceInfo()
        root.put("device", deviceInfo)

        val permissions = collectPermissions()
        root.put("permissions", permissions)
        val hasCameraPerm = permissions.optBoolean("CAMERA", false)
        val hasAudioPerm = permissions.optBoolean("RECORD_AUDIO", false)

        val features = collectCameraFeatures()
        root.put("packageFeatures", features)

        val sysProps = collectSystemProperties()
        root.put("systemProperties", sysProps)

        // 2. Global camera ID discovery (standard + hidden probe + physical sub-IDs)
        val discovery = discoverCameras()
        root.put("cameraDiscovery", discovery)

        val standardIds = jsonArrayToList(discovery.getJSONArray("standardCameraIdList"))
        val accessibleIds = jsonArrayToList(discovery.getJSONArray("allAccessibleCameraIds"))
        val hiddenIds = jsonArrayToList(discovery.getJSONArray("hiddenProbedCameraIds"))

        ok("Standard cameraIdList: $standardIds")
        if (hiddenIds.isNotEmpty()) {
            ok("Hidden/Aux camera IDs accessible! $hiddenIds")
        } else {
            log("INFO No extra hidden camera IDs found beyond standard list (probed 0..24)")
        }

        // 3. Concurrent camera IDs (API 30+)
        val concurrentObj = collectConcurrentCameraIds()
        root.put("concurrentCameras", concurrentObj)

        // 4. Exhaustive static CameraCharacteristics per discovered ID
        val camerasArray = JSONArray()
        val staticSummaryList = mutableListOf<String>()
        val rawCapableIds = mutableListOf<String>()
        var backPrimaryId: String? = null
        var frontPrimaryId: String? = null
        var maxHwLevel = "UNKNOWN"

        for (id in accessibleIds) {
            log("Inspecting static characteristics for Camera ID=$id ...")
            val camObj = try {
                inspectCameraStatic(id, id in standardIds)
            } catch (t: Throwable) {
                err("Static inspect failed for ID=$id: ${t.javaClass.simpleName}: ${t.message}")
                JSONObject()
                    .put("cameraId", id)
                    .put("inStandardIdList", id in standardIds)
                    .put("staticInspectError", t.stackTraceToString().take(2000))
            }
            camerasArray.put(camObj)

            val level = camObj.optString("hardwareLevel", "UNKNOWN")
            val facing = camObj.optString("facing", "UNKNOWN")
            val focal = camObj.optString("focalLengths", "?")
            val hasRaw = camObj.optBoolean("supportsRawSensor", false)
            if (hasRaw) rawCapableIds.add(id)
            if (facing == "BACK" && backPrimaryId == null) backPrimaryId = id
            if (facing == "FRONT" && frontPrimaryId == null) frontPrimaryId = id
            if (levelRank(level) > levelRank(maxHwLevel)) maxHwLevel = level

            val srcTag = if (id in standardIds) "STD" else "HIDDEN"
            staticSummaryList.add("ID $id [$srcTag/$facing]: $level, f=$focal, RAW=${if (hasRaw) "YES" else "NO"}, P010=${if (camObj.optBoolean("supportsP010")) "YES" else "NO"}, Ext=${camObj.optJSONArray("extensions")?.length() ?: 0}")
        }
        root.put("cameras", camerasArray)

        // 5. Live open, ISP-bypass, RAW capture & hot-swap tests
        val liveTests = JSONObject()
        val handlerThread = HandlerThread("CamWizProbeCam").apply { start() }
        val handler = Handler(handlerThread.looper)
        val executor = Executor { cmd -> handler.post(cmd) }

        try {
            if (!hasCameraPerm) {
                warn("CAMERA permission not granted — skipping live open/RAW/swap tests")
                liveTests.put("skipped", "CAMERA permission denied")
            } else {
                val perCamLive = JSONArray()
                for (id in accessibleIds) {
                    log("Live testing Camera ID=$id ...")
                    val result = runLiveCameraTest(id, id in rawCapableIds, handler, executor)
                    perCamLive.put(result)
                }
                liveTests.put("perCamera", perCamLive)

                // Hot-swap latency Rear <-> Front
                if (backPrimaryId != null && frontPrimaryId != null) {
                    log("Measuring Rear ($backPrimaryId) -> Front ($frontPrimaryId) hot-swap latency...")
                    val swapResult = measureHotSwapLatency(backPrimaryId, frontPrimaryId, handler, executor)
                    liveTests.put("hotSwapRearToFront", swapResult)
                } else {
                    warn("Cannot measure Rear<->Front swap: back=$backPrimaryId front=$frontPrimaryId")
                }

                // Concurrent Rear+Front open test
                val concTest = testConcurrentRearFront(concurrentObj, backPrimaryId, frontPrimaryId, handler, executor)
                liveTests.put("concurrentOpenTest", concTest)
            }
        } finally {
            handlerThread.quitSafely()
        }
        root.put("liveTests", liveTests)

        // 6. MediaCodec encoders + EncoderProfiles/CamcorderProfiles
        log("Probing hardware video & audio encoders...")
        val codecsObj = probeMediaCodecs()
        root.put("mediaCodecs", codecsObj)

        log("Probing Camcorder / EncoderProfiles...")
        val camcorderProfiles = probeCamcorderProfiles(accessibleIds)
        root.put("encoderProfiles", camcorderProfiles)

        // 7. Audio input probe
        log("Probing audio input devices & UNPROCESSED mic support...")
        val audioObj = probeAudio(hasAudioPerm)
        root.put("audio", audioObj)

        // 8. Previous crash log if any
        val crashFile = File(context.filesDir, "logs/last_crash.txt")
        if (crashFile.exists()) {
            root.put("previousCrashLog", crashFile.readText().take(8000))
            warn("Previous crash log found and attached to report")
        }

        val elapsedMs = SystemClock.elapsedRealtime() - startMs
        root.put("elapsedMs", elapsedMs)
        root.put("counts", JSONObject().put("passed", passed).put("warnings", warnings).put("errors", errors))
        root.put("runtimeLog", JSONArray(runtimeLog))

        val jsonStr = root.toString(2)

        // Build summary strings
        val concDeclared = concurrentObj.optJSONArray("pairs")?.length() ?: 0
        val concOpened = liveTests.optJSONObject("concurrentOpenTest")?.optBoolean("succeeded", false) ?: false
        val swapMs = liveTests.optJSONObject("hotSwapRearToFront")?.optLong("avgTotalMs", -1L) ?: -1L
        val hevc10Bit = codecsObj.optBoolean("hasHardwareHevcMain10", false)
        val rawLiveOk = countRawLiveSuccess(liveTests.optJSONArray("perCamera"))
        val ispOffReport = summarizeIspBypass(liveTests.optJSONArray("perCamera"))
        val totalExtensions = countTotalExtensions(camerasArray)

        val uiSummary = buildString {
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})")
            appendLine("Max HW Level: $maxHwLevel  |  Cameras: ${accessibleIds.size} (std=${standardIds.size}, hidden=${hiddenIds.size})")
            appendLine("RAW Advertised: ${if (rawCapableIds.isEmpty()) "NONE" else rawCapableIds.toString()}  |  Live RAW OK: $rawLiveOk")
            appendLine("ISP-Off Bypass: $ispOffReport")
            appendLine("Concurrent R+F: ${if (concDeclared > 0) "DECLARED($concDeclared)" else "NOT DECLARED"} | Live: ${if (concOpened) "OK" else "NO"}")
            appendLine("Hot-Swap R→F: ${if (swapMs >= 0) "${swapMs} ms" else "N/A"}  |  HEVC 10-bit: ${if (hevc10Bit) "YES" else "NO"}")
            append("Vendor Extensions: $totalExtensions  |  OK=$passed WARN=$warnings ERR=$errors")
        }

        val txtSummary = buildString {
            appendLine("====================================================")
            appendLine("  CAMWIZ CAMERA PROBE — PHASE 0 SUMMARY REPORT")
            appendLine("====================================================")
            appendLine("Timestamp: ${root.optString("timestampIso")}")
            appendLine("Device: ${deviceInfo.optString("manufacturer")} ${deviceInfo.optString("model")} (${deviceInfo.optString("device")})")
            appendLine("SoC: ${deviceInfo.optString("socManufacturer")} ${deviceInfo.optString("socModel")} | Board: ${deviceInfo.optString("board")}")
            appendLine("Android: ${deviceInfo.optString("androidRelease")} (SDK ${deviceInfo.optInt("sdkInt")}) | Build: ${deviceInfo.optString("buildDisplay")}")
            appendLine("Security Patch: ${deviceInfo.optString("securityPatch")}")
            appendLine("Display: ${deviceInfo.optJSONObject("display")?.toString()}")
            appendLine("Permissions: CAMERA=$hasCameraPerm, RECORD_AUDIO=$hasAudioPerm")
            appendLine()
            appendLine("--- KEY CAPABILITY VERDICT ---")
            appendLine(uiSummary)
            appendLine()
            appendLine("--- DISCOVERED CAMERAS ---")
            staticSummaryList.forEach { appendLine("  $it") }
            if (hiddenIds.isNotEmpty()) appendLine("  Hidden IDs discovered: $hiddenIds")
            appendLine("  Concurrent pairs declared: ${concurrentObj.optJSONArray("pairs")}")
            appendLine()
            appendLine("--- LIVE TESTS ---")
            appendLine("  Hot-swap Rear→Front: ${liveTests.optJSONObject("hotSwapRearToFront")}")
            appendLine("  Concurrent Open Test: ${liveTests.optJSONObject("concurrentOpenTest")}")
            val liveArr = liveTests.optJSONArray("perCamera")
            if (liveArr != null) {
                for (i in 0 until liveArr.length()) {
                    val item = liveArr.getJSONObject(i)
                    appendLine("  Camera ID ${item.optString("cameraId")}: open=${item.optBoolean("openSucceeded")}, rawLive=${item.optJSONObject("rawTest")?.optBoolean("captured")}, ispOff=${item.optJSONObject("ispBypassTest")?.optString("summary")}")
                }
            }
            appendLine()
            appendLine("--- VIDEO & AUDIO ENCODERS ---")
            appendLine("  HEVC HW: ${codecsObj.optBoolean("hasHardwareHevc")} | HEVC Main10: $hevc10Bit | AVC HW: ${codecsObj.optBoolean("hasHardwareAvc")} | AV1 HW: ${codecsObj.optBoolean("hasHardwareAv1")}")
            appendLine("  Audio UNPROCESSED supported: ${audioObj.optBoolean("supportsUnprocessedSource")}")
            appendLine()
            appendLine("--- SYSTEM CAMERA PROPS ---")
            appendLine(sysProps.toString(2))
            appendLine()
            appendLine("--- FULL RUNTIME LOG ---")
            runtimeLog.forEach { appendLine(it) }
        }

        log("Probe finished in ${elapsedMs}ms (OK=$passed, WARN=$warnings, ERR=$errors)")

        ProbeOutput(
            json = jsonStr,
            txtSummary = txtSummary,
            uiSummaryCard = uiSummary,
            passedCount = passed,
            warningCount = warnings,
            errorCount = errors
        )
    }

    private fun collectDeviceInfo(): JSONObject {
        val obj = JSONObject()
        obj.put("manufacturer", Build.MANUFACTURER)
        obj.put("brand", Build.BRAND)
        obj.put("model", Build.MODEL)
        obj.put("device", Build.DEVICE)
        obj.put("product", Build.PRODUCT)
        obj.put("hardware", Build.HARDWARE)
        obj.put("board", Build.BOARD)
        obj.put("buildDisplay", Build.DISPLAY)
        obj.put("fingerprint", Build.FINGERPRINT)
        obj.put("androidRelease", Build.VERSION.RELEASE)
        obj.put("sdkInt", Build.VERSION.SDK_INT)
        obj.put("incremental", Build.VERSION.INCREMENTAL)
        obj.put("securityPatch", Build.VERSION.SECURITY_PATCH)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            obj.put("socManufacturer", Build.SOC_MANUFACTURER)
            obj.put("socModel", Build.SOC_MODEL)
        }

        // Display info
        val displayObj = JSONObject()
        try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            @Suppress("DEPRECATION")
            val display = wm.defaultDisplay
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            displayObj.put("widthPx", metrics.widthPixels)
            displayObj.put("heightPx", metrics.heightPixels)
            displayObj.put("densityDpi", metrics.densityDpi)
            displayObj.put("refreshRate", display.refreshRate.toDouble())
            displayObj.put("isWideColorGamut", display.isWideColorGamut)
            displayObj.put("isHdr", display.isHdr)
            val hdr = display.hdrCapabilities
            if (hdr != null) {
                displayObj.put("maxLuminance", hdr.desiredMaxLuminance.toDouble())
                displayObj.put("minLuminance", hdr.desiredMinLuminance.toDouble())
                displayObj.put("hdrTypes", JSONArray(hdr.supportedHdrTypes.toList()))
            }
        } catch (t: Throwable) {
            displayObj.put("error", t.toString())
        }
        obj.put("display", displayObj)

        // Thermal & battery
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        obj.put("thermalStatus", FormatHelpers.thermalStatusName(pm.currentThermalStatus))
        val batt = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (batt != null) {
            val tempTenths = batt.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
            val level = batt.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = batt.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            obj.put("batteryPercent", if (scale > 0) (level * 100 / scale) else -1)
            obj.put("batteryTempC", if (tempTenths >= 0) tempTenths / 10.0 else -1.0)
        }
        return obj
    }

    private fun collectPermissions(): JSONObject = JSONObject().apply {
        put("CAMERA", ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
        put("RECORD_AUDIO", ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }

    private fun collectCameraFeatures(): JSONObject {
        val pm = context.packageManager
        val names = listOf(
            PackageManager.FEATURE_CAMERA_ANY,
            PackageManager.FEATURE_CAMERA,
            PackageManager.FEATURE_CAMERA_FRONT,
            PackageManager.FEATURE_CAMERA_FLASH,
            PackageManager.FEATURE_CAMERA_AUTOFOCUS,
            PackageManager.FEATURE_CAMERA_CAPABILITY_MANUAL_SENSOR,
            PackageManager.FEATURE_CAMERA_CAPABILITY_MANUAL_POST_PROCESSING,
            PackageManager.FEATURE_CAMERA_CAPABILITY_RAW,
            PackageManager.FEATURE_CAMERA_LEVEL_FULL,
            PackageManager.FEATURE_CAMERA_EXTERNAL,
            PackageManager.FEATURE_CAMERA_AR,
            "android.hardware.camera.concurrent",
            "android.hardware.camera.capability.dynamic_range_ten_bit"
        )
        return JSONObject().apply {
            names.forEach { put(it, pm.hasSystemFeature(it)) }
        }
    }

    private fun collectSystemProperties(): JSONObject {
        val keys = listOf(
            "ro.board.platform",
            "ro.boot.hardware",
            "ro.product.device",
            "ro.build.version.nothing",
            "ro.nothing.version",
            "ro.vendor.camera.extensions.package",
            "vendor.camera.aux.packagelist",
            "vendor.camera.aux.packageblacklist",
            "persist.vendor.camera.privapp.list",
            "persist.vendor.camera.expose.aux",
            "persist.camera.HAL3.enabled",
            "persist.vendor.camera.eis.enable"
        )
        val obj = JSONObject()
        for (key in keys) {
            val valStr = readProp(key)
            if (valStr.isNotBlank()) obj.put(key, valStr)
        }
        return obj
    }

    private fun readProp(key: String): String {
        return try {
            val proc = Runtime.getRuntime().exec(arrayOf("getprop", key))
            val out = BufferedReader(InputStreamReader(proc.inputStream)).readText().trim()
            proc.waitFor()
            out
        } catch (_: Throwable) {
            ""
        }
    }

    private fun discoverCameras(): JSONObject {
        val standardIds = try {
            cameraManager.cameraIdList.toList()
        } catch (t: Throwable) {
            err("cameraManager.cameraIdList failed: ${t.message}")
            emptyList()
        }

        val allAccessible = linkedSetOf<String>()
        allAccessible.addAll(standardIds)

        val hiddenProbed = mutableListOf<String>()
        val probeErrors = JSONObject()
        val logicalToPhysical = JSONObject()

        // Probe integer IDs 0..24 to catch OEM-hidden auxiliary lenses
        for (candidate in (0..24).map { it.toString() }) {
            if (candidate in standardIds) continue
            try {
                cameraManager.getCameraCharacteristics(candidate)
                hiddenProbed.add(candidate)
                allAccessible.add(candidate)
            } catch (t: Throwable) {
                if (t !is IllegalArgumentException) {
                    probeErrors.put(candidate, "${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }

        // Also check physicalCameraIds inside logical multi-cameras
        val discoveredPhysical = mutableListOf<String>()
        for (id in allAccessible.toList()) {
            try {
                val chars = cameraManager.getCameraCharacteristics(id)
                val phys = chars.physicalCameraIds.orEmpty()
                if (phys.isNotEmpty()) {
                    logicalToPhysical.put(id, JSONArray(phys.sorted()))
                    for (pId in phys) {
                        if (pId !in allAccessible) {
                            discoveredPhysical.add(pId)
                            allAccessible.add(pId)
                        }
                    }
                }
            } catch (t: Throwable) {
                probeErrors.put("phys_$id", "${t.javaClass.simpleName}: ${t.message}")
            }
        }

        return JSONObject().apply {
            put("standardCameraIdList", JSONArray(standardIds))
            put("hiddenProbedCameraIds", JSONArray(hiddenProbed))
            put("discoveredPhysicalCameraIds", JSONArray(discoveredPhysical))
            put("allAccessibleCameraIds", JSONArray(allAccessible.toList()))
            put("logicalToPhysicalMap", logicalToPhysical)
            if (probeErrors.length() > 0) put("probeErrors", probeErrors)
        }
    }

    private fun collectConcurrentCameraIds(): JSONObject {
        val obj = JSONObject()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                val sets = cameraManager.concurrentCameraIds
                val arr = JSONArray()
                sets.forEach { set -> arr.put(JSONArray(set.sorted())) }
                obj.put("pairs", arr)
                obj.put("count", sets.size)
                if (sets.isNotEmpty()) {
                    ok("Concurrent camera pairs declared: $arr")
                } else {
                    warn("No concurrent camera pairs declared by HAL")
                }
            } catch (t: Throwable) {
                obj.put("error", "${t.javaClass.simpleName}: ${t.message}")
                err("concurrentCameraIds failed: ${t.message}")
            }
        } else {
            obj.put("note", "Requires Android 11+ (API 30)")
        }
        return obj
    }

    private fun inspectCameraStatic(id: String, inStandardList: Boolean): JSONObject {
        val obj = JSONObject()
        obj.put("cameraId", id)
        obj.put("inStandardIdList", inStandardList)

        val chars = try {
            cameraManager.getCameraCharacteristics(id)
        } catch (t: Throwable) {
            obj.put("error", "${t.javaClass.simpleName}: ${t.message}")
            err("getCameraCharacteristics($id) failed: ${t.message}")
            return obj
        }

        val hwLevel = chars.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
        val facing = chars.get(CameraCharacteristics.LENS_FACING)
        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        val capNames = caps.map { FormatHelpers.capabilityName(it) }

        obj.put("hardwareLevel", FormatHelpers.hardwareLevelName(hwLevel))
        obj.put("facing", FormatHelpers.facingName(facing))
        obj.put("sensorOrientation", chars.get(CameraCharacteristics.SENSOR_ORIENTATION))
        obj.put("timestampSource", FormatHelpers.timestampSourceName(chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)))
        obj.put("capabilities", JSONArray(capNames))
        obj.put("physicalCameraIds", JSONArray(chars.physicalCameraIds.orEmpty().sorted()))

        // Focal lengths & apertures
        val focals = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        obj.put("focalLengths", focals?.joinToString(",") { "%.2f".format(it) } ?: "null")
        obj.put("apertures", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)))
        obj.put("flashAvailable", chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))
        obj.put("focusDistanceCalibration", FormatHelpers.focusCalibrationName(chars.get(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)))
        obj.put("minFocusDistance", chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)?.toDouble())
        obj.put("hyperfocalDistance", chars.get(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE)?.toDouble())
        obj.put("oisModes", JSONArray((chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: intArrayOf()).map { FormatHelpers.oisModeName(it) }))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            obj.put("zoomRatioRange", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)))
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            obj.put("logicalMultiCamSyncType", FormatHelpers.syncTypeName(chars.get(CameraCharacteristics.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE)))
        }

        // Sensor & Color calibration matrices
        val sensorObj = JSONObject().apply {
            put("pixelArraySize", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)))
            put("activeArraySize", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)))
            put("preCorrectionActiveArraySize", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_INFO_PRE_CORRECTION_ACTIVE_ARRAY_SIZE)))
            put("physicalSizeMm", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)))
            put("cfa", FormatHelpers.cfaName(chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)))
            put("sensitivityRange", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)))
            put("maxAnalogSensitivity", chars.get(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY))
            put("exposureTimeRangeNs", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)))
            put("maxFrameDurationNs", chars.get(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION))
            put("whiteLevel", chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL))
            put("blackLevelPattern", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)))
            put("referenceIlluminant1", FormatHelpers.illuminantName(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)))
            put("referenceIlluminant2", FormatHelpers.illuminantName(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()))
            put("colorTransform1", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)))
            put("colorTransform2", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)))
            put("calibrationTransform1", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)))
            put("calibrationTransform2", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)))
            put("forwardMatrix1", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)))
            put("forwardMatrix2", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)))
            put("postRawSensitivityBoostRange", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_POST_RAW_SENSITIVITY_BOOST_RANGE)))
        }
        obj.put("sensor", sensorObj)

        // ISP Bypass & Color Modes
        val controlsObj = JSONObject().apply {
            put("awbModes", JSONArray((chars.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf()).map { FormatHelpers.awbModeName(it) }))
            put("awbLockAvailable", chars.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE))
            put("aeLockAvailable", chars.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE))
            put("aeCompensationRange", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)))
            put("aeCompensationStep", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)))
            put("targetFpsRanges", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)))
            put("videoStabModes", JSONArray((chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: intArrayOf()).map { FormatHelpers.videoStabModeName(it) }))
            put("noiseReductionModes", JSONArray((chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()).map { FormatHelpers.noiseReductionModeName(it) }))
            put("edgeModes", JSONArray((chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()).map { FormatHelpers.edgeModeName(it) }))
            put("tonemapModes", JSONArray((chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()).map { FormatHelpers.tonemapModeName(it) }))
            put("tonemapMaxCurvePoints", chars.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS))
            put("shadingModes", JSONArray((chars.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: intArrayOf()).map { FormatHelpers.shadingModeName(it) }))
            put("hotPixelModes", JSONArray((chars.get(CameraCharacteristics.HOT_PIXEL_AVAILABLE_HOT_PIXEL_MODES) ?: intArrayOf()).map { FormatHelpers.hotPixelModeName(it) }))
            put("aberrationModes", JSONArray((chars.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: intArrayOf()).map { FormatHelpers.colorCorrectionAberrationName(it) }))
            put("effects", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_EFFECTS)))
            put("sceneModes", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)))
            put("afModes", FormatHelpers.anyToJson(chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)))
            put("maxFaceCount", chars.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT))
        }
        obj.put("controls", controlsObj)

        // 10-bit Dynamic Range & Color Space Profiles (API 33/34)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                val drp = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                if (drp != null) {
                    obj.put("dynamicRangeProfiles", JSONArray(drp.supportedProfiles.map { FormatHelpers.dynamicRangeProfileName(it) }))
                }
            } catch (t: Throwable) {
                obj.put("dynamicRangeProfilesError", t.message)
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val csp = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_COLOR_SPACE_PROFILES)
                if (csp != null) {
                    val allSpaces = csp.getSupportedColorSpaces(ColorSpaceProfiles.UNSPECIFIED)
                    obj.put("colorSpaceProfiles", JSONArray(allSpaces.map { it.name }))
                    val perFmt = JSONObject()
                    for (cs in allSpaces) {
                        val fmts = csp.getSupportedImageFormatsForColorSpace(cs).map { FormatHelpers.imageFormatName(it) }
                        perFmt.put(cs.name, JSONArray(fmts))
                    }
                    obj.put("colorSpaceFormats", perFmt)
                }
            } catch (t: Throwable) {
                obj.put("colorSpaceProfilesError", t.message)
            }
        }

        // StreamConfigurationMap
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val streamsObj = JSONObject()
        var supportsRawSensor = false
        var supportsP010 = false
        if (map != null) {
            val outFormats = map.outputFormats ?: intArrayOf()
            val fmtDetails = JSONObject()
            for (fmt in outFormats) {
                val fmtName = FormatHelpers.imageFormatName(fmt)
                if (fmt == ImageFormat.RAW_SENSOR) supportsRawSensor = true
                if (fmt == 54) supportsP010 = true
                val sizes = map.getOutputSizes(fmt) ?: emptyArray()
                val sizesArr = JSONArray()
                // Include top sizes + key standard video/photo sizes with min frame duration (max FPS)
                sizes.sortedByDescending { it.width * it.height }.take(20).forEach { sz ->
                    val minDurNs = try { map.getOutputMinFrameDuration(fmt, sz) } catch (_: Throwable) { 0L }
                    val stallNs = try { map.getOutputStallDuration(fmt, sz) } catch (_: Throwable) { 0L }
                    val maxFps = if (minDurNs > 0L) "%.1f".format(1_000_000_000.0 / minDurNs) else "?"
                    sizesArr.put("${sz.width}x${sz.height} (maxFps=$maxFps, stallMs=${stallNs / 1_000_000})")
                }
                fmtDetails.put(fmtName, JSONObject().put("count", sizes.size).put("sizes", sizesArr))
            }
            streamsObj.put("outputFormats", fmtDetails)

            // High-speed video
            val hsArr = JSONArray()
            try {
                (map.highSpeedVideoSizes ?: emptyArray()).forEach { sz ->
                    val ranges = map.getHighSpeedVideoFpsRangesFor(sz)?.joinToString(",") { "[${it.lower}-${it.upper}]" } ?: ""
                    hsArr.put("${sz.width}x${sz.height}: $ranges")
                }
            } catch (_: Throwable) {}
            streamsObj.put("highSpeedVideo", hsArr)

            // MediaRecorder sizes
            val mrSizes = map.getOutputSizes(android.media.MediaRecorder::class.java) ?: emptyArray()
            streamsObj.put("mediaRecorderTopSizes", JSONArray(mrSizes.sortedByDescending { it.width * it.height }.take(12).map { "${it.width}x${it.height}" }))
        }
        obj.put("supportsRawSensor", supportsRawSensor)
        obj.put("supportsP010", supportsP010)
        obj.put("streams", streamsObj)

        // Camera2 Extensions (API 31+)
        val extArr = JSONArray()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val extChars = cameraManager.getCameraExtensionCharacteristics(id)
                extChars.supportedExtensions.orEmpty().forEach { ext ->
                    val extObj = JSONObject()
                    extObj.put("type", FormatHelpers.extensionName(ext))
                    extObj.put("jpegSizes", JSONArray(extChars.getExtensionSupportedSizes(ext, ImageFormat.JPEG).orEmpty().take(6).map { "${it.width}x${it.height}" }))
                    extObj.put("yuvSizes", JSONArray(extChars.getExtensionSupportedSizes(ext, ImageFormat.YUV_420_888).orEmpty().take(6).map { "${it.width}x${it.height}" }))
                    extObj.put("postviewSupport", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) extChars.isPostviewAvailable(ext) else "API<34")
                    extArr.put(extObj)
                }
            } catch (t: Throwable) {
                obj.put("extensionsError", "${t.javaClass.simpleName}: ${t.message}")
            }
        }
        obj.put("extensions", extArr)

        // Vendor keys + full raw characteristics dump
        val vendorKeys = JSONArray()
        val allKeysDump = JSONObject()
        try {
            chars.keys.orEmpty().forEach { key ->
                val isStandard = key.name.startsWith("android.")
                if (!isStandard) vendorKeys.put(key.name)
                try {
                    allKeysDump.put(key.name, FormatHelpers.anyToJson(chars.get(key)))
                } catch (t: Throwable) {
                    allKeysDump.put(key.name, "READ_ERR: ${t.message}")
                }
            }
        } catch (t: Throwable) {
            allKeysDump.put("keysError", t.message)
        }
        obj.put("vendorCharacteristicKeys", vendorKeys)
        obj.put("allCharacteristicsDump", allKeysDump)

        // Available request/result/session keys (lists vendor runtime tags!) — null-safe for Android 17 / aux IDs
        obj.put("vendorRequestKeys", JSONArray(runCatching { chars.availableCaptureRequestKeys.orEmpty().mapNotNull { it?.name }.filter { !it.startsWith("android.") } }.getOrDefault(emptyList())))
        obj.put("vendorResultKeys", JSONArray(runCatching { chars.availableCaptureResultKeys.orEmpty().mapNotNull { it?.name }.filter { !it.startsWith("android.") } }.getOrDefault(emptyList())))
        obj.put("vendorSessionKeys", JSONArray(runCatching { chars.availableSessionKeys.orEmpty().mapNotNull { it?.name }.filter { !it.startsWith("android.") } }.getOrDefault(emptyList())))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val physKeys = runCatching { chars.availablePhysicalCameraRequestKeys }.getOrNull()
            obj.put("availablePhysicalRequestKeysCount", physKeys?.size ?: -1)
        }

        return obj
    }

    @SuppressLint("MissingPermission")
    private suspend fun runLiveCameraTest(
        id: String,
        advertisesRaw: Boolean,
        handler: Handler,
        executor: Executor
    ): JSONObject {
        val obj = JSONObject().put("cameraId", id)
        val openStart = SystemClock.elapsedRealtime()
        val device = openCameraSuspend(id, handler)
        if (device == null) {
            obj.put("openSucceeded", false)
            err("Failed to open Camera ID=$id")
            return obj
        }
        val openMs = SystemClock.elapsedRealtime() - openStart
        obj.put("openSucceeded", true)
        obj.put("openLatencyMs", openMs)
        ok("Opened Camera ID=$id in ${openMs}ms")

        var yuvReader: ImageReader? = null
        var rawReader: ImageReader? = null
        var session: CameraCaptureSession? = null

        try {
            val chars = cameraManager.getCameraCharacteristics(id)
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSize = pickSize(map?.getOutputSizes(ImageFormat.YUV_420_888), 1280, 720)
            yuvReader = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 3)

            val outputs = mutableListOf(OutputConfiguration(yuvReader.surface))
            val rawSize = if (advertisesRaw) pickLargest(map?.getOutputSizes(ImageFormat.RAW_SENSOR)) else null
            if (rawSize != null) {
                rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
                outputs.add(OutputConfiguration(rawReader.surface))
            }

            session = createSessionSuspend(device, outputs, executor)
            if (session == null) {
                warn("Session with RAW failed on ID=$id; retrying YUV-only")
                rawReader?.close(); rawReader = null
                session = createSessionSuspend(device, listOf(OutputConfiguration(yuvReader.surface)), executor)
            }

            if (session == null) {
                obj.put("sessionCreated", false)
                err("Failed to create CaptureSession on ID=$id")
                return obj
            }
            obj.put("sessionCreated", true)

            // 1. Default Auto capture snapshot
            val autoReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(yuvReader.surface)
            }.build()
            val autoResult = captureOneSuspend(session, autoReq, handler)
            if (autoResult != null) {
                obj.put("autoResultSnapshot", serializeResultSnapshot(autoResult))
                ok("ID=$id auto snapshot: ISO=${autoResult.get(CaptureResult.SENSOR_SENSITIVITY)} exp=${autoResult.get(CaptureResult.SENSOR_EXPOSURE_TIME)}ns awb=${FormatHelpers.awbModeName(autoResult.get(CaptureResult.CONTROL_AWB_MODE) ?: -1)}")
            } else {
                warn("ID=$id auto snapshot timed out")
            }

            // 2. ISP-Bypass Test (NR OFF, Edge OFF, Manual CCM, Linear Tonemap)
            val ispTestObj = JSONObject()
            try {
                val nrModes = chars.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
                val edgeModes = chars.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
                val tmModes = chars.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES) ?: intArrayOf()

                val bypassReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(yuvReader.surface)
                    set(CaptureRequest.CONTROL_EFFECT_MODE, CaptureRequest.CONTROL_EFFECT_MODE_OFF)
                    set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_DISABLED)
                    if (CaptureRequest.NOISE_REDUCTION_MODE_OFF in nrModes) {
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                    }
                    if (CaptureRequest.EDGE_MODE_OFF in edgeModes) {
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    }
                    set(CaptureRequest.COLOR_CORRECTION_MODE, CaptureRequest.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                    set(CaptureRequest.COLOR_CORRECTION_GAINS, RggbChannelVector(1.8f, 1.0f, 1.0f, 1.6f))
                    set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, identityTransform())
                    if (CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE in tmModes) {
                        val linear = floatArrayOf(0f, 0f, 0.5f, 0.5f, 1f, 1f)
                        set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_CONTRAST_CURVE)
                        set(CaptureRequest.TONEMAP_CURVE, TonemapCurve(linear, linear, linear))
                    }
                }.build()

                val bypassRes = captureOneSuspend(session, bypassReq, handler)
                if (bypassRes != null) {
                    val nrGot = bypassRes.get(CaptureResult.NOISE_REDUCTION_MODE)
                    val edgeGot = bypassRes.get(CaptureResult.EDGE_MODE)
                    val ccGot = bypassRes.get(CaptureResult.COLOR_CORRECTION_MODE)
                    val tmGot = bypassRes.get(CaptureResult.TONEMAP_MODE)
                    val nrOk = nrGot == CaptureResult.NOISE_REDUCTION_MODE_OFF
                    val edgeOk = edgeGot == CaptureResult.EDGE_MODE_OFF
                    val ccOk = ccGot == CaptureResult.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX
                    val tmOk = tmGot == CaptureResult.TONEMAP_MODE_CONTRAST_CURVE
                    val summary = "NR=${if (nrOk) "OFF✓" else FormatHelpers.noiseReductionModeName(nrGot ?: -1)}, Edge=${if (edgeOk) "OFF✓" else FormatHelpers.edgeModeName(edgeGot ?: -1)}, CCM=${if (ccOk) "MAN✓" else "AUTO"}, TM=${if (tmOk) "LIN✓" else FormatHelpers.tonemapModeName(tmGot ?: -1)}"
                    ispTestObj.put("nrOffAccepted", nrOk)
                    ispTestObj.put("edgeOffAccepted", edgeOk)
                    ispTestObj.put("manualCcmAccepted", ccOk)
                    ispTestObj.put("linearTonemapAccepted", tmOk)
                    ispTestObj.put("summary", summary)
                    ok("ID=$id ISP bypass: $summary")
                } else {
                    ispTestObj.put("summary", "TIMEOUT")
                    warn("ID=$id ISP bypass capture timed out")
                }
            } catch (t: Throwable) {
                ispTestObj.put("error", "${t.javaClass.simpleName}: ${t.message}")
                ispTestObj.put("summary", "ERROR")
                err("ID=$id ISP bypass failed: ${t.message}")
            }
            obj.put("ispBypassTest", ispTestObj)

            // 3. RAW_SENSOR Live Capture Test
            val rawTestObj = JSONObject()
            if (rawReader != null) {
                try {
                    val rawDeferred = CompletableDeferred<JSONObject>()
                    rawReader.setOnImageAvailableListener({ reader ->
                        val img = try { reader.acquireLatestImage() } catch (_: Throwable) { null }
                        if (img != null) {
                            try {
                                val p0 = img.planes[0]
                                val info = JSONObject().apply {
                                    put("captured", true)
                                    put("width", img.width)
                                    put("height", img.height)
                                    put("format", FormatHelpers.imageFormatName(img.format))
                                    put("timestampNs", img.timestamp)
                                    put("planeCount", img.planes.size)
                                    put("rowStride", p0.rowStride)
                                    put("pixelStride", p0.pixelStride)
                                    put("bufferRemainingBytes", p0.buffer.remaining())
                                }
                                rawDeferred.complete(info)
                            } finally {
                                img.close()
                            }
                        }
                    }, handler)

                    val rawReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                        addTarget(rawReader.surface)
                        set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                        set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    }.build()

                    val rawMeta = captureOneSuspend(session, rawReq, handler)
                    val imgInfo = withTimeoutOrNull(4000L) { rawDeferred.await() }
                    if (imgInfo != null) {
                        // Quick check: can DngCreator instantiate cleanly?
                        if (rawMeta != null) {
                            try {
                                val creator = DngCreator(chars, rawMeta)
                                imgInfo.put("dngCreatorInitOk", true)
                                creator.close()
                            } catch (t: Throwable) {
                                imgInfo.put("dngCreatorInitOk", false)
                                imgInfo.put("dngCreatorError", t.message)
                            }
                        }
                        rawTestObj.put("captured", true)
                        rawTestObj.put("frame", imgInfo)
                        ok("ID=$id RAW captured ${imgInfo.optInt("width")}x${imgInfo.optInt("height")} (${imgInfo.optInt("bufferRemainingBytes") / 1024} KB)")
                    } else {
                        rawTestObj.put("captured", false)
                        rawTestObj.put("reason", "RAW ImageReader timed out")
                        warn("ID=$id RAW capture timed out")
                    }
                } catch (t: Throwable) {
                    rawTestObj.put("captured", false)
                    rawTestObj.put("error", "${t.javaClass.simpleName}: ${t.message}")
                    err("ID=$id RAW test error: ${t.message}")
                }
            } else {
                rawTestObj.put("captured", false)
                rawTestObj.put("reason", if (advertisesRaw) "RAW session creation rejected by HAL" else "RAW_SENSOR not advertised")
            }
            obj.put("rawTest", rawTestObj)

        } catch (t: Throwable) {
            obj.put("error", "${t.javaClass.simpleName}: ${t.message}")
            err("Live test error on ID=$id: ${t.message}")
        } finally {
            try { session?.close() } catch (_: Throwable) {}
            try { device.close() } catch (_: Throwable) {}
            try { yuvReader?.close() } catch (_: Throwable) {}
            try { rawReader?.close() } catch (_: Throwable) {}
            delay(150)
        }
        return obj
    }

    @SuppressLint("MissingPermission")
    private suspend fun measureHotSwapLatency(
        backId: String,
        frontId: String,
        handler: Handler,
        executor: Executor
    ): JSONObject {
        val trials = JSONArray()
        val totals = mutableListOf<Long>()
        for (trial in 1..2) {
            val backDev = openCameraSuspend(backId, handler)
            if (backDev == null) {
                warn("Hot-swap trial $trial: failed to open rear ID=$backId")
                continue
            }
            val mapB = cameraManager.getCameraCharacteristics(backId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val szB = pickSize(mapB?.getOutputSizes(ImageFormat.YUV_420_888), 1920, 1080)
            val readerB = ImageReader.newInstance(szB.width, szB.height, ImageFormat.YUV_420_888, 2)
            val sessB = createSessionSuspend(backDev, listOf(OutputConfiguration(readerB.surface)), executor)
            if (sessB != null) {
                captureOneSuspend(sessB, backDev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(readerB.surface) }.build(), handler)
            }

            // Now time closing rear -> opening front -> first frame!
            val t0 = SystemClock.elapsedRealtime()
            try { sessB?.close() } catch (_: Throwable) {}
            try { backDev.close() } catch (_: Throwable) {}
            try { readerB.close() } catch (_: Throwable) {}
            val tClosed = SystemClock.elapsedRealtime()

            val frontDev = openCameraSuspend(frontId, handler)
            val tOpened = SystemClock.elapsedRealtime()
            var tFirstFrame = -1L
            if (frontDev != null) {
                val mapF = cameraManager.getCameraCharacteristics(frontId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val szF = pickSize(mapF?.getOutputSizes(ImageFormat.YUV_420_888), 1920, 1080)
                val readerF = ImageReader.newInstance(szF.width, szF.height, ImageFormat.YUV_420_888, 2)
                val sessF = createSessionSuspend(frontDev, listOf(OutputConfiguration(readerF.surface)), executor)
                if (sessF != null) {
                    val res = captureOneSuspend(sessF, frontDev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply { addTarget(readerF.surface) }.build(), handler)
                    if (res != null) tFirstFrame = SystemClock.elapsedRealtime()
                }
                try { sessF?.close() } catch (_: Throwable) {}
                try { frontDev.close() } catch (_: Throwable) {}
                try { readerF.close() } catch (_: Throwable) {}
            }

            val total = if (tFirstFrame > 0) tFirstFrame - t0 else -1L
            if (total > 0) totals.add(total)
            trials.put(JSONObject().apply {
                put("trial", trial)
                put("closeRearMs", tClosed - t0)
                put("openFrontMs", tOpened - tClosed)
                put("firstFrontFrameTotalMs", total)
            })
            delay(200)
        }
        val avg = if (totals.isNotEmpty()) totals.average().toLong() else -1L
        if (avg > 0) ok("Hot-swap Rear→Front avg latency: ${avg}ms") else warn("Could not complete hot-swap timing")
        return JSONObject().put("avgTotalMs", avg).put("trials", trials)
    }

    @SuppressLint("MissingPermission")
    private suspend fun testConcurrentRearFront(
        concurrentObj: JSONObject,
        backId: String?,
        frontId: String?,
        handler: Handler,
        executor: Executor
    ): JSONObject {
        val obj = JSONObject()
        val pairToTest = findBestRearFrontPair(concurrentObj, backId, frontId)
        if (pairToTest == null) {
            obj.put("succeeded", false)
            obj.put("reason", "No Rear/Front pair available")
            return obj
        }
        val (idA, idB, isDeclared) = pairToTest
        obj.put("testedPair", JSONArray(listOf(idA, idB)))
        obj.put("wasDeclaredConcurrent", isDeclared)

        var devA: CameraDevice? = null
        var devB: CameraDevice? = null
        var rA: ImageReader? = null
        var rB: ImageReader? = null
        var sA: CameraCaptureSession? = null
        var sB: CameraCaptureSession? = null
        try {
            devA = openCameraSuspend(idA, handler)
            devB = openCameraSuspend(idB, handler)
            if (devA == null || devB == null) {
                obj.put("succeeded", false)
                obj.put("reason", "Dual open failed: devA=${devA != null}, devB=${devB != null}")
                warn("Concurrent open ($idA + $idB) failed (expected if HAL doesn't allow dual open)")
                return obj
            }
            val mapA = cameraManager.getCameraCharacteristics(idA).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val mapB = cameraManager.getCameraCharacteristics(idB).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val szA = pickSize(mapA?.getOutputSizes(ImageFormat.YUV_420_888), 1920, 1080)
            val szB = pickSize(mapB?.getOutputSizes(ImageFormat.YUV_420_888), 1920, 1080)
            rA = ImageReader.newInstance(szA.width, szA.height, ImageFormat.YUV_420_888, 2)
            rB = ImageReader.newInstance(szB.width, szB.height, ImageFormat.YUV_420_888, 2)
            sA = createSessionSuspend(devA, listOf(OutputConfiguration(rA.surface)), executor)
            sB = createSessionSuspend(devB, listOf(OutputConfiguration(rB.surface)), executor)
            val okBoth = sA != null && sB != null
            obj.put("succeeded", okBoth)
            obj.put("sizeA", "${szA.width}x${szA.height}")
            obj.put("sizeB", "${szB.width}x${szB.height}")
            if (okBoth) {
                ok("CONCURRENT DUAL CAMERA ($idA + $idB) 1080p Succeeded! Zero-gap swap POSSIBLE!")
            } else {
                warn("Concurrent devices opened, but dual sessions rejected (sA=${sA != null}, sB=${sB != null})")
            }
        } catch (t: Throwable) {
            obj.put("succeeded", false)
            obj.put("error", "${t.javaClass.simpleName}: ${t.message}")
            warn("Concurrent test exception: ${t.message}")
        } finally {
            try { sA?.close() } catch (_: Throwable) {}
            try { sB?.close() } catch (_: Throwable) {}
            try { devA?.close() } catch (_: Throwable) {}
            try { devB?.close() } catch (_: Throwable) {}
            try { rA?.close() } catch (_: Throwable) {}
            try { rB?.close() } catch (_: Throwable) {}
            delay(150)
        }
        return obj
    }

    private fun findBestRearFrontPair(conc: JSONObject, backId: String?, frontId: String?): Triple<String, String, Boolean>? {
        val pairs = conc.optJSONArray("pairs")
        if (pairs != null) {
            for (i in 0 until pairs.length()) {
                val p = pairs.getJSONArray(i)
                if (p.length() >= 2) {
                    val a = p.getString(0)
                    val b = p.getString(1)
                    return Triple(a, b, true)
                }
            }
        }
        if (backId != null && frontId != null) {
            return Triple(backId, frontId, false)
        }
        return null
    }

    private fun probeMediaCodecs(): JSONObject {
        val obj = JSONObject()
        val videoEncoders = JSONArray()
        val audioEncoders = JSONArray()
        var hasHwHevc = false
        var hasHwHevcMain10 = false
        var hasHwAvc = false
        var hasHwAv1 = false

        val list = MediaCodecList(MediaCodecList.ALL_CODECS)
        for (info in list.codecInfos) {
            if (!info.isEncoder) continue
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isHardwareAccelerated else !info.name.lowercase().startsWith("omx.google.")
            for (mime in info.supportedTypes) {
                if (mime in listOf(MediaFormat.MIMETYPE_VIDEO_AVC, MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AV1)) {
                    val caps = try { info.getCapabilitiesForType(mime) } catch (_: Throwable) { continue }
                    val vCaps = caps.videoCapabilities
                    val profs = caps.profileLevels.map {
                        when (mime) {
                            MediaFormat.MIMETYPE_VIDEO_HEVC -> FormatHelpers.hevcProfileName(it.profile)
                            MediaFormat.MIMETYPE_VIDEO_AVC -> FormatHelpers.avcProfileName(it.profile)
                            else -> "P_${it.profile}"
                        }
                    }.distinct()
                    if (isHw) {
                        when (mime) {
                            MediaFormat.MIMETYPE_VIDEO_HEVC -> {
                                hasHwHevc = true
                                if (profs.any { it.contains("Main10") }) hasHwHevcMain10 = true
                            }
                            MediaFormat.MIMETYPE_VIDEO_AVC -> hasHwAvc = true
                            MediaFormat.MIMETYPE_VIDEO_AV1 -> hasHwAv1 = true
                        }
                    }
                    videoEncoders.put(JSONObject().apply {
                        put("name", info.name)
                        put("mime", mime)
                        put("isHardware", isHw)
                        put("isVendor", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) info.isVendor else "N/A")
                        put("widths", FormatHelpers.anyToJson(vCaps?.supportedWidths))
                        put("heights", FormatHelpers.anyToJson(vCaps?.supportedHeights))
                        put("bitrateRangeBps", FormatHelpers.anyToJson(vCaps?.bitrateRange))
                        put("fps1080p", try { FormatHelpers.anyToJson(vCaps?.getSupportedFrameRatesFor(1920, 1080)) } catch (_: Throwable) { "unsupported" })
                        put("fps4k", try { FormatHelpers.anyToJson(vCaps?.getSupportedFrameRatesFor(3840, 2160)) } catch (_: Throwable) { "unsupported" })
                        put("profiles", JSONArray(profs))
                        put("colorFormats", JSONArray(caps.colorFormats.toList()))
                    })
                } else if (mime == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    val caps = try { info.getCapabilitiesForType(mime) } catch (_: Throwable) { continue }
                    val aCaps = caps.audioCapabilities
                    audioEncoders.put(JSONObject().apply {
                        put("name", info.name)
                        put("isHardware", isHw)
                        put("bitrateRange", FormatHelpers.anyToJson(aCaps?.bitrateRange))
                        put("maxInputChannels", aCaps?.maxInputChannelCount)
                        put("sampleRates", FormatHelpers.anyToJson(aCaps?.supportedSampleRates))
                    })
                }
            }
        }

        if (hasHwHevcMain10) ok("Hardware HEVC Main10 (10-bit) encoder available!")
        obj.put("hasHardwareHevc", hasHwHevc)
        obj.put("hasHardwareHevcMain10", hasHwHevcMain10)
        obj.put("hasHardwareAvc", hasHwAvc)
        obj.put("hasHardwareAv1", hasHwAv1)
        obj.put("videoEncoders", videoEncoders)
        obj.put("audioEncoders", audioEncoders)
        return obj
    }

    private fun probeCamcorderProfiles(ids: List<String>): JSONObject {
        val obj = JSONObject()
        val qualities = listOf(
            "480P" to CamcorderProfile.QUALITY_480P,
            "720P" to CamcorderProfile.QUALITY_720P,
            "1080P" to CamcorderProfile.QUALITY_1080P,
            "2160P" to CamcorderProfile.QUALITY_2160P,
            "HIGH_SPEED_1080P" to CamcorderProfile.QUALITY_HIGH_SPEED_1080P,
            "HIGH" to CamcorderProfile.QUALITY_HIGH
        )
        for (id in ids) {
            val camArr = JSONArray()
            for ((name, q) in qualities) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        val ep = CamcorderProfile.getAll(id, q)
                        if (ep != null && ep.videoProfiles.isNotEmpty()) {
                            val vp = ep.videoProfiles.first()
                            camArr.put("$name: ${vp.width}x${vp.height}@${vp.frameRate}fps bitrate=${vp.bitrate / 1_000_000}Mbps bitDepth=${vp.bitDepth} profile=${vp.profile}")
                        }
                    } else {
                        val idInt = id.toIntOrNull() ?: continue
                        if (CamcorderProfile.hasProfile(idInt, q)) {
                            @Suppress("DEPRECATION")
                            val cp = CamcorderProfile.get(idInt, q)
                            camArr.put("$name: ${cp.videoFrameWidth}x${cp.videoFrameHeight}@${cp.videoFrameRate}fps bitrate=${cp.videoBitRate / 1_000_000}Mbps")
                        }
                    }
                } catch (_: Throwable) {}
            }
            if (camArr.length() > 0) obj.put("id_$id", camArr)
        }
        return obj
    }

    private fun probeAudio(hasAudioPerm: Boolean): JSONObject {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val obj = JSONObject()
        val unproc = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED)
        obj.put("supportsUnprocessedSource", unproc == "true")
        obj.put("outputSampleRate", am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE))
        obj.put("hasRecordPermission", hasAudioPerm)

        val inputs = JSONArray()
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).forEach { dev ->
            inputs.put(JSONObject().apply {
                put("productName", dev.productName.toString())
                put("type", dev.type)
                put("isSource", dev.isSource)
                put("sampleRates", JSONArray(dev.sampleRates.toList()))
                put("channelCounts", JSONArray(dev.channelCounts.toList()))
            })
        }
        obj.put("inputDevices", inputs)
        return obj
    }

    private fun serializeResultSnapshot(res: CaptureResult): JSONObject = JSONObject().apply {
        put("iso", res.get(CaptureResult.SENSOR_SENSITIVITY))
        put("exposureTimeNs", res.get(CaptureResult.SENSOR_EXPOSURE_TIME))
        put("frameDurationNs", res.get(CaptureResult.SENSOR_FRAME_DURATION))
        put("awbMode", FormatHelpers.awbModeName(res.get(CaptureResult.CONTROL_AWB_MODE) ?: -1))
        put("colorCorrectionMode", FormatHelpers.colorCorrectionModeName(res.get(CaptureResult.COLOR_CORRECTION_MODE) ?: -1))
        put("colorCorrectionGains", FormatHelpers.anyToJson(res.get(CaptureResult.COLOR_CORRECTION_GAINS)))
        put("colorCorrectionTransform", FormatHelpers.anyToJson(res.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)))
        put("neutralColorPoint", FormatHelpers.anyToJson(res.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)))
        put("dynamicBlackLevel", FormatHelpers.anyToJson(res.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)))
        put("noiseReductionMode", FormatHelpers.noiseReductionModeName(res.get(CaptureResult.NOISE_REDUCTION_MODE) ?: -1))
        put("edgeMode", FormatHelpers.edgeModeName(res.get(CaptureResult.EDGE_MODE) ?: -1))
        put("tonemapMode", FormatHelpers.tonemapModeName(res.get(CaptureResult.TONEMAP_MODE) ?: -1))
        put("postRawSensitivityBoost", res.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST))
        put("lensFocalLength", res.get(CaptureResult.LENS_FOCAL_LENGTH)?.toDouble())
        put("lensAperture", res.get(CaptureResult.LENS_APERTURE)?.toDouble())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put("logicalActivePhysicalCameraId", res.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID))
        }
    }

    private fun identityTransform(): ColorSpaceTransform {
        val r0 = Rational(0, 1)
        val r1 = Rational(1, 1)
        return ColorSpaceTransform(arrayOf(r1, r0, r0, r0, r1, r0, r0, r0, r1))
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCameraSuspend(id: String, handler: Handler): CameraDevice? {
        val def = CompletableDeferred<CameraDevice?>()
        try {
            cameraManager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { def.complete(camera) }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    def.complete(null)
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    warn("CameraDevice.onError(id=$id, code=$error)")
                    camera.close()
                    def.complete(null)
                }
            }, handler)
        } catch (t: Throwable) {
            warn("openCamera($id) threw ${t.javaClass.simpleName}: ${t.message}")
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
        } catch (t: Throwable) {
            warn("createCaptureSession(${device.id}) threw ${t.javaClass.simpleName}: ${t.message}")
            def.complete(null)
        }
        return withTimeoutOrNull(4500L) { def.await() }
    }

    private suspend fun captureOneSuspend(
        session: CameraCaptureSession,
        request: CaptureRequest,
        handler: Handler
    ): TotalCaptureResult? {
        val def = CompletableDeferred<TotalCaptureResult?>()
        try {
            session.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, req: CaptureRequest, result: TotalCaptureResult) {
                    def.complete(result)
                }
                override fun onCaptureFailed(s: CameraCaptureSession, req: CaptureRequest, failure: CaptureFailure) {
                    def.complete(null)
                }
            }, handler)
        } catch (t: Throwable) {
            warn("session.capture threw ${t.javaClass.simpleName}: ${t.message}")
            def.complete(null)
        }
        return withTimeoutOrNull(4000L) { def.await() }
    }

    private fun pickSize(sizes: Array<Size>?, targetW: Int, targetH: Int): Size {
        if (sizes.isNullOrEmpty()) return Size(1280, 720)
        sizes.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }
        return sizes.minByOrNull { kotlin.math.abs(it.width * it.height - targetW * targetH) } ?: sizes[0]
    }

    private fun pickLargest(sizes: Array<Size>?): Size? {
        if (sizes.isNullOrEmpty()) return null
        return sizes.maxByOrNull { it.width * it.height }
    }

    private fun jsonArrayToList(arr: JSONArray): List<String> =
        (0 until arr.length()).map { arr.getString(it) }

    private fun levelRank(level: String): Int = when (level) {
        "LEVEL_3" -> 4
        "FULL" -> 3
        "LIMITED" -> 2
        "LEGACY" -> 1
        "EXTERNAL" -> 0
        else -> -1
    }

    private fun countRawLiveSuccess(arr: JSONArray?): Int {
        if (arr == null) return 0
        var c = 0
        for (i in 0 until arr.length()) {
            if (arr.getJSONObject(i).optJSONObject("rawTest")?.optBoolean("captured") == true) c++
        }
        return c
    }

    private fun summarizeIspBypass(arr: JSONArray?): String {
        if (arr == null || arr.length() == 0) return "N/A"
        val first = arr.getJSONObject(0).optJSONObject("ispBypassTest") ?: return "N/A"
        return first.optString("summary", "N/A")
    }

    private fun countTotalExtensions(arr: JSONArray): Int {
        var total = 0
        for (i in 0 until arr.length()) {
            total += arr.getJSONObject(i).optJSONArray("extensions")?.length() ?: 0
        }
        return total
    }
}
