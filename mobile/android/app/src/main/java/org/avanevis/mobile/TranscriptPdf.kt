package org.avanevis.mobile

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextDirectionHeuristics
import android.text.TextPaint
import java.io.OutputStream

object TranscriptPdf {
    fun write(context: Context, output: OutputStream, title: String, text: String) {
        val font = context.resources.getFont(R.font.vazirmatn)
        val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(font, Typeface.BOLD)
            textSize = 17f
            color = Color.rgb(8, 26, 35)
        }
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = font
            textSize = 13f
            color = Color.rgb(8, 26, 35)
        }
        val heading = layout(title.ifBlank { "آوانویس" }.take(240), titlePaint)
        val body = layout(text, textPaint)
        val document = PdfDocument()
        try {
            var line = 0
            var pageNumber = 1
            while (line < body.lineCount) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(WIDTH, HEIGHT, pageNumber).create())
                val canvas = page.canvas
                val bodyTop = if (pageNumber == 1) {
                    canvas.save()
                    canvas.translate(MARGIN.toFloat(), MARGIN.toFloat())
                    heading.draw(canvas)
                    canvas.restore()
                    MARGIN + heading.height + 16
                } else MARGIN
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
            document.writeTo(output)
        } finally {
            document.close()
        }
    }

    private fun layout(text: String, paint: TextPaint): StaticLayout = StaticLayout.Builder.obtain(text, 0, text.length, paint, WIDTH - MARGIN * 2)
        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
        .setTextDirection(TextDirectionHeuristics.FIRSTSTRONG_RTL)
        .setLineSpacing(3f, 1f)
        .setIncludePad(true)
        .build()

    private const val WIDTH = 595
    private const val HEIGHT = 842
    private const val MARGIN = 48
}
