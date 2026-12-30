package com.camwiz.probe.camera

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build

/**
 * Discovers standard + hidden/auxiliary lenses (such as Nothing Phone 3a IDs 2=UW, 3=2x Tele)
 * and resolves whether Rear+Front concurrent streaming is supported for zero-gap video swaps.
 */
class LensCatalog(private val cameraManager: CameraManager) {

    val lenses: List<CameraLens>
    val rearLenses: List<CameraLens>
    val frontLens: CameraLens?
    val defaultRearLens: CameraLens?
    val concurrentRearFrontPair: Pair<CameraLens, CameraLens>?

    init {
        val discoveredIds = linkedSetOf<String>()
        runCatching { discoveredIds.addAll(cameraManager.cameraIdList) }
        // Probe hidden/aux IDs (catches Nothing Phone 3a ID 2=UW, ID 3=Tele)
        for (candidate in 0..10) {
            val id = candidate.toString()
            if (id in discoveredIds) continue
            try {
                cameraManager.getCameraCharacteristics(id)
                discoveredIds.add(id)
            } catch (_: Throwable) {
            }
        }

        val physicalOnly = mutableListOf<CameraLens>()
        val logicalIds = mutableSetOf<String>()

        for (id in discoveredIds) {
            val chars = runCatching { cameraManager.getCameraCharacteristics(id) }.getOrNull() ?: continue
            val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
            if (caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA)) {
                logicalIds.add(id)
                continue // Prefer direct physical IDs (0, 1, 2, 3) for crisp per-lens color & RAW control
            }
            val facing = chars.get(CameraCharacteristics.LENS_FACING) ?: continue
            if (facing != CameraCharacteristics.LENS_FACING_BACK && facing != CameraCharacteristics.LENS_FACING_FRONT) {
                continue
            }
            val focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
            val orient = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val supportsRaw = map?.outputFormats?.contains(ImageFormat.RAW_SENSOR) == true
            val maxZoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.upper ?: 4f
            } else {
                chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 4f
            }

            physicalOnly.add(
                CameraLens(
                    id = id,
                    label = "", // assigned below after sorting by focal length
                    isFront = facing == CameraCharacteristics.LENS_FACING_FRONT,
                    focalLengthMm = focal,
                    sensorOrientation = orient,
                    supportsRaw = supportsRaw,
                    maxZoom = maxZoom.coerceAtLeast(1f)
                )
            )
        }

        // Deduplicate & sort rear lenses by focal length (UW -> Main -> Tele)
        val rawRear = physicalOnly.filter { !it.isFront }.sortedBy { it.focalLengthMm }
        val labeledRear = mutableListOf<CameraLens>()
        val mainRear = rawRear.firstOrNull { it.id == "0" }
            ?: rawRear.minByOrNull { kotlin.math.abs(it.focalLengthMm - 5.5f) }
            ?: rawRear.firstOrNull()

        for (lens in rawRear) {
            val label = when {
                mainRear != null && lens.id == mainRear.id -> "1x"
                mainRear != null && lens.focalLengthMm < mainRear.focalLengthMm * 0.7f -> "0.6x"
                mainRear != null && lens.focalLengthMm > mainRear.focalLengthMm * 1.15f -> {
                    val ratio = lens.focalLengthMm / mainRear.focalLengthMm
                    if (ratio >= 1.8f && ratio <= 2.4f) "2x" else "%.1fx".format(ratio)
                }
                else -> "${lens.id}"
            }
            if (labeledRear.none { it.label == label }) {
                labeledRear.add(lens.copy(label = label))
            }
        }

        rearLenses = labeledRear
        defaultRearLens = labeledRear.firstOrNull { it.label == "1x" } ?: labeledRear.firstOrNull()
        frontLens = physicalOnly.firstOrNull { it.isFront }?.copy(label = "Front")

        lenses = buildList {
            addAll(rearLenses)
            frontLens?.let { add(it) }
        }

        // Resolve concurrent Rear+Front pair for zero-gap instant swap
        var pair: Pair<CameraLens, CameraLens>? = null
        val rearDef = defaultRearLens
        val frontDef = frontLens
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && rearDef != null && frontDef != null) {
            runCatching {
                val sets = cameraManager.concurrentCameraIds
                for (set in sets) {
                    if (set.contains(rearDef.id) && set.contains(frontDef.id)) {
                        pair = rearDef to frontDef
                        break
                    }
                }
                if (pair == null) {
                    for (set in sets) {
                        val r = rearLenses.firstOrNull { it.id in set }
                        val f = frontDef.takeIf { it.id in set }
                        if (r != null && f != null) {
                            pair = r to f
                            break
                        }
                    }
                }
            }
        }
        concurrentRearFrontPair = pair
    }

    fun findById(id: String): CameraLens? = lenses.firstOrNull { it.id == id }
    fun findByLabel(label: String): CameraLens? = lenses.firstOrNull { it.label == label }
}
