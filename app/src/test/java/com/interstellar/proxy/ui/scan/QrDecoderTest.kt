package com.interstellar.proxy.ui.scan

import com.google.zxing.BarcodeFormat
import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.QRCodeWriter
import org.junit.Test

/**
 * QR decoding on a synthetic luminance plane: the code itself, the frame
 * crop, and — the part a phone can actually get wrong — the crop mapping
 * under every sensor rotation.
 */
class QrDecoderTest {

    private val payload =
        "clash://install-config?url=https%3A%2F%2Fairport.example.com%2Flink%3Ftoken%3Dabc123&name=Test"

    private val paper: Byte = 230.toByte()
    private val ink: Byte = 20.toByte()

    private val size = 400

    /** White page with the code's modules blown up to [module] px, top-left at (x, y). */
    private fun page(x: Int, y: Int, module: Int = 4): ByteArray {
        val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 0, 0)
        check(x + matrix.width * module < size && y + matrix.height * module < size)
        val page = ByteArray(size * size) { paper }
        for (row in 0 until matrix.height) {
            for (col in 0 until matrix.width) {
                if (!matrix[col, row]) continue
                for (dy in 0 until module) {
                    for (dx in 0 until module) {
                        page[(y + row * module + dy) * size + (x + col * module + dx)] = ink
                    }
                }
            }
        }
        return page
    }

    /** The upright page as the sensor would deliver it, i.e. rotated back by [rotation]. */
    private fun sensorPage(upright: ByteArray, rotation: Int): ByteArray {
        val plane = ByteArray(size * size)
        for (yp in 0 until size) {
            for (xp in 0 until size) {
                val (xu, yu) = when (rotation) {
                    90 -> size - 1 - yp to xp
                    180 -> size - 1 - xp to size - 1 - yp
                    270 -> yp to size - 1 - xp
                    else -> xp to yp
                }
                plane[yp * size + xp] = upright[yu * size + xu]
            }
        }
        return plane
    }

    // the on-screen frame (upright pixels) around a code drawn at (100, 100)
    private val frameLeft = 80f
    private val frameTop = 80f
    private val frameSide = 230f

    @Test
    fun `decodes a code anywhere in an uncropped plane`() {
        check(QrDecoder.decode(page(100, 100), size, size, null) == payload)
        check(QrDecoder.decode(page(210, 200), size, size, null) == payload)
    }

    @Test
    fun `crop is honoured — a code outside it is not read`() {
        val plane = page(100, 100)
        val inside = QrDecoder.Crop(70, 70, 270, 270)
        val elsewhere = QrDecoder.Crop(0, 0, 60, 400)
        check(QrDecoder.decode(plane, size, size, inside) == payload)
        check(QrDecoder.decode(plane, size, size, elsewhere) == null)
    }

    @Test
    fun `crop must fit the plane`() {
        val plane = page(100, 100)
        check(QrDecoder.decode(plane, size, size, QrDecoder.Crop(300, 0, 200, 100)) == null)
        check(QrDecoder.decode(plane, size, size, QrDecoder.Crop(0, -1, 100, 100)) == null)
        check(QrDecoder.decode(plane, size, size, QrDecoder.Crop(0, 0, 0, 100)) == null)
        check(QrDecoder.decode(plane, 100, 100, null) == null)
    }

    @Test
    fun `frame crop follows the code through every display rotation`() {
        for (rotation in listOf(0, 90, 180, 270)) {
            val plane = sensorPage(page(100, 100), rotation)
            val crop = QrDecoder.frameCrop(
                frameLeft, frameTop, frameSide, frameSide,
                viewWidth = size.toFloat(), viewHeight = size.toFloat(),
                planeWidth = size, planeHeight = size, rotationDegrees = rotation, margin = 0f,
            )!!
            check(QrDecoder.decode(plane, size, size, crop) == payload) { "rotation $rotation crop $crop" }

            val away = QrDecoder.frameCrop(
                0f, 0f, 60f, 60f,
                viewWidth = size.toFloat(), viewHeight = size.toFloat(),
                planeWidth = size, planeHeight = size, rotationDegrees = rotation, margin = 0f,
            )!!
            check(QrDecoder.decode(plane, size, size, away) == null) { "rotation $rotation crop $away" }
        }
    }

    @Test
    fun `side-on sensor swaps the plane dimensions`() {
        // upright 300×400 delivered as a 400×300 plane rotated 90°
        val crop = QrDecoder.frameCrop(
            100f, 150f, 100f, 100f,
            viewWidth = 300f, viewHeight = 400f,
            planeWidth = 400, planeHeight = 300, rotationDegrees = 90, margin = 0f,
        )!!
        // a frame centred in the upright image lands centred in the plane
        check(crop == QrDecoder.Crop(150, 100, 100, 100)) { "$crop" }
    }

    @Test
    fun `fill-center offset and scale are applied`() {
        // 200-wide image centred in a 100-wide view: the view starts 50px in
        check(
            QrDecoder.frameCrop(0f, 0f, 100f, 100f, 100f, 200f, 200, 200, 0, margin = 0f) ==
                QrDecoder.Crop(50, 0, 100, 100),
        )
        // 100px image blown up 2x to fill a 200px view
        check(
            QrDecoder.frameCrop(50f, 50f, 100f, 100f, 200f, 200f, 100, 100, 0, margin = 0f) ==
                QrDecoder.Crop(25, 25, 50, 50),
        )
    }

    @Test
    fun `margin widens the crop but never leaves the plane`() {
        check(
            QrDecoder.frameCrop(100f, 100f, 100f, 100f, 400f, 400f, 400, 400, 0, margin = 0.1f) ==
                QrDecoder.Crop(90, 90, 120, 120),
        )
        check(
            QrDecoder.frameCrop(0f, 0f, 400f, 400f, 400f, 400f, 400, 400, 0, margin = 0.1f) ==
                QrDecoder.Crop(0, 0, 400, 400),
        )
    }

    @Test
    fun `degenerate geometry yields no crop`() {
        check(QrDecoder.frameCrop(0f, 0f, 0f, 10f, 400f, 400f, 400, 400, 0) == null)
        check(QrDecoder.frameCrop(0f, 0f, 10f, 10f, 0f, 400f, 400, 400, 0) == null)
        check(QrDecoder.frameCrop(0f, 0f, 10f, 10f, 400f, 400f, 0, 400, 0) == null)
    }
}
