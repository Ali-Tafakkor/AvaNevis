package org.avanevis.mobile

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.zip.ZipInputStream
import javax.xml.parsers.DocumentBuilderFactory

class TranscriptExportInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun paragraphBreaksAndConversationTimingSurviveExport() {
        val sentences = "One. Two. Three! Four? Five…» Six.\r\n\n  متن دوم  "
        assertEquals("One. Two. Three! Four? Five…»\n\nSix.\n\nمتن دوم\n", TranscriptExport.markdown(sentences))
        val conversation = Conversation(mapOf(0 to "لیلا", 1 to "سارا"), emptyList(), listOf(
            Conversation.Row(0, 0.0, 0.5, "سلام", 0, false, 0),
            Conversation.Row(1, 1.1, 2.0, "خوبی؟", 1, false, 0),
            Conversation.Row(2, 65.5, 68.5, "Yes!", null, false, 0),
        ), listOf(0 to 1))
        val plain = conversation.text(false)
        assertTrue(plain.startsWith("سارا — سلام خوبی؟\n"))
        val timed = TranscriptExport.markdown(conversation.text(true))
        assertTrue(timed.startsWith("[00:00:00.0] سارا — سلام\n\n[00:00:01.1] سارا — خوبی؟"))
        assertTrue(timed.contains("[00:01:05.5]"))
        assertFalse(timed.contains("لیلا"))
    }

    @Test
    fun wordIsWellFormedWithRtlEnglishSymbolsAndControlCharacters() {
        val sample = "متن <۱> & <۲> 🎙\u0001\u0000\uFFFF\nA > B"
        for (language in Language.entries) {
            val out = ByteArrayOutputStream()
            TranscriptExport.word(out, sample, language)
            val parts = mutableSetOf<String>()
            ZipInputStream(out.toByteArray().inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    parts.add(entry.name)
                    val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                        .parse(zip.readBytes().inputStream())
                    if (entry.name == "word/document.xml") {
                        assertEquals(if (language == Language.ENGLISH) 0 else 2, doc.getElementsByTagName("w:bidi").length)
                        val text = doc.getElementsByTagName("w:t")
                        assertEquals(2, text.length)
                        assertEquals("متن <۱> & <۲> 🎙", text.item(0).textContent)
                        assertEquals("A > B", text.item(1).textContent)
                    }
                }
            }
            assertEquals(setOf("[Content_Types].xml", "_rels/.rels", "word/document.xml"), parts)
        }
    }

    @Test
    fun mixedSpeakerNamesDoNotChangeThePdfMargin() {
        val file = File.createTempFile("mixed-speakers-", ".pdf", context.cacheDir)
        try {
            for (language in Language.entries) {
                val speaker = if (language == Language.ENGLISH) "لیلا — Hello" else "Sara — سلام"
                file.outputStream().use { TranscriptPdf.write(context, it, "[00:00:00.0] $speaker", language) }
                PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)).use { renderer ->
                    renderer.openPage(0).use { page ->
                        val image = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        try {
                            image.eraseColor(Color.WHITE)
                            page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pixels = IntArray(page.width * 150)
                            image.getPixels(pixels, 0, page.width, 0, 0, page.width, 150)
                            val ink = pixels.indices.filter { Color.red(pixels[it]) < 190 }
                            assertTrue(ink.isNotEmpty())
                            assertTrue(ink.all { (it % page.width < page.width / 2) == (language == Language.ENGLISH) })
                        } finally {
                            image.recycle()
                        }
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun longPdfRendersInkOnEachPageAndClosesAllDescriptors() {
        val file = File.createTempFile("export-", ".pdf", context.cacheDir)
        try {
            val source = (1..80).joinToString("\n") { "گزارش شمارهٔ $it از آزمایش خروجی · English · سطر عربي" }
            file.outputStream().use { TranscriptPdf.write(context, it, source) }
            val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            PdfRenderer(descriptor).use { renderer ->
                assertTrue(renderer.pageCount >= 2)
                for (index in 0 until renderer.pageCount) {
                    renderer.openPage(index).use { page ->
                        assertEquals(595, page.width)
                        assertEquals(842, page.height)
                        val image = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
                        try {
                            image.eraseColor(Color.WHITE)
                            page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val pixels = IntArray(page.width * page.height)
                            image.getPixels(pixels, 0, page.width, 0, 0, page.width, page.height)
                            assertTrue("Empty page $index", pixels.count { Color.red(it) < 190 } > 30)
                            assertTrue(pixels.take(32 * page.width).all { it == Color.WHITE })
                        } finally {
                            image.recycle()
                        }
                    }
                }
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun exportPropagatesWriteFailures() {
        val broken = object : OutputStream() {
            override fun write(value: Int): Unit = throw IOException("full")
        }
        assertTrue(runCatching { TranscriptExport.word(broken, "متن", Language.PERSIAN) }.isFailure)
        val error = runCatching { TranscriptPdf.write(context, broken, "متن") }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals("full", error?.message)
        var written = 0
        val partial = object : OutputStream() {
            override fun write(value: Int) {
                if (written == 100) throw IOException("disconnect")
                written++
            }
        }
        val second = runCatching { TranscriptPdf.write(context, partial, "test") }.exceptionOrNull()
        assertEquals(100, written)
        assertEquals("disconnect", second?.message)
    }
}
