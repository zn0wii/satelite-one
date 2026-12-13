package com.interstellar.proxy.ui.scan

import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlin.math.ceil
import kotlin.math.floor

/**
 * QR decoding over a camera luminance plane. Free of Android types so the
 * decode and the crop geometry run in JVM tests.
 */
internal object QrDecoder {

    /** Axis-aligned region of the Y plane, in plane pixels. */
    data class Crop(val left: Int, val top: Int, val width: Int, val height: Int)

    private val reader = ThreadLocal.withInitial {
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(
                        BarcodeFormat.QR_CODE,
                        BarcodeFormat.DATA_MATRIX,
                        BarcodeFormat.AZTEC,
                    ),
                    DecodeHintType.TRY_HARDER to true,
                ),
            )
        }
    }

    /**
     * [yPlane] is the packed plane — [dataWidth] × [dataHeight] row-major, no
     * stride padding. Only [crop] is searched (null → the whole plane).
     */
    fun decode(yPlane: ByteArray, dataWidth: Int, dataHeight: Int, crop: Crop?): String? {
        val left = crop?.left ?: 0
        val top = crop?.top ?: 0
        val width = crop?.width ?: dataWidth
        val height = crop?.height ?: dataHeight
        if (width <= 0 || height <= 0 || left < 0 || top < 0 ||
            left + width > dataWidth || top + height > dataHeight ||
            yPlane.size < dataWidth.toLong() * dataHeight
        ) {
            return null
        }
        val source = PlanarYUVLuminanceSource(yPlane, dataWidth, dataHeight, left, top, width, height, false)
        val decoder = reader.get()
        return try {
            decoder.decodeWithState(BinaryBitmap(HybridBinarizer(source)))
                ?.text?.trim()?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            // NotFoundException = nothing in this frame, the normal case; anything
            // else is an unreadable symbol — the next frame just retries
            null
        } finally {
            decoder.reset()
        }
    }

    /**
     * Converts the on-screen scan frame to a region of the Y plane so only
     * that area is searched. [rotationDegrees] is the image's display rotation
     * (0/90/180/270); the preview is FILL_CENTER — the upright image cover-
     * scaled and centred in the [viewWidth]×[viewHeight] view. [margin] widens
     * the crop (fraction of the frame) to absorb small preview/analysis
     * field-of-view mismatches.
     */
    fun frameCrop(
        frameLeft: Float,
        frameTop: Float,
        frameWidth: Float,
        frameHeight: Float,
        viewWidth: Float,
        viewHeight: Float,
        planeWidth: Int,
        planeHeight: Int,
        rotationDegrees: Int,
        margin: Float = 0.1f,
    ): Crop? {
        if (frameWidth <= 0f || frameHeight <= 0f || viewWidth <= 0f || viewHeight <= 0f ||
            planeWidth <= 0 || planeHeight <= 0
        ) {
            return null
        }
        val sideways = rotationDegrees % 180 != 0
        val uprightWidth = if (sideways) planeHeight else planeWidth
        val uprightHeight = if (sideways) planeWidth else planeHeight
        val scale = maxOf(viewWidth / uprightWidth, viewHeight / uprightHeight)
        val offsetX = (uprightWidth * scale - viewWidth) / 2f
        val offsetY = (uprightHeight * scale - viewHeight) / 2f
        val growX = frameWidth * margin
        val growY = frameHeight * margin
        // the frame in upright-image pixels
        val left = (frameLeft + offsetX - growX) / scale
        val top = (frameTop + offsetY - growY) / scale
        val right = (frameLeft + offsetX + frameWidth + growX) / scale
        val bottom = (frameTop + offsetY + frameHeight + growY) / scale
        val (x0, y0) = toPlane(left, top, planeWidth, planeHeight, rotationDegrees)
        val (x1, y1) = toPlane(right, bottom, planeWidth, planeHeight, rotationDegrees)
        val cropLeft = floor(minOf(x0, x1)).toInt().coerceIn(0, planeWidth - 1)
        val cropTop = floor(minOf(y0, y1)).toInt().coerceIn(0, planeHeight - 1)
        val cropRight = ceil(maxOf(x0, x1)).toInt().coerceIn(cropLeft + 1, planeWidth)
        val cropBottom = ceil(maxOf(y0, y1)).toInt().coerceIn(cropTop + 1, planeHeight)
        return Crop(cropLeft, cropTop, cropRight - cropLeft, cropBottom - cropTop)
    }

    /** Undoes the display rotation: upright-image point → Y-plane point. */
    private fun toPlane(
        x: Float,
        y: Float,
        planeWidth: Int,
        planeHeight: Int,
        rotationDegrees: Int,
    ): Pair<Float, Float> = when (((rotationDegrees % 360) + 360) % 360) {
        90 -> y to (planeHeight - x)
        180 -> (planeWidth - x) to (planeHeight - y)
        270 -> (planeWidth - y) to x
        else -> x to y
    }
}
