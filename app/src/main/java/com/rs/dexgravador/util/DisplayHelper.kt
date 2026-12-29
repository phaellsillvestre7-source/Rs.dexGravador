package com.rs.dexgravador.util

import android.content.Context
import android.hardware.display.DisplayManager
import android.os.Build
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import com.rs.dexgravador.model.DisplayTarget
import com.rs.dexgravador.model.ResolutionPreset
import kotlin.math.min
import kotlin.math.roundToInt

object DisplayHelper {

    /**
     * Lists all connected displays, prioritizing external/Samsung DeX displays.
     */
    fun getAvailableDisplays(context: Context): List<DisplayTarget> {
        val dm = context.getSystemService(DisplayManager::class.java) ?: return emptyList()
        return dm.displays
            .filter { it.state != Display.STATE_OFF || it.displayId == Display.DEFAULT_DISPLAY }
            .map { display ->
                val (w, h, dpi) = getRealDisplaySize(context, display)
                val isExternal = display.displayId != Display.DEFAULT_DISPLAY
                DisplayTarget(
                    displayId = display.displayId,
                    name = display.name ?: if (isExternal) "Display externo" else "Tela principal",
                    width = w,
                    height = h,
                    densityDpi = dpi,
                    isExternal = isExternal
                )
            }
            .sortedWith(compareByDescending<DisplayTarget> { it.isExternal }.thenBy { it.displayId })
    }

    /**
     * Detects whether a Samsung DeX or external desktop display is currently connected.
     */
    fun findDexDisplay(context: Context): DisplayTarget? {
        val displays = getAvailableDisplays(context)
        return displays.firstOrNull { target ->
            target.isExternal && (
                target.name.contains("dex", ignoreCase = true) ||
                    target.name.contains("desktop", ignoreCase = true) ||
                    target.name.contains("hdmi", ignoreCase = true) ||
                    target.name.contains("external", ignoreCase = true) ||
                    target.isExternal
                )
        }
    }

    /**
     * Resolves the best Display object based on user preference (auto-picks DeX if connected).
     */
    fun resolveTargetDisplay(context: Context, preferredDisplayId: Int): Display {
        val dm = context.getSystemService(DisplayManager::class.java)
        val displays = dm?.displays.orEmpty()

        if (preferredDisplayId != PreferencesManager.AUTO_DISPLAY_ID) {
            displays.firstOrNull { it.displayId == preferredDisplayId }?.let { return it }
        }

        // Auto mode: prefer external / DeX display if available
        displays.firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }?.let { return it }

        // Fallback to default display
        return dm?.getDisplay(Display.DEFAULT_DISPLAY)
            ?: displays.first()
    }

    /**
     * Creates a Context bound to the given display so WindowManager overlays attach to DeX directly.
     */
    fun createDisplayContextSafe(context: Context, display: Display): Context {
        return context.createDisplayContext(display)
    }

    fun getRealDisplaySize(context: Context, display: Display): Triple<Int, Int, Int> {
        val displayContext = context.createDisplayContext(display)
        val wm = displayContext.getSystemService(WindowManager::class.java)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            val bounds = wm.maximumWindowMetrics.bounds
            val dpi = displayContext.resources.configuration.densityDpi.takeIf { it > 0 }
                ?: DisplayMetrics.DENSITY_HIGH
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), dpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            Triple(
                metrics.widthPixels.coerceAtLeast(1),
                metrics.heightPixels.coerceAtLeast(1),
                metrics.densityDpi.takeIf { it > 0 } ?: DisplayMetrics.DENSITY_HIGH
            )
        }
    }

    /**
     * Checks if Samsung DeX desktop mode appears active (either via external display or UI configuration).
     */
    fun isDexModeActive(context: Context): Boolean {
        if (findDexDisplay(context) != null) return true
        return try {
            val config = context.resources.configuration
            val semDesktopModeEnabled = config.javaClass.getField("semDesktopModeEnabled")
            val enabledValue = config.javaClass.getField("SEM_DESKTOP_MODE_ENABLED")
            semDesktopModeEnabled.getInt(config) == enabledValue.getInt(null)
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Computes encoder-safe video dimensions (even width/height, preserving aspect ratio).
     * Pure Kotlin so it is directly unit-testable.
     */
    fun computeEncoderDimensions(
        screenWidth: Int,
        screenHeight: Int,
        preset: ResolutionPreset
    ): Pair<Int, Int> {
        val safeW = screenWidth.coerceAtLeast(2)
        val safeH = screenHeight.coerceAtLeast(2)

        val shortSide = min(safeW, safeH)
        val maxShort = when (preset) {
            ResolutionPreset.AUTO -> min(shortSide, 1440) // cap at 1440p for hardware encoder stability
            ResolutionPreset.HD_720 -> 720
            ResolutionPreset.FHD_1080 -> 1080
            ResolutionPreset.QHD_1440 -> 1440
        }

        val scale = if (shortSide > maxShort) {
            maxShort.toDouble() / shortSide.toDouble()
        } else {
            1.0
        }

        var targetW = (safeW * scale).roundToInt()
        var targetH = (safeH * scale).roundToInt()

        // Ensure even dimensions required by H.264 / AVC encoders
        targetW = (targetW / 2) * 2
        targetH = (targetH / 2) * 2

        return targetW.coerceAtLeast(2) to targetH.coerceAtLeast(2)
    }

    /**
     * Returns a sensible bitrate cap for the chosen resolution and FPS.
     */
    fun recommendedBitrateBps(userMbps: Int): Int =
        userMbps.coerceIn(2, 32) * 1_000_000
}
