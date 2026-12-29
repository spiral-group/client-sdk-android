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

import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.MockDataChannel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Where the engine opens and closes [ServerDataChannels] (Spiral): with each connection, a full reconnect's included. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ServerDataChannelsMockE2ETest : MockE2ETest() {

    private fun openAll() = listOf(
        RTCEngine.RELIABLE_DATA_CHANNEL_LABEL,
        RTCEngine.LOSSY_DATA_CHANNEL_LABEL,
        RTCEngine.DATA_TRACK_DATA_CHANNEL_LABEL,
    ).map { openIncomingDataChannel(it) }

    private fun List<MockDataChannel>.disposed() = map { it.isDisposed }

    @Test
    fun aHangUpFreesTheServersChannels() = runTest {
        connect()
        val channels = openAll()
        channels.forEach { assertNotNull(it.observer) }
        assertEquals(listOf(false, false, false), channels.disposed())

        room.disconnect()

        assertEquals(listOf(true, true, true), channels.disposed())
        channels.forEach { assertEquals(null, it.observer) }
    }

    @Test
    fun aFullReconnectFreesTheOldChannelsAndKeepsTheNew() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        connect()
        val before = openAll()
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        assertEquals(listOf(true, true, true), before.disposed())
        reconnectWebsocket()
        connectPeerConnection()
        advanceUntilIdle()
        assertEquals(Room.State.CONNECTED, room.state)

        val after = openAll()
        assertEquals(listOf(false, false, false), after.disposed())
        after.forEach { assertNotNull(it.observer) }
        room.disconnect()
        assertEquals(listOf(true, true, true), after.disposed())
    }
}
