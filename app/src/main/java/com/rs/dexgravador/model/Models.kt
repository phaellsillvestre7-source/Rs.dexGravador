package com.rs.dexgravador.model

import android.net.Uri

enum class DrawingTool(val labelPt: String) {
    POINTER("Cursor"),
    BRUSH("Pincel"),
    HIGHLIGHTER("Marca-texto"),
    ARROW("Seta"),
    LINE("Linha"),
    CIRCLE("Círculo"),
    RECTANGLE("Retângulo"),
    TEXT("Texto"),
    LASER("Laser"),
    ERASER("Borracha");

    val isShapeTool: Boolean
        get() = this == CIRCLE || this == RECTANGLE

    val isDrawMode: Boolean
        get() = this != POINTER
}

enum class ResolutionPreset(val label: String, val maxShortSide: Int) {
    AUTO("Automática (Tela)", 0),
    HD_720("720p HD", 720),
    FHD_1080("1080p Full HD", 1080),
    QHD_1440("1440p QHD", 1440);

    companion object {
        fun fromName(name: String?): ResolutionPreset =
            entries.firstOrNull { it.name == name } ?: AUTO
    }
}

enum class AudioSourceOption(val labelPt: String, val needsMicPermission: Boolean) {
    NONE("Sem áudio", false),
    MIC("Microfone", true),
    INTERNAL("Áudio interno", false),
    BOTH("Interno + Microfone", true);

    companion object {
        fun fromName(name: String?): AudioSourceOption =
            entries.firstOrNull { it.name == name } ?: MIC
    }
}

enum class ToolbarOrientation {
    VERTICAL,
    HORIZONTAL;

    fun toggled(): ToolbarOrientation =
        if (this == VERTICAL) HORIZONTAL else VERTICAL

    companion object {
        fun fromName(name: String?): ToolbarOrientation =
            entries.firstOrNull { it.name == name } ?: VERTICAL
    }
}

enum class RecordingPhase {
    IDLE,
    COUNTDOWN,
    RECORDING,
    PAUSED
}

data class DisplayTarget(
    val displayId: Int,
    val name: String,
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val isExternal: Boolean
) {
    val label: String
        get() = if (isExternal) {
            "Samsung DeX / Monitor ($width×$height)"
        } else {
            "Tela do dispositivo ($width×$height)"
        }
}

data class SavedRecording(
    val id: Long,
    val uri: Uri,
    val displayName: String,
    val durationMs: Long,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val dateAddedSec: Long
)

data class VideoConfig(
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val fps: Int,
    val bitrateBps: Int,
    val audioSource: AudioSourceOption
)
