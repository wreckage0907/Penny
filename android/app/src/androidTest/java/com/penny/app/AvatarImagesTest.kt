package com.penny.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.ExifInterface
import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Backend slice B5: the picked photo becomes an upright, avatar-sized JPEG. */
class AvatarImagesTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun file(name: String, width: Int, height: Int, format: Bitmap.CompressFormat): File {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 90, 70)) }
        return File(context.cacheDir, name).apply { outputStream().use { bitmap.compress(format, 90, it) } }
    }

    private fun decoded(bytes: ByteArray) = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)

    private fun isJpeg(bytes: ByteArray) =
        bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()

    @Test
    fun aLargePhotoShrinksToTheAvatarSizeKeepingItsShape() {
        val photo = file("big.jpg", 4000, 3000, Bitmap.CompressFormat.JPEG)
        val bytes = AvatarImages.avatarJpeg(context, Uri.fromFile(photo))
        assertTrue(isJpeg(bytes))
        val out = decoded(bytes)
        assertEquals(AvatarImages.MAX_SIDE, out.width)
        assertEquals(480, out.height)
        assertTrue("${bytes.size} bytes", bytes.size < 1024 * 1024)
    }

    @Test
    fun aSidewaysPhotoComesOutUpright() {
        val photo = file("sideways.jpg", 1200, 600, Bitmap.CompressFormat.JPEG)
        ExifInterface(photo.path).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val out = decoded(AvatarImages.avatarJpeg(context, Uri.fromFile(photo)))
        assertEquals(320, out.width)
        assertEquals(640, out.height)
    }

    @Test
    fun aSmallPngIsNeverEnlargedAndStillBecomesAJpeg() {
        val png = file("small.png", 300, 200, Bitmap.CompressFormat.PNG)
        val bytes = AvatarImages.avatarJpeg(context, Uri.fromFile(png))
        assertTrue(isJpeg(bytes))
        val out = decoded(bytes)
        assertEquals(300, out.width)
        assertEquals(200, out.height)
    }

    @Test
    fun somethingThatIsNotAnImageThrows() {
        val text = File(context.cacheDir, "note.txt").apply { writeText("not a picture") }
        assertThrows(IOException::class.java) { AvatarImages.avatarJpeg(context, Uri.fromFile(text)) }
        assertThrows(IOException::class.java) { AvatarImages.avatarJpeg(context, Uri.fromFile(File(context.cacheDir, "missing.jpg"))) }
    }
}
