package org.avanevis.mobile

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import java.io.IOException
import java.io.OutputStream

object TranscriptPdf {
    fun write(context: Context, output: OutputStream, text: String, language: Language = Language.PERSIAN) {
        val font = context.resources.getFont(R.font.vazirmatn)
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = font
            textSize = 13f
            color = Color.rgb(8, 26, 35)
        }
        val body = layout(TranscriptExport.markdown(text).trimEnd(), textPaint, language)
        val document = PdfDocument()
        try {
            var line = 0
            var pageNumber = 1
            while (line < body.lineCount) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, pageNumber).create())
                val canvas = page.canvas
                val bodyTop = MARGIN
                val first = body.getLineTop(line)
                var end = line + 1
                while (end < body.lineCount && body.getLineBottom(end) - first < HEIGHT - bodyTop - MARGIN) end++
                canvas.save()
                canvas.clipRect(MARGIN, bodyTop, WIDTH - MARGIN, bodyTop + body.getLineBottom(end - 1) - first)
                canvas.translate(MARGIN.toFloat(), (bodyTop - first).toFloat())
                body.draw(canvas)
                canvas.restore()
                document.finishPage(page)
                line = end
                pageNumber++
            }
            // Some Android PDF writers log and swallow exceptions from the destination.
            // Remember the first failure without buffering a second copy of the document.
            var failure: Exception? = null
            var wroteBytes = false
            val checked = object : OutputStream() {
                override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

                override fun write(bytes: ByteArray, offset: Int, length: Int) {
                    if (failure != null || length == 0) return
                    try {
                        output.write(bytes, offset, length)
                        wroteBytes = true
                    } catch (error: Exception) {
                        failure = error
                    }
                }
            }
            document.writeTo(checked)
            failure?.let { throw it }
            if (!wroteBytes) throw IOException("Empty PDF")
            output.flush()
        } finally {
            document.close()
        }
    }

    // The first strong character may be an English speaker name in a Persian conversation.
    private fun layout(text: String, paint: TextPaint, language: Language): StaticLayout =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, WIDTH - MARGIN * 2)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setTextDirection(if (language == Language.ENGLISH) TextDirectionHeuristics.LTR else TextDirectionHeuristics.RTL)
            .setLineSpacing(3f, 1f)
            .setIncludePad(true)
            .build()

    private const val WIDTH = 595
    private const val HEIGHT = 842
    private const val MARGIN = 48
}
