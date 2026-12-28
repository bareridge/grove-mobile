package com.jjrpf.grovemobile.app

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import okhttp3.WebSocket
import org.json.JSONObject

/** Sends one request on [socket] and waits for its answer: the `ok`, or a [BridgeError] with the bridge's own words. */
internal suspend fun callOver(calls: Calls, socket: () -> WebSocket?, type: String, fields: JSONObject, timeoutMs: Long = 15_000): Msg.Ok =
    askOver(calls, socket, type, fields, timeoutMs) as? Msg.Ok ?: throw BridgeError("The bridge answered something unexpected.")

/** The same, for a request whose answer is a message of its own: that message, or a [BridgeError] with the bridge's own words. */
internal suspend fun askOver(calls: Calls, socket: () -> WebSocket?, type: String, fields: JSONObject, timeoutMs: Long = 15_000): Msg {
    if (!Shots.allowsType(type)) throw BridgeError(Shots.WHY)
    val ws = socket() ?: throw BridgeError("Not connected to the bridge.")
    val (id, answer) = calls.begin()
    try {
        if (!ws.send(JSONObject(fields.toString()).put("t", type).put("id", id).toString())) throw BridgeError("Not connected to the bridge.")
        return when (val m = withTimeout(timeoutMs) { answer.await() }) {
            // The connection ended after the message was handed over: the bridge may have it, and never said.
            is Msg.Error -> throw if (m.lost) BridgeTimeout(m.message) else BridgeError(m.message)
            else -> m
        }
    } catch (e: TimeoutCancellationException) {
        throw BridgeTimeout()
    } finally {
        calls.forget(id)
    }
}
