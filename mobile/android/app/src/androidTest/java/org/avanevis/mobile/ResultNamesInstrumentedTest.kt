package org.avanevis.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ResultNamesInstrumentedTest {
    @Test
    fun legacyAndImportedTitlesHaveOneSuffixOnlyAtExport() {
        for (ext in listOf("WAV", "mp3", "m4a", "webm", "OpUs", "mp4", "wav.MP3")) {
            val source = "جلسه 1.2.$ext"
            val names = ResultNames(source, source)
            assertEquals("جلسه 1.2", names.audio)
            assertEquals("جلسه 1.2", names.transcript)
            assertEquals("جلسه 1.2.mp3", AudioExport.fileName(source, "mp3"))
            assertEquals("جلسه 1.2.wav", AudioExport.fileName(source, "wav"))
            assertEquals("جلسه 1.2.m4a", AudioExport.fileName(source, "m4a"))
            assertEquals("جلسه 1.2.txt", AudioExport.fileName(names.transcript, "txt"))
        }
    }

    @Test
    fun mirroredUpdatesStayLinkedUntilTheFirstIndependentEdit() {
        val names = ResultNames("ضبط زنده", "ضبط زنده")
        for (typed in listOf("", "ن", "نام ", "نام ۲", "جلسه 1.2", "meeting.v2", "اجتماع اليوم")) {
            assertEquals(typed, names.audioChanged(typed))
            names.transcriptChanged(typed) // Android also calls the watcher for setText().
        }
        assertEquals("یادداشت", names.audioChanged("یادداشت.WAV"))
        names.transcriptChanged("خلاصه")
        assertNull(names.audioChanged("صدای بعدی"))
        names.transcriptChanged("صدای بعدی")
        assertNull(names.audioChanged("تغییر دوباره"))
        assertEquals("صدای بعدی", names.transcript)
    }

    @Test
    fun reopeningPreservesIndependentTitlesAndTextOnlyResults() {
        val names = ResultNames("interview.2.WAV", "summary.1.pdf")
        assertEquals("interview.2", names.audio)
        assertEquals("summary.1", names.transcript)
        assertNull(names.audioChanged("part two"))
        assertEquals("summary.1", names.transcript)
        val textOnly = ResultNames(null, "meeting.WAV")
        assertNull(textOnly.audio)
        assertEquals("meeting", textOnly.transcript)
        assertNull(textOnly.audioChanged("other"))
    }
}
