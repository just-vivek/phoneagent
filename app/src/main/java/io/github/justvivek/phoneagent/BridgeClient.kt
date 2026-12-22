// Copyright 2026 Vivek
// SPDX-License-Identifier: Apache-2.0

package io.github.justvivek.phoneagent

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Talks to the bridge on this phone's loopback address. All calls block: run them off the main thread. */
class BridgeClient(private val token: String, port: Int = 8765) {

    private val base = "http://127.0.0.1:$port"

    private fun open(path: String, method: String, readTimeoutMs: Int): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 3000
            readTimeout = readTimeoutMs
            setRequestProperty("X-Token", token)
            setRequestProperty("Content-Type", "application/json")
        }

    /** HTTP status and JSON body. */
    fun get(path: String, readTimeoutMs: Int = 20_000): Pair<Int, JSONObject> {
        val c = open(path, "GET", readTimeoutMs)
        try {
            return c.responseCode to readJson(c)
        } finally {
            c.disconnect()
        }
    }

    fun post(path: String, body: JSONObject = JSONObject(), readTimeoutMs: Int = 30_000): Pair<Int, JSONObject> {
        val c = open(path, "POST", readTimeoutMs)
        try {
            c.doOutput = true
            c.outputStream.use { it.write(body.toString().toByteArray()) }
            return c.responseCode to readJson(c)
        } finally {
            c.disconnect()
        }
    }

    /** Streams a local file to the bridge, which stores it in the conversation's attachment folder. */
    fun upload(conversation: String, name: String, file: java.io.File): Pair<Int, JSONObject> {
        val query = "conversation=" + java.net.URLEncoder.encode(conversation, "UTF-8") +
            "&name=" + java.net.URLEncoder.encode(name, "UTF-8")
        val c = open("/upload?$query", "POST", 120_000)
        try {
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/octet-stream")
            c.setFixedLengthStreamingMode(file.length())
            file.inputStream().use { input -> c.outputStream.use { input.copyTo(it, 256 * 1024) } }
            return c.responseCode to readJson(c)
        } finally {
            c.disconnect()
        }
    }

    private fun readJson(c: HttpURLConnection): JSONObject {
        val stream = if (c.responseCode >= 400) c.errorStream else c.inputStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (text.isBlank()) return JSONObject()
        return try {
            JSONObject(text)
        } catch (e: Exception) {
            JSONObject().put("error", text)
        }
    }

    /**
     * Reads the bridge's event stream from after [after] until the connection
     * drops or [stop] returns true. The bridge sends a ping every 15 s, so a
     * silent connection longer than the read timeout means it's dead.
     */
    fun streamEvents(after: Long, stop: () -> Boolean, onEvent: (JSONObject) -> Unit) {
        val c = open("/events?after=$after", "GET", 45_000)
        try {
            if (c.responseCode != 200) throw IllegalStateException("events: HTTP ${c.responseCode}")
            c.inputStream.bufferedReader().use { reader ->
                while (!stop()) {
                    val line = reader.readLine() ?: break
                    if (line.isNotBlank()) onEvent(JSONObject(line))
                }
            }
        } finally {
            c.disconnect()
        }
    }
}
