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

package io.livekit.android.e2ee

import io.livekit.android.room.participant.Participant
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.mock.e2ee.NoopKeyProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import livekit.org.webrtc.FrameCryptor
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify

@OptIn(ExperimentalCoroutinesApi::class)
class E2EEManagerSenderIndexMockE2ETest : MockE2ETest() {

    @Test
    fun movesOnlyOwnSenders() = runTest {
        room.e2eeOptions = E2EEOptions(keyProvider = NoopKeyProvider())
        connect()

        val manager = room.e2eeManager!!
        val mic = mock<FrameCryptor>()
        val camera = mock<FrameCryptor>()
        val remote = mock<FrameCryptor>()
        val own = room.localParticipant.identity!!
        manager.frameCryptors["TR_mic" to own] = mic
        manager.frameCryptors["TR_camera" to own] = camera
        manager.frameCryptors["TR_remote" to Participant.Identity("remote")] = remote

        manager.setSenderKeyIndex(255)

        verify(mic).keyIndex = 255
        verify(camera).keyIndex = 255
        verify(remote, never()).keyIndex = any()
    }

    @Test
    fun aTrackAddedWhileTheIndexMovesDoesNotThrow() = runTest {
        room.e2eeOptions = E2EEOptions(keyProvider = NoopKeyProvider())
        connect()

        val manager = room.e2eeManager!!
        val own = room.localParticipant.identity!!
        val late = mock<FrameCryptor>()
        val second = mock<FrameCryptor>()
        val first = mock<FrameCryptor> {
            on { setKeyIndex(any()) }.then {
                // A track published while the index moves: the map changes under the loop.
                manager.frameCryptors["TR_late" to own] = late
                null
            }
        }
        manager.frameCryptors["TR_first" to own] = first
        // Two entries at least, so that the loop goes on after the map changed under it
        manager.frameCryptors["TR_second" to own] = second

        manager.setSenderKeyIndex(1)

        verify(first).keyIndex = 1
        verify(second).keyIndex = 1
    }
}
