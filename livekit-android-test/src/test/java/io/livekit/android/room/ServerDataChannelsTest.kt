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

import livekit.org.webrtc.DataChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.doThrow
import org.mockito.Mockito.inOrder
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify

/** The server's data channels (Spiral): each freed once, whatever a step throws, a late one at once. */
class ServerDataChannelsTest {
    private val freed = mutableListOf<DataChannel>()
    private val channels = ServerDataChannels(free = { freed += it })

    @Test
    fun aChannelOpenedAgainUnderItsLabelFreesTheOneItReplaces() {
        val first = mock(DataChannel::class.java)
        val second = mock(DataChannel::class.java)
        assertTrue(channels.keep("_reliable", first) {})
        assertTrue(channels.keep("_reliable", second) {})
        assertEquals(listOf(first), freed)
        channels.closeAll()
        assertEquals(listOf(first, second), freed)
    }

    @Test
    fun aChannelArrivingAfterTheConnectionClosedIsFreedAtOnce() {
        channels.closeAll()
        val late = mock(DataChannel::class.java)
        assertFalse(channels.keep("_lossy", late) {})
        assertEquals(listOf(late), freed)
        channels.open()
        assertTrue(channels.keep("_lossy", mock(DataChannel::class.java)) {})
    }

    // Registered after a concurrent close disposed it, a channel was aborted natively at hang-up.
    @Test
    fun aChannelIsRegisteredBeforeItIsKeptSoACloseMeanwhileFreesARegisteredOne() {
        val steps = mutableListOf<String>()
        val recorded = ServerDataChannels(free = { steps += "free" })
        val channel = mock(DataChannel::class.java)
        val isKept = recorded.keep("_reliable", channel) {
            steps += "register"
            recorded.closeAll() // the connection closes between the register and the keep
        }
        assertFalse(isKept)
        assertEquals(listOf("register", "free"), steps)
    }

    @Test
    fun aCloseThatThrowsStillFreesTheChannelAndTheOthers() {
        val throwing = mock(DataChannel::class.java)
        doThrow(IllegalStateException("closed already")).`when`(throwing).close()
        val other = mock(DataChannel::class.java)
        val real = ServerDataChannels()
        real.keep("_reliable", throwing) {}
        real.keep("_lossy", other) {}
        real.closeAll() // never throws, so what follows it (the transport's close) runs
        inOrder(throwing).run {
            verify(throwing).unregisterObserver()
            verify(throwing).close()
            verify(throwing).dispose()
        }
        verify(other).dispose()
    }
}
