/*
 * Copyright 2026 the Spiral authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.livekit.android.room

import io.livekit.android.util.LKLog
import livekit.org.webrtc.DataChannel

/**
 * Spiral: the data channels the server opens in subscriber-primary mode, one per label, freed when the connection closes.
 * Registered bare, each held a JNI global reference (its observer) and the channel past the connection, three per call. A
 * channel opened again under a label frees the one it replaces; one arriving after [closeAll] (a late callback) is freed at
 * once, since nobody would free it later. Thread-safe: channels arrive on the signaling thread.
 */
internal class ServerDataChannels(private val free: (DataChannel) -> Unit = ::freeDataChannel) {
    private val lock = Any()
    private val byLabel = mutableMapOf<String, DataChannel>()
    private var isClosed = false

    /** A new connection's channels are kept again. */
    fun open() = synchronized(lock) { isClosed = false }

    /**
     * Registers [channel] ([register]: its observer), then keeps it under [label]; false when the connection is closed
     * already, and the channel was freed instead. Registered first: a [closeAll] meanwhile frees a registered channel, never
     * one that is registered after it was disposed (a native abort).
     */
    fun keep(label: String, channel: DataChannel, register: (DataChannel) -> Unit): Boolean {
        register(channel)
        val (replaced, isKept) = synchronized(lock) {
            if (isClosed) channel to false else byLabel.put(label, channel) to true
        }
        replaced?.let(free)
        return isKept
    }

    /** Frees every channel kept, and refuses those arriving later. Never throws. */
    fun closeAll() {
        val all = synchronized(lock) {
            isClosed = true
            byLabel.values.toList().also { byLabel.clear() }
        }
        all.forEach(free)
    }
}

/** Unregisters, closes and frees [channel], each step on its own: one that throws leaves the others to run. Never throws. */
@Suppress("TooGenericExceptionCaught")
internal fun freeDataChannel(channel: DataChannel) {
    for (step in listOf(channel::unregisterObserver, channel::close, channel::dispose)) {
        try {
            step()
        } catch (e: Exception) {
            LKLog.w(e) { "Freeing a server data channel failed" }
        }
    }
}
