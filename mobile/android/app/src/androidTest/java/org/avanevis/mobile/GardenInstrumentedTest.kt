package org.avanevis.mobile

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class GardenInstrumentedTest {
    @Test
    fun backgroundCoversResizedWindowsWithoutStretchingOrBlanks() {
        val resources = InstrumentationRegistry.getInstrumentation().targetContext.resources
        for (light in listOf(false, true)) {
            val drawable = GardenBackground(resources, light)
            for ((width, height) in listOf(160 to 400, 180 to 390, 240 to 320, 256 to 256, 320 to 240, 450 to 180)) {
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, width, height)
                drawable.draw(Canvas(bitmap))
                val samples = mutableSetOf<Int>()
                for (i in 0..24) for (j in 0..24) {
                    val color = bitmap.getPixel(i * (width - 1) / 24, j * (height - 1) / 24)
                    assertEquals(255, Color.alpha(color))
                    assertEquals(light, Color.green(color) > 128)
                    samples.add(color)
                }
                assertTrue(samples.size > 10)
                bitmap.recycle()
            }
        }
    }
}
