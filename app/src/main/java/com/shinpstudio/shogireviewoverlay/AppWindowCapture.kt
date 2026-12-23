package com.shinpstudio.shogireviewoverlay

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.os.Handler

/** Owns only the selected application's frames. All callers run on the capture handler. */
internal class AppWindowCapture(
    private val display: VirtualDisplay,
    private val handler: Handler,
    private val density: Int,
    private val displaySize: () -> Size,
    private val onAvailabilityChanged: (Availability) -> Unit,
    private val onFrame: () -> Unit,
) : AutoCloseable {
    data class Size(val width: Int, val height: Int)

    enum class Availability {
        WAITING, HIDDEN, WINDOWED, READY;

        companion object {
            fun forWindow(window: Size?, screen: Size, visible: Boolean): Availability =
                when {
                    window == null -> WAITING
                    !visible -> HIDDEN
                    window != screen -> WINDOWED
                    else -> READY
                }
        }
    }

    private var visible = false
    private var window: Size? = null
    private var surfaceSize = displaySize()
    private var reader = CaptureLease.own(createReader(surfaceSize))
    var availability = Availability.WAITING
        private set

    // The spare has never been connected. Its queue cannot contain a pre-press frame.
    private var spare: ImageReader? = null
    private val prepareSpare = Runnable {
        if (availability == Availability.READY && spare == null) {
            // Optional. If allocation fails, requestFreshFrame will try synchronously.
            spare = try { createReader(surfaceSize) } catch (_: Exception) { null }
        }
    }

    private fun discardSpare() {
        handler.removeCallbacks(prepareSpare)
        spare?.close()
        spare = null
    }

    var latestFrame: CaptureLease<Image>? = null
        private set

    init {
        try {
            display.surface = reader.get().surface
        } catch (error: Exception) {
            reader.close()
            throw error
        }
    }

    fun onResize(width: Int, height: Int) {
        window = Size(width, height)
        reconcile()
    }

    fun onVisibilityChanged(isVisible: Boolean) {
        visible = isVisible
        reconcile()
    }

    private fun reconcile() {
        val screen = displaySize()
        val next = Availability.forWindow(window, screen, visible)
        // Matching sizes are needed to reuse the on-screen board and hand frames.
        // The projection callback supplies dimensions and cannot locate a split-screen task.
        val replaceSurface = next == Availability.READY && screen != surfaceSize
        if (next == availability && !replaceSurface) return
        discardSpare()
        releaseFrame()
        if (replaceSurface) {
            val replacement = createReader(screen)
            try {
                display.surface = null
                display.resize(screen.width, screen.height, density)
                display.surface = replacement.surface
            } catch (error: Exception) {
                replacement.close()
                throw error
            }
            reader.close()
            reader = CaptureLease.own(replacement)
            surfaceSize = screen
        }
        availability = next
        if (next == Availability.READY) handler.post(prepareSpare)
        onAvailabilityChanged(next)
    }

    // A retained image (and even the old reader's queue) may predate the press.
    // Keep the same MediaProjection and VirtualDisplay. Only the new surface can
    // supply the requested image, including when a static position is redrawn.
    fun requestFreshFrame() {
        check(availability == Availability.READY)
        val replacement = spare ?: createReader(surfaceSize)
        spare = null
        try {
            display.surface = replacement.surface
        } catch (error: Exception) {
            replacement.close()
            throw error
        }
        val previous = reader
        reader = CaptureLease.own(replacement)
        releaseFrame()
        previous.close()
        handler.removeCallbacks(prepareSpare)
        handler.post(prepareSpare)
    }

    private fun createReader(size: Size): ImageReader =
        ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 4).apply {
            // Keep two slots for acquireLatestImage even while a worker copies a
            // previous frame and the handler holds the latest static board.
            setOnImageAvailableListener({ source ->
                if (!reader.owns(source)) return@setOnImageAvailableListener
                val frame = try { source.acquireLatestImage() } catch (_: IllegalStateException) { null }
                    ?: return@setOnImageAvailableListener
                if (availability != Availability.READY) {
                    frame.close()
                    return@setOnImageAvailableListener
                }
                releaseFrame()
                latestFrame = reader.child(frame)
                onFrame()
            }, handler)
        }

    private fun releaseFrame() {
        latestFrame?.close()
        latestFrame = null
    }

    override fun close() {
        discardSpare()
        releaseFrame()
        reader.close()
    }
}

internal fun imageBitmap(image: Image): Bitmap {
    val p = image.planes[0]
    val raw = Bitmap.createBitmap(p.rowStride / p.pixelStride, image.height, Bitmap.Config.ARGB_8888)
    try {
        raw.copyPixelsFromBuffer(p.buffer.duplicate())
        val result = Bitmap.createBitmap(raw, 0, 0, image.width, image.height)
        if (result !== raw) raw.recycle()
        return result
    } catch (e: Exception) { raw.recycle(); throw e }
}
