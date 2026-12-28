package org.avanevis.mobile

/** Per-dialog state. The original recording and the exported files can have different formats. */
internal class ResultNames(audioTitle: String?, textTitle: String) {
    val audio = audioTitle?.let(::stem)
    var transcript = stem(textTitle)
        private set
    var linked = audio == transcript
        private set

    fun unlink() { linked = false }

    fun audioChanged(value: String): String? {
        if (!linked) return null
        transcript = stem(value)
        return transcript
    }

    fun transcriptChanged(value: String) {
        // A mirrored setText also triggers the watcher. Only a different edit breaks the link.
        if (value != transcript) linked = false
        transcript = value
    }

    companion object {
        // Keep dots in titles such as "جلسه 1.2". Old labels can include multiple suffixes.
        private val extensions = Regex(
            "(?i)(?:\\.(?:wav|wave|mp3|m4a|aac|flac|ogg|oga|opus|amr|wma|aiff?|caf|m4b|mp4|m4v|mov|webm|mkv|avi|3gp|3gpp|mpeg|mpg|wmv|txt|docx?|md|pdf|srt|vtt))+$"
        )

        fun stem(value: String) = value.replace(extensions, "")
    }
}
