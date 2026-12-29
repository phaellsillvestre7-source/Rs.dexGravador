package com.rs.dexgravador.util

import android.content.Context
import android.graphics.Color
import android.view.Display
import com.rs.dexgravador.model.AudioSourceOption
import com.rs.dexgravador.model.ResolutionPreset
import com.rs.dexgravador.model.ToolbarOrientation

class PreferencesManager(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var resolution: ResolutionPreset
        get() = ResolutionPreset.fromName(prefs.getString(KEY_RESOLUTION, ResolutionPreset.AUTO.name))
        set(value) = prefs.edit().putString(KEY_RESOLUTION, value.name).apply()

    var fps: Int
        get() = prefs.getInt(KEY_FPS, 30)
        set(value) = prefs.edit().putInt(KEY_FPS, value).apply()

    var bitrateMbps: Int
        get() = prefs.getInt(KEY_BITRATE_MBPS, 10)
        set(value) = prefs.edit().putInt(KEY_BITRATE_MBPS, value).apply()

    var audioSource: AudioSourceOption
        get() = AudioSourceOption.fromName(prefs.getString(KEY_AUDIO_SOURCE, AudioSourceOption.MIC.name))
        set(value) = prefs.edit().putString(KEY_AUDIO_SOURCE, value.name).apply()

    var countdownSeconds: Int
        get() = prefs.getInt(KEY_COUNTDOWN, 3)
        set(value) = prefs.edit().putInt(KEY_COUNTDOWN, value).apply()

    var toolbarOrientation: ToolbarOrientation
        get() = ToolbarOrientation.fromName(
            prefs.getString(KEY_TOOLBAR_ORIENTATION, ToolbarOrientation.VERTICAL.name)
        )
        set(value) = prefs.edit().putString(KEY_TOOLBAR_ORIENTATION, value.name).apply()

    var preferredDisplayId: Int
        get() = prefs.getInt(KEY_PREFERRED_DISPLAY_ID, AUTO_DISPLAY_ID)
        set(value) = prefs.edit().putInt(KEY_PREFERRED_DISPLAY_ID, value).apply()

    var brushColor: Int
        get() = prefs.getInt(KEY_BRUSH_COLOR, Color.parseColor("#FF3B5C"))
        set(value) = prefs.edit().putInt(KEY_BRUSH_COLOR, value).apply()

    var strokeWidthPx: Float
        get() = prefs.getFloat(KEY_STROKE_WIDTH, 8f)
        set(value) = prefs.edit().putFloat(KEY_STROKE_WIDTH, value).apply()

    var fillShapes: Boolean
        get() = prefs.getBoolean(KEY_FILL_SHAPES, false)
        set(value) = prefs.edit().putBoolean(KEY_FILL_SHAPES, value).apply()

    var clearDrawingsOnRecordStop: Boolean
        get() = prefs.getBoolean(KEY_CLEAR_ON_STOP, false)
        set(value) = prefs.edit().putBoolean(KEY_CLEAR_ON_STOP, value).apply()

    var lastToolbarX: Int
        get() = prefs.getInt(KEY_TOOLBAR_X, -1)
        set(value) = prefs.edit().putInt(KEY_TOOLBAR_X, value).apply()

    var lastToolbarY: Int
        get() = prefs.getInt(KEY_TOOLBAR_Y, -1)
        set(value) = prefs.edit().putInt(KEY_TOOLBAR_Y, value).apply()

    fun isAutoDisplay(): Boolean = preferredDisplayId == AUTO_DISPLAY_ID

    companion object {
        private const val PREFS_NAME = "rs_dex_gravador_prefs"
        const val AUTO_DISPLAY_ID = -1
        const val DEFAULT_DISPLAY_ID = Display.DEFAULT_DISPLAY

        private const val KEY_RESOLUTION = "resolution"
        private const val KEY_FPS = "fps"
        private const val KEY_BITRATE_MBPS = "bitrate_mbps"
        private const val KEY_AUDIO_SOURCE = "audio_source"
        private const val KEY_COUNTDOWN = "countdown"
        private const val KEY_TOOLBAR_ORIENTATION = "toolbar_orientation"
        private const val KEY_PREFERRED_DISPLAY_ID = "preferred_display_id"
        private const val KEY_BRUSH_COLOR = "brush_color"
        private const val KEY_STROKE_WIDTH = "stroke_width"
        private const val KEY_FILL_SHAPES = "fill_shapes"
        private const val KEY_CLEAR_ON_STOP = "clear_on_stop"
        private const val KEY_TOOLBAR_X = "toolbar_x"
        private const val KEY_TOOLBAR_Y = "toolbar_y"
    }
}
