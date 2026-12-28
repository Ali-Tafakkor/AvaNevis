package org.avanevis.mobile

import android.util.JsonReader
import android.util.JsonToken
import android.util.MalformedJsonException
import org.json.JSONArray
import org.json.JSONObject
import java.io.EOFException
import java.io.FilterReader
import java.io.InputStream

/** GitHub also returns release notes, author profiles and assets for other platforms.
 * Skip them as we read, keeping only the metadata needed to select an APK. */
internal object ReleaseFeed {
    private const val MAX_CHARS = 4 * 1024 * 1024
    private fun invalid(): Nothing = throw UpdateCheckFailure("invalid_response", 200)

    fun read(input: InputStream): JSONArray {
        val source = object : FilterReader(input.reader(Charsets.UTF_8)) {
            private var total = 0
            override fun read(buffer: CharArray, offset: Int, length: Int): Int {
                val count = super.read(buffer, offset, length)
                if (count > 0) total += count
                if (total > MAX_CHARS) invalid()
                return count
            }
        }
        return try {
            JsonReader(source).use { reader ->
                val feed = JSONArray()
                reader.beginArray()
                var count = 0
                while (reader.hasNext()) {
                    if (++count > 100) invalid()
                    if (reader.peek() != JsonToken.BEGIN_OBJECT) reader.skipValue()
                    else release(reader)?.let(feed::put)
                }
                reader.endArray()
                if (reader.peek() != JsonToken.END_DOCUMENT || (count > 0 && feed.length() == 0)) invalid()
                feed
            }
        } catch (_: EOFException) {
            invalid()
        } catch (_: MalformedJsonException) {
            invalid()
        } catch (_: IllegalStateException) {
            invalid()
        }
    }

    private fun release(reader: JsonReader): JSONObject? {
        val item = JSONObject()
        reader.beginObject()
        while (reader.hasNext()) {
            val name = reader.nextName()
            when {
                name == "tag_name" && reader.peek() == JsonToken.STRING -> item.put(name, reader.nextString())
                name == "draft" || name == "prerelease" -> {
                    if (reader.peek() == JsonToken.BOOLEAN) item.put(name, reader.nextBoolean())
                    else { reader.skipValue(); item.put(name, true) }
                }
                name == "assets" && reader.peek() == JsonToken.BEGIN_ARRAY -> item.put(name, assets(reader))
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return item.takeIf { it.optString("tag_name").isNotBlank() }
    }

    private fun assets(reader: JsonReader): JSONArray {
        val assets = JSONArray()
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() != JsonToken.BEGIN_OBJECT) {
                reader.skipValue()
                continue
            }
            val item = JSONObject()
            reader.beginObject()
            while (reader.hasNext()) {
                val name = reader.nextName()
                when (name) {
                    "name", "state", "digest", "browser_download_url" ->
                        if (reader.peek() == JsonToken.STRING) item.put(name, reader.nextString()) else reader.skipValue()
                    "size" -> if (reader.peek() == JsonToken.NUMBER) {
                        reader.nextString().toLongOrNull()?.let { item.put(name, it) }
                    } else reader.skipValue()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            if (item.optString("name").endsWith("-Android-arm64.apk")) {
                if (assets.length() >= 100) invalid()
                assets.put(item)
            }
        }
        reader.endArray()
        return assets
    }
}
