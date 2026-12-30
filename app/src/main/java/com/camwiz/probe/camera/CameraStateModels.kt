package com.camwiz.probe.camera

import android.net.Uri

enum class CaptureMode {
    PHOTO,
    VIDEO
}

enum class ProcessingMode(val label: String) {
    CLEAN("CLEAN"),
    AUTO("AUTO")
}

enum class PhotoFormat(val label: String) {
    JPG("JPG"),
    RAW_PLUS_JPG("RAW+JPG"),
    RAW("DNG")
}

enum class VideoCodec(val mime: String, val label: String) {
    HEVC("video/hevc", "HEVC"),
    AVC("video/avc", "H.264")
}

data class CameraLens(
    val id: String,
    val label: String,
    val isFront: Boolean,
    val focalLengthMm: Float,
    val sensorOrientation: Int,
    val supportsRaw: Boolean,
    val maxZoom: Float
)

data class RecordingConfig(
    val codec: VideoCodec = VideoCodec.HEVC,
    val bitrateMbps: Int = 30,
    val fps: Int = 30,
    val useUnprocessedAudio: Boolean = true,
    val mirrorFrontVideo: Boolean = false
)

data class CameraUiState(
    val mode: CaptureMode = CaptureMode.PHOTO,
    val processingMode: ProcessingMode = ProcessingMode.CLEAN,
    val photoFormat: PhotoFormat = PhotoFormat.RAW_PLUS_JPG,
    val activeLensLabel: String = "1x",
    val isFrontActive: Boolean = false,
    val isRecording: Boolean = false,
    val isBusy: Boolean = false,
    val isConcurrentActive: Boolean = false,
    val zoomRatio: Float = 1.0f,
    val recordingElapsedSec: Long = 0L,
    val statusText: String = "",
    val lastMediaUri: Uri? = null,
    val lastMediaIsVideo: Boolean = false,
    val recordingConfig: RecordingConfig = RecordingConfig(),
    val swapModeBadge: String = ""
)
