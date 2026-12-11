package org.avanevis.mobile

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object TranscriptExport {
    private val boundary = Regex("""(?<=[.!?؟…])[»”’")\]]*\s+(?=\S)""")

    fun paragraphs(text: String): List<String> = text.lineSequence().map(String::trim)
        .filter(String::isNotEmpty).flatMap { line ->
            sequence {
                var start = 0
                boundary.findAll(line).forEachIndexed { index, match ->
                    if ((index + 1) % 5 == 0) {
                        yield(line.substring(start, match.range.last + 1).trimEnd())
                        start = match.range.last + 1
                    }
                }
                yield(line.substring(start))
            }
        }.toList()

    fun markdown(text: String): String = paragraphs(text).joinToString("\n\n", postfix = "\n")

    fun word(output: OutputStream, text: String, language: Language) {
        ZipOutputStream(output).use { zip ->
            fun add(path: String, xml: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(xml.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            add("[Content_Types].xml", """
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
                  <Default Extension="xml" ContentType="application/xml"/>
                  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                </Types>
            """.trimIndent())
            add("_rels/.rels", """
                <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
                  <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
                </Relationships>
            """.trimIndent())
            add("word/document.xml", buildString {
                append("""<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>""")
                val rtl = language != Language.ENGLISH
                for (paragraph in paragraphs(text)) {
                    append("<w:p><w:pPr>")
                    if (rtl) append("""<w:bidi/><w:jc w:val="right"/>""")
                    append("""</w:pPr><w:r><w:rPr><w:rFonts w:ascii="Vazirmatn" w:hAnsi="Vazirmatn" w:cs="Vazirmatn"/><w:sz w:val="28"/><w:szCs w:val="28"/>""")
                    append("""</w:rPr><w:t xml:space="preserve">""")
                    append(paragraph.replace(Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\uFFFE\\uFFFF]"), "")
                        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
                    append("</w:t></w:r></w:p>")
                }
                append("</w:body></w:document>")
            })
        }
    }
}
