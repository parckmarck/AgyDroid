package io.evanescia.agydroid

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import io.evanescia.agydroid.core.device.DeviceController.WindowBounds
import io.evanescia.agydroid.core.device.DisplayScaler
import org.junit.Assert.*
import org.junit.Test

class BitmapMaskTest {
    @Test fun bitmapEncoderMasksWindowAndOverlayBeforeReturningWebp() {
        val scaler = DisplayScaler()
        val source = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val frame = scaler.transcodeBitmapScreenshotInMemory(source, targetLongEdgePx = 800, commitViewport = false,
            visibleBounds = WindowBounds(100,0,1600,800), occludingBounds = listOf(WindowBounds(600,200,800,400)))
        assertNull(scaler.latestViewport)
        assertTrue(source.isRecycled)
        val decoded = BitmapFactory.decodeByteArray(frame.webpBytes, 0, frame.webpBytes.size)
        try {
            assertEquals(800, decoded.width)
            assertTrue(Color.red(decoded.getPixel(20,100)) < 8)
            assertTrue(Color.red(decoded.getPixel(350,150)) < 8)
            assertTrue(Color.red(decoded.getPixel(500,150)) > 245)
        } finally { decoded.recycle() }
    }
}
