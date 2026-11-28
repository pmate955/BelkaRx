package hu.ha8mz.belkarx

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * The WEFAX image as it is received: grayscale lines (one byte per pixel) appended at the bottom.
 *
 * - Pinch to zoom, from the view width (fit) up to [MAX_PIXEL_SCALE] screen pixels per image pixel;
 *   double tap toggles between fit and a close-up. Zoomed in, the image can be dragged sideways.
 * - The view follows the newest line while scrolled to the bottom; dragged up, it stays put.
 * - Long press reports the touched (line, fraction of the line) through [onLineStartPicked]:
 *   used to set the left edge of the image by hand.
 *
 * The lines are kept in tiles of [TILE_ROWS] lines, each an ALPHA_8 bitmap drawn in white over
 * black (1 byte per pixel; small tiles also stay under the GPU texture size limits).
 */
class WefaxImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Long press: line index and position within the line (0..1). */
    var onLineStartPicked: ((line: Int, fraction: Float) -> Unit)? = null

    var imageWidth = 0
        private set
    var lineCount = 0
        private set

    private val tiles = mutableListOf<ByteArray>()
    private val bitmaps = mutableListOf<Bitmap?>()
    private val dirtyTiles = mutableSetOf<Int>()
    private var tileBuffer: ByteArray? = null

    private var zoom = 1f        // 1 = fit to the view width
    private var keepLines = 0    // lines of the previous rendering, while it is being redrawn
    private var following = true
    private var scrollPosY = 0f  // top of the view, in view pixels of the scaled image
    private var scrollPosX = 0f
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply { color = Color.WHITE }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x80FFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 14f * resources.displayMetrics.scaledDensity
    }
    private val matrix = Matrix()

    var hint = "No image yet"
        set(value) {
            if (field == value) return
            field = value
            if (lineCount == 0) invalidate()
        }

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            scrollPosY += dy
            scrollPosX += dx
            clampScroll()
            following = scrollPosY >= maxScrollY() - 1f
            parent?.requestDisallowInterceptTouchEvent(true)
            invalidate()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (imageWidth <= 0) return false
            // Fit <-> close-up (1:1 pixels, or 2x if the image is narrower than the view).
            zoomAround(if (zoom > 1.01f) 1f else max(2f, 1f / fitScale()), e.x, e.y)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (imageWidth <= 0 || lineCount == 0) return
            val s = scale()
            val line = ((e.y + scrollPosY) / s).toInt()
            val x = (e.x + scrollPosX) / s
            if (line < 0 || line >= lineCount || x < 0f || x >= imageWidth) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLineStartPicked?.invoke(line, x / imageWidth)
        }
    })

    private val scaleGestures = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            if (imageWidth <= 0) return false
            zoomAround(zoom * detector.scaleFactor, detector.focusX, detector.focusY)
            parent?.requestDisallowInterceptTouchEvent(true)
            return true
        }
    })

    /** Sets the zoom, keeping the image point under (x, y) in place. */
    private fun zoomAround(newZoom: Float, x: Float, y: Float) {
        val oldScale = scale()
        val imageX = (x + scrollPosX) / oldScale
        val imageY = (y + scrollPosY) / oldScale
        zoom = newZoom.coerceIn(1f, maxZoom())
        val newScale = scale()
        scrollPosX = imageX * newScale - x
        scrollPosY = imageY * newScale - y
        clampScroll()
        following = scrollPosY >= maxScrollY() - 1f
        invalidate()
    }

    /**
     * Drops the image; the next lines have [width] pixels. With [keepView] (the same image
     * rendered again with other settings) the zoom and the scroll position stay.
     */
    fun reset(width: Int, keepView: Boolean = false) {
        if (keepView && width == imageWidth) {
            keepLines = max(keepLines, lineCount)
        } else {
            keepLines = 0
            zoom = 1f
            following = true
            scrollPosY = 0f
            scrollPosX = 0f
        }
        imageWidth = width
        lineCount = 0
        tiles.clear()
        bitmaps.forEach { it?.recycle() }
        bitmaps.clear()
        dirtyTiles.clear()
        tileBuffer = null
        invalidate()
    }

    /** Appends [count] lines of [imageWidth] bytes from [data]. */
    fun appendLines(data: ByteArray, count: Int) {
        if (imageWidth <= 0 || count <= 0) return
        for (k in 0 until count) {
            val tileIndex = lineCount / TILE_ROWS
            while (tiles.size <= tileIndex) {
                tiles.add(ByteArray(imageWidth * TILE_ROWS))
                bitmaps.add(null)
            }
            System.arraycopy(data, k * imageWidth, tiles[tileIndex], (lineCount % TILE_ROWS) * imageWidth, imageWidth)
            dirtyTiles.add(tileIndex)
            lineCount++
        }
        if (lineCount >= keepLines) keepLines = 0
        if (following) scrollPosY = maxScrollY()
        invalidate()
    }

    /**
     * Snapshot of the current image as a PNG writer that may run on another thread: lines added
     * (or a reset) after this call do not change what it writes.
     */
    fun pngWriter(): (OutputStream) -> Unit {
        val width = imageWidth
        val height = lineCount
        val tiles = this.tiles.toList()  // the arrays of written lines are never changed again
        return { out -> writePng(out, width, height, tiles) }
    }

    private fun writePng(out: OutputStream, width: Int, height: Int, tiles: List<ByteArray>) {
        val data = DataOutputStream(out)
        data.write(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10))
        val header = ByteArrayOutputStream()
        DataOutputStream(header).apply {
            writeInt(width)
            writeInt(height)
            writeByte(8)  // bit depth
            writeByte(0)  // grayscale
            writeByte(0)  // deflate
            writeByte(0)  // adaptive filtering
            writeByte(0)  // no interlace
        }
        writeChunk(data, "IHDR", header.toByteArray())
        val compressed = ByteArrayOutputStream()
        DeflaterOutputStream(compressed, Deflater(Deflater.BEST_COMPRESSION)).use { z ->
            val row = ByteArray(width + 1)  // filter type 0 (none) + pixels
            for (line in 0 until height) {
                System.arraycopy(tiles[line / TILE_ROWS], (line % TILE_ROWS) * width, row, 1, width)
                z.write(row)
            }
        }
        writeChunk(data, "IDAT", compressed.toByteArray())
        writeChunk(data, "IEND", ByteArray(0))
        data.flush()
    }

    private fun writeChunk(out: DataOutputStream, type: String, body: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        out.writeInt(body.size)
        out.write(typeBytes)
        out.write(body)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(body)
        out.writeInt(crc.value.toInt())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val scaled = scaleGestures.onTouchEvent(event)
        val handled = gestures.onTouchEvent(event)
        return scaled || handled || super.onTouchEvent(event)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (following) scrollPosY = maxScrollY()
        clampScroll()
    }

    private fun fitScale(): Float = if (imageWidth <= 0 || width <= 0) 1f else width.toFloat() / imageWidth

    private fun maxZoom(): Float = max(1f, MAX_PIXEL_SCALE / fitScale())

    private fun scale(): Float = fitScale() * zoom

    // While an image is drawn again, keep the old extent so the scroll position is not lost.
    private fun maxScrollY(): Float = max(0f, max(lineCount, keepLines) * scale() - height)

    private fun clampScroll() {
        scrollPosY = scrollPosY.coerceIn(0f, maxScrollY())
        scrollPosX = scrollPosX.coerceIn(0f, max(0f, imageWidth * scale() - width))
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        if (lineCount == 0 || imageWidth <= 0) {
            canvas.drawText(hint, width / 2f, height / 2f, hintPaint)
            return
        }
        uploadDirtyTiles()
        clampScroll()
        val s = scale()
        val tileHeight = TILE_ROWS * s
        val first = max(0, (scrollPosY / tileHeight).toInt())
        val last = min(bitmaps.lastIndex, ((scrollPosY + height) / tileHeight).toInt())
        for (index in first..last) {
            val bitmap = bitmaps[index] ?: continue
            // Only the written lines of the newest tile.
            val rows = min(TILE_ROWS, lineCount - index * TILE_ROWS)
            if (rows <= 0) continue
            canvas.save()
            canvas.clipRect(0f, index * tileHeight - scrollPosY, width.toFloat(), (index * TILE_ROWS + rows) * s - scrollPosY)
            matrix.setScale(s, s)
            matrix.postTranslate(-scrollPosX, index * tileHeight - scrollPosY)
            canvas.drawBitmap(bitmap, matrix, paint)
            canvas.restore()
        }
    }

    private fun uploadDirtyTiles() {
        if (dirtyTiles.isEmpty()) return
        for (index in dirtyTiles) {
            val bitmap = bitmaps[index] ?: Bitmap.createBitmap(imageWidth, TILE_ROWS, Bitmap.Config.ALPHA_8).also {
                bitmaps[index] = it
            }
            val rowBytes = bitmap.rowBytes
            val source = tiles[index]
            if (rowBytes == imageWidth) {
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(source))
            } else {
                // Rows padded in the bitmap: copy line by line.
                val buffer = tileBuffer?.takeIf { it.size == rowBytes * TILE_ROWS } ?: ByteArray(rowBytes * TILE_ROWS).also {
                    tileBuffer = it
                }
                for (row in 0 until TILE_ROWS) {
                    System.arraycopy(source, row * imageWidth, buffer, row * rowBytes, imageWidth)
                }
                bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(buffer))
            }
        }
        dirtyTiles.clear()
    }

    companion object {
        const val TILE_ROWS = 256
        const val MAX_PIXEL_SCALE = 4f  // most zoom: screen pixels per image pixel
    }
}
