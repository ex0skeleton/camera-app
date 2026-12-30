package com.truecolor.probe

import android.graphics.ImageFormat
import android.graphics.Rect
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.BlackLevelPattern
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.RggbChannelVector
import android.hardware.camera2.params.TonemapCurve
import android.media.MediaCodecInfo
import android.os.Build
import android.util.Pair
import android.util.Range
import android.util.Rational
import android.util.Size
import android.util.SizeF
import org.json.JSONArray
import org.json.JSONObject

object FormatHelpers {

    fun hardwareLevelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN($level)"
    }

    fun facingName(facing: Int?): String = when (facing) {
        CameraCharacteristics.LENS_FACING_BACK -> "BACK"
        CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
        CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
        else -> "UNKNOWN($facing)"
    }

    fun timestampSourceName(src: Int?): String = when (src) {
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_UNKNOWN -> "UNKNOWN"
        CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "REALTIME"
        else -> "UNKNOWN($src)"
    }

    fun cfaName(cfa: Int?): String = when (cfa) {
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGGB -> "RGGB"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GRBG -> "GRBG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_GBRG -> "GBRG"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_BGGR -> "BGGR"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_RGB -> "RGB"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO -> "MONO"
        CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR -> "NIR"
        else -> "UNKNOWN($cfa)"
    }

    fun capabilityName(cap: Int): String = when (cap) {
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE -> "BACKWARD_COMPATIBLE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR -> "MANUAL_SENSOR"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING -> "MANUAL_POST_PROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW -> "RAW"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING -> "PRIVATE_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS -> "READ_SENSOR_SETTINGS"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE -> "BURST_CAPTURE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING -> "YUV_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT -> "DEPTH_OUTPUT"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO -> "CONSTRAINED_HIGH_SPEED_VIDEO"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING -> "MOTION_TRACKING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA -> "LOGICAL_MULTI_CAMERA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME -> "MONOCHROME"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA -> "SECURE_IMAGE_DATA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA -> "SYSTEM_CAMERA"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING -> "OFFLINE_PROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR -> "ULTRA_HIGH_RESOLUTION_SENSOR"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING -> "REMOSAIC_REPROCESSING"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT -> "DYNAMIC_RANGE_TEN_BIT"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE -> "STREAM_USE_CASE"
        CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES -> "COLOR_SPACE_PROFILES"
        else -> "CAP_$cap"
    }

    fun imageFormatName(format: Int): String = when (format) {
        ImageFormat.JPEG -> "JPEG"
        ImageFormat.YUV_420_888 -> "YUV_420_888"
        ImageFormat.NV21 -> "NV21"
        ImageFormat.YV12 -> "YV12"
        ImageFormat.YUY2 -> "YUY2"
        ImageFormat.RAW_SENSOR -> "RAW_SENSOR"
        ImageFormat.RAW_PRIVATE -> "RAW_PRIVATE"
        ImageFormat.RAW10 -> "RAW10"
        ImageFormat.RAW12 -> "RAW12"
        ImageFormat.DEPTH16 -> "DEPTH16"
        ImageFormat.DEPTH_POINT_CLOUD -> "DEPTH_POINT_CLOUD"
        ImageFormat.DEPTH_JPEG -> "DEPTH_JPEG"
        ImageFormat.PRIVATE -> "PRIVATE"
        ImageFormat.HEIC -> "HEIC"
        ImageFormat.YCBCR_P010 -> "YCBCR_P010(10BIT)"
        ImageFormat.JPEG_R -> "JPEG_R(ULTRA_HDR)"
        else -> when (format) {
            1768253795 -> "DEPTH_JPEG"
            4098 -> "RAW_DEPTH"
            4099 -> "RAW_DEPTH10"
            1212500294 -> "HEIC"
            34 -> "PRIVATE"
            54 -> "YCBCR_P010(10BIT)"
            4101 -> "JPEG_R(ULTRA_HDR)"
            else -> "FMT_$format"
        }
    }

    fun noiseReductionModeName(mode: Int): String = when (mode) {
        CameraMetadata.NOISE_REDUCTION_MODE_OFF -> "OFF"
        CameraMetadata.NOISE_REDUCTION_MODE_FAST -> "FAST"
        CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.NOISE_REDUCTION_MODE_MINIMAL -> "MINIMAL"
        CameraMetadata.NOISE_REDUCTION_MODE_ZERO_SHUTTER_LAG -> "ZSL"
        else -> "NR_$mode"
    }

    fun edgeModeName(mode: Int): String = when (mode) {
        CameraMetadata.EDGE_MODE_OFF -> "OFF"
        CameraMetadata.EDGE_MODE_FAST -> "FAST"
        CameraMetadata.EDGE_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.EDGE_MODE_ZERO_SHUTTER_LAG -> "ZSL"
        else -> "EDGE_$mode"
    }

    fun tonemapModeName(mode: Int): String = when (mode) {
        CameraMetadata.TONEMAP_MODE_CONTRAST_CURVE -> "CONTRAST_CURVE"
        CameraMetadata.TONEMAP_MODE_FAST -> "FAST"
        CameraMetadata.TONEMAP_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        CameraMetadata.TONEMAP_MODE_GAMMA_VALUE -> "GAMMA_VALUE"
        CameraMetadata.TONEMAP_MODE_PRESET_CURVE -> "PRESET_CURVE"
        else -> "TONEMAP_$mode"
    }

    fun awbModeName(mode: Int): String = when (mode) {
        CameraMetadata.CONTROL_AWB_MODE_OFF -> "OFF"
        CameraMetadata.CONTROL_AWB_MODE_AUTO -> "AUTO"
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT -> "INCANDESCENT"
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT -> "FLUORESCENT"
        CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT -> "WARM_FLUORESCENT"
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT -> "DAYLIGHT"
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT -> "CLOUDY_DAYLIGHT"
        CameraMetadata.CONTROL_AWB_MODE_TWILIGHT -> "TWILIGHT"
        CameraMetadata.CONTROL_AWB_MODE_SHADE -> "SHADE"
        else -> "AWB_$mode"
    }

    fun videoStabModeName(mode: Int): String = when (mode) {
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF -> "OFF"
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON -> "ON"
        CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION -> "PREVIEW_STAB"
        else -> "VSTAB_$mode"
    }

    fun oisModeName(mode: Int): String = when (mode) {
        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF -> "OFF"
        CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON -> "ON"
        else -> "OIS_$mode"
    }

    fun shadingModeName(mode: Int): String = when (mode) {
        CameraMetadata.SHADING_MODE_OFF -> "OFF"
        CameraMetadata.SHADING_MODE_FAST -> "FAST"
        CameraMetadata.SHADING_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        else -> "SHADING_$mode"
    }

    fun hotPixelModeName(mode: Int): String = when (mode) {
        CameraMetadata.HOT_PIXEL_MODE_OFF -> "OFF"
        CameraMetadata.HOT_PIXEL_MODE_FAST -> "FAST"
        CameraMetadata.HOT_PIXEL_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        else -> "HOTPIXEL_$mode"
    }

    fun colorCorrectionModeName(mode: Int): String = when (mode) {
        CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX -> "TRANSFORM_MATRIX"
        CameraMetadata.COLOR_CORRECTION_MODE_FAST -> "FAST"
        CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        else -> "CC_$mode"
    }

    fun colorCorrectionAberrationName(mode: Int): String = when (mode) {
        CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_OFF -> "OFF"
        CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_FAST -> "FAST"
        CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY -> "HIGH_QUALITY"
        else -> "ABERR_$mode"
    }

    fun extensionName(ext: Int): String = when (ext) {
        CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "AUTOMATIC"
        CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "FACE_RETOUCH"
        CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
        CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
        CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
        else -> "EXT_$ext"
    }

    fun hevcProfileName(profile: Int): String = when (profile) {
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain -> "HEVCProfileMain"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 -> "HEVCProfileMain10"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 -> "HEVCProfileMain10HDR10"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus -> "HEVCProfileMain10HDR10Plus"
        MediaCodecInfo.CodecProfileLevel.HEVCProfileMainStill -> "HEVCProfileMainStill"
        else -> "HEVC_PROFILE_$profile"
    }

    fun avcProfileName(profile: Int): String = when (profile) {
        MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline -> "Baseline"
        MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline -> "ConstrainedBaseline"
        MediaCodecInfo.CodecProfileLevel.AVCProfileMain -> "Main"
        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh -> "High"
        MediaCodecInfo.CodecProfileLevel.AVCProfileHigh10 -> "High10"
        MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedHigh -> "ConstrainedHigh"
        else -> "AVC_PROFILE_$profile"
    }

    fun dynamicRangeProfileName(profile: Long): String = when (profile) {
        1L -> "STANDARD"
        2L -> "HLG10"
        4L -> "HDR10"
        8L -> "HDR10_PLUS"
        16L -> "DOLBY_VISION_10B_HDR_REF"
        32L -> "DOLBY_VISION_10B_HDR_REF_PO"
        64L -> "DOLBY_VISION_10B_HDR_OEM"
        128L -> "DOLBY_VISION_10B_HDR_OEM_PO"
        256L -> "DOLBY_VISION_8B_HDR_REF"
        512L -> "DOLBY_VISION_8B_HDR_REF_PO"
        1024L -> "DOLBY_VISION_8B_HDR_OEM"
        2048L -> "DOLBY_VISION_8B_HDR_OEM_PO"
        else -> "DR_0x${profile.toString(16)}"
    }

    fun focusCalibrationName(cal: Int?): String = when (cal) {
        CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_UNCALIBRATED -> "UNCALIBRATED"
        CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_APPROXIMATE -> "APPROXIMATE"
        CameraMetadata.LENS_INFO_FOCUS_DISTANCE_CALIBRATION_CALIBRATED -> "CALIBRATED"
        else -> "UNKNOWN($cal)"
    }

    fun syncTypeName(sync: Int?): String = when (sync) {
        CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_APPROXIMATE -> "APPROXIMATE"
        CameraMetadata.LOGICAL_MULTI_CAMERA_SENSOR_SYNC_TYPE_CALIBRATED -> "CALIBRATED"
        else -> "UNKNOWN($sync)"
    }

    fun illuminantName(ill: Int?): String = when (ill) {
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> "DAYLIGHT"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> "FLUORESCENT"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> "TUNGSTEN"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> "FLASH"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> "FINE_WEATHER"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> "CLOUDY_WEATHER"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> "SHADE"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> "D55"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> "D65"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> "D75"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> "D50"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A -> "STANDARD_A"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> "STANDARD_B"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> "STANDARD_C"
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT -> "COOL_WHITE_FLUORESCENT"
        else -> if (ill == null) "null" else "ILL_$ill"
    }

    fun thermalStatusName(status: Int): String = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        when (status) {
            0 -> "NONE"
            1 -> "LIGHT"
            2 -> "MODERATE"
            3 -> "SEVERE"
            4 -> "CRITICAL"
            5 -> "EMERGENCY"
            6 -> "SHUTDOWN"
            else -> "STATUS_$status"
        }
    } else "N/A"

    fun anyToJson(value: Any?): Any {
        return when (value) {
            null -> JSONObject.NULL
            is Boolean, is Int, is Long, is String -> value
            is Float -> if (value.isFinite()) value.toDouble() else value.toString()
            is Double -> if (value.isFinite()) value else value.toString()
            is Byte -> value.toInt()
            is Short -> value.toInt()
            is Rational -> "${value.numerator}/${value.denominator} (${if (value.denominator != 0) "%.4f".format(value.toDouble()) else "NaN"})"
            is Size -> "${value.width}x${value.height}"
            is SizeF -> "${value.width}x${value.height}"
            is Rect -> "[${value.left},${value.top},${value.right},${value.bottom}] (${value.width()}x${value.height()})"
            is Range<*> -> "[${anyToJson(value.lower)}, ${anyToJson(value.upper)}]"
            is Pair<*, *> -> JSONObject().put("first", anyToJson(value.first)).put("second", anyToJson(value.second))
            is RggbChannelVector -> JSONObject()
                .put("r", value.red.toDouble())
                .put("gEven", value.greenEven.toDouble())
                .put("gOdd", value.greenOdd.toDouble())
                .put("b", value.blue.toDouble())
            is ColorSpaceTransform -> {
                val arr = JSONArray()
                for (row in 0..2) {
                    val rowArr = JSONArray()
                    for (col in 0..2) {
                        rowArr.put(anyToJson(value.getElement(col, row)))
                    }
                    arr.put(rowArr)
                }
                arr
            }
            is BlackLevelPattern -> {
                val arr = JSONArray()
                for (r in 0..1) {
                    for (c in 0..1) {
                        arr.put(value.getOffsetForIndex(c, r))
                    }
                }
                arr
            }
            is TonemapCurve -> JSONObject()
                .put("redPoints", value.getPointCount(TonemapCurve.CHANNEL_RED))
                .put("greenPoints", value.getPointCount(TonemapCurve.CHANNEL_GREEN))
                .put("bluePoints", value.getPointCount(TonemapCurve.CHANNEL_BLUE))
            is IntArray -> JSONArray().also { arr -> value.take(256).forEach { arr.put(it) }; if (value.size > 256) arr.put("...(${value.size} total)") }
            is LongArray -> JSONArray().also { arr -> value.take(128).forEach { arr.put(it) }; if (value.size > 128) arr.put("...(${value.size} total)") }
            is FloatArray -> JSONArray().also { arr -> value.take(128).forEach { arr.put(if (it.isFinite()) it.toDouble() else it.toString()) }; if (value.size > 128) arr.put("...(${value.size} total)") }
            is DoubleArray -> JSONArray().also { arr -> value.take(128).forEach { arr.put(if (it.isFinite()) it else it.toString()) }; if (value.size > 128) arr.put("...(${value.size} total)") }
            is ByteArray -> if (value.size <= 64) {
                value.joinToString(" ") { "%02x".format(it) }
            } else {
                "ByteArray(${value.size} bytes) head=${value.take(32).joinToString(" ") { "%02x".format(it) }}"
            }
            is Array<*> -> JSONArray().also { arr -> value.take(128).forEach { arr.put(anyToJson(it)) }; if (value.size > 128) arr.put("...(${value.size} total)") }
            is Collection<*> -> JSONArray().also { arr -> value.take(256).forEach { arr.put(anyToJson(it)) }; if (value.size > 256) arr.put("...(${value.size} total)") }
            else -> value.toString()
        }
    }
}
