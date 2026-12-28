package org.avanevis.mobile

import android.widget.EditText

/** Configuration changes only. Do not send long transcripts to Binder or save drafts to disk. */
internal data class EditorDraft(
    val form: Form,
    val id: String? = null,
    val field: Field,
    val audio: Field? = null,
    val rowId: Int? = null,
    val option: Int = 0,
    val checked: Boolean = false,
) {
    enum class Form { TRANSCRIPT, RENAME, RECORDING, ROW, SPEAKER, FEEDBACK, SEARCH }

    data class Field(val text: String, val start: Int, val end: Int, val focused: Boolean) {
        constructor(editor: EditText) : this(editor.text.toString(), editor.selectionStart,
            editor.selectionEnd, editor.hasFocus())

        fun restore(editor: EditText) {
            if (editor.text.toString() != text) editor.setText(text)
            if (focused) editor.requestFocus()
            val length = editor.length()
            if (start >= 0 && end >= 0) editor.setSelection(start.coerceAtMost(length), end.coerceAtMost(length))
        }
    }
}
