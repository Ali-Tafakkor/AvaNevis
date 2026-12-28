package org.avanevis.mobile

import android.content.Context
import android.net.Uri
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream

/** Shared destination policy for the system's Create Document picker. */
internal object DocumentOutput {
    fun open(context: Context, target: Uri): OutputStream {
        if (target.scheme != "content" || target.authority.isNullOrBlank() ||
            target.authority == context.packageName + ".audio") throw SecurityException()
        return openWith { mode -> context.contentResolver.openOutputStream(target, mode) }
    }

    // Some providers only implement "w". Never retry a write, a close or a permission error.
    internal fun openWith(open: (String) -> OutputStream?): OutputStream {
        val stream = try {
            open("wt")
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: FileNotFoundException) {
            null
        } catch (_: UnsupportedOperationException) {
            null
        }
        return stream ?: open("w") ?: throw IOException("No writable stream")
    }
}
