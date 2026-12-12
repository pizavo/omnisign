package cz.pizavo.omnisign.ui.platform

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.Canvas
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo
import java.awt.image.BufferedImage

/**
 * How many pixels of a rendered page [toPageBitmap] copies at a time: a million, which its three buffers for the copy
 * hold in four megabytes each.
 */
private const val PAGE_STRIP_PIXELS: Int = 1 shl 20

/**
 * The alpha of an opaque pixel, `0xFF`.
 */
private const val OPAQUE_ALPHA: Byte = -1

/**
 * This rendered page as a bitmap Compose can draw, its pixels copied into the bitmap's memory a strip of rows at a
 * time. Besides the page and the bitmap, no more than [stripPixels] pixels are held on the way, where a PNG encoded
 * on the heap and decoded again took seconds for a large page and several times its memory.
 *
 * The bitmap is opaque, as a page rendered on white is: the alpha of each pixel is taken to be full.
 *
 * @param stripPixels How many pixels to copy at a time; a strip holds one row at least.
 * @return The page as a bitmap, its pixels no longer changed.
 * @throws IllegalStateException when the memory for the bitmap cannot be had, or a strip cannot be copied into it.
 */
internal fun BufferedImage.toPageBitmap(stripPixels: Int = PAGE_STRIP_PIXELS): ImageBitmap {
	/**
	 * The layout of [rows] rows of the page: four bytes a pixel in the order blue, green, red, alpha, which a
	 * little-endian copy of a pixel in `0xAARRGGBB` gives, all opaque.
	 */
	fun layout(rows: Int): ImageInfo = ImageInfo(width, rows, ColorType.BGRA_8888, ColorAlphaType.OPAQUE)

	val rowsAtATime = (stripPixels / width).coerceAtLeast(1)
	val argb = IntArray(width * rowsAtATime)
	val bgra = ByteArray(argb.size * Int.SIZE_BYTES)
	val bitmap = Bitmap()
	check(bitmap.allocPixels(layout(height))) { "There is no memory for a page of $width by $height pixels" }
	Canvas(bitmap).use { canvas ->
		Bitmap().use { strip ->
			for (top in 0 until height step rowsAtATime) {
				val rows = minOf(rowsAtATime, height - top)
				getRGB(0, top, width, rows, argb, 0, width)
				for (pixel in 0 until width * rows) {
					val color = argb[pixel]
					bgra[pixel * Int.SIZE_BYTES] = color.toByte()
					bgra[pixel * Int.SIZE_BYTES + 1] = (color shr 8).toByte()
					bgra[pixel * Int.SIZE_BYTES + 2] = (color shr 16).toByte()
					bgra[pixel * Int.SIZE_BYTES + 3] = OPAQUE_ALPHA
				}
				check(strip.installPixels(layout(rows), bgra, width * Int.SIZE_BYTES)) { "A strip could not be copied" }
				check(canvas.writePixels(strip, 0, top)) { "A strip could not be written into the page" }
			}
		}
	}
	return bitmap.setImmutable().asComposeImageBitmap()
}
