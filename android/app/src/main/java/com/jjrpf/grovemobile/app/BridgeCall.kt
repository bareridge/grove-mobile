package com.jjrpf.grovemobile.app

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import org.json.JSONObject

/** Sends one request on [socket] and waits for its answer: the `ok`, or a [BridgeError] with the bridge's own words. */
internal suspend fun callOver(calls: Calls, socket: () -> WebSocket?, type: String, fields: JSONObject, timeoutMs: Long = 15_000): Msg.Ok {
    val ws = socket() ?: throw BridgeError("Not connected to the bridge.")
    val (id, answer) = calls.begin()
    try {
        if (!ws.send(JSONObject(fields.toString()).put("t", type).put("id", id).toString())) throw BridgeError("Not connected to the bridge.")
        return when (val m = withTimeout(timeoutMs) { answer.await() }) {
            is Msg.Ok -> m
            is Msg.Error -> throw BridgeError(m.message)
            else -> throw BridgeError("The bridge answered something unexpected.")
        }
    } catch (e: TimeoutCancellationException) {
        throw BridgeError("The bridge didn't answer.")
    } finally {
        calls.forget(id)
    }
}
