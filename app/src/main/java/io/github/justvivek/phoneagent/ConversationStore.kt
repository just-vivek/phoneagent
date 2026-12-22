// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import android.content.Context
import org.json.JSONObject
import java.io.File

/** First line of Claude's last reply, without Markdown symbols, for the chat list. */
fun previewText(text: String): String =
    text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
        .replace(Regex("[*_`#>]"), "").removePrefix("- ").trim().take(90)

/** Preview for chats saved before previews were stored: taken from their last reply. */
private fun previewOf(o: JSONObject): String {
    val items = o.optJSONArray("items") ?: return ""
    for (i in items.length() - 1 downTo 0) {
        val it = items.optJSONObject(i) ?: continue
        if (it.optString("t") == "assistant") return previewText(it.optString("text"))
    }
    return ""
}

/** One row in the chat history list. */
data class ConversationMeta(val id: String, val title: String, val updated: Long, val preview: String = "")

/**
 * Saves each conversation as a JSON file in the app's private storage.
 * Files are written to a temporary name and then renamed, so a conversation
 * is never left half-written if the app is closed mid-save.
 */
class ConversationStore(context: Context) {

    private val dir = File(context.filesDir, "conversations").apply { mkdirs() }

    private fun file(id: String) = File(dir, "$id.json")

    fun list(): List<ConversationMeta> =
        (dir.listFiles() ?: emptyArray())
            .filter { it.extension == "json" }
            .mapNotNull { f ->
                runCatching { JSONObject(f.readText()) }.getOrNull()?.let {
                    ConversationMeta(it.getString("id"), it.optString("title", "Chat"), it.optLong("updated"),
                        it.optString("preview", previewOf(it)))
                }
            }
            .sortedByDescending { it.updated }

    fun load(id: String): JSONObject? = runCatching { JSONObject(file(id).readText()) }.getOrNull()

    fun save(conversation: JSONObject) {
        val target = file(conversation.getString("id"))
        val tmp = File(dir, target.name + ".tmp")
        tmp.writeText(conversation.toString())
        tmp.renameTo(target)
    }

    fun delete(id: String) {
        file(id).delete()
    }
}
