/*
 * Copyright 2023-2026 LiveKit, Inc.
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

// Modified by the Spiral authors, 2026: the tests of Room.isResuming.

package io.livekit.android.room

import io.livekit.android.room.network.ReconnectContext
import io.livekit.android.room.network.ReconnectPolicy
import io.livekit.android.room.track.DataPublishReliability
import io.livekit.android.room.track.RemoteTrackPublication
import io.livekit.android.room.track.Track
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.events.FlowCollector
import io.livekit.android.test.mock.MockDataChannel
import io.livekit.android.test.mock.MockMediaStream
import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.SignalRequestHandler
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.createMediaStreamId
import io.livekit.android.test.mock.room.track.createMockLocalAudioTrack
import io.livekit.android.test.util.toPBByteString
import io.livekit.android.util.flow
import io.livekit.android.util.toOkioByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import livekit.LivekitRtc
import livekit.org.webrtc.PeerConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * For tests that only target one reconnection type.
 *
 * Tests that cover all connection types should be put in [RoomReconnectionTypesMockE2ETest].
 */
@ExperimentalCoroutinesApi
@RunWith(ParameterizedRobolectricTestRunner::class)
class RoomReconnectionMockE2ETest(singlePeerConnection: Boolean) : MockE2ETest(singlePeerConnection) {

    @Test
    fun softReconnectIsSeenAsResuming() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        connect()
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)

        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun aMediaConnectionBetweenTwoResumesIsNotYetTheEnd() = runTest {
        connect()
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        // The signal is lost again, and the media connects for a moment
        wsFactory.listener.onClosed(wsFactory.ws, 1001, "severed")
        connectPeerConnection()
        assertEquals(Room.State.CONNECTED, room.state)
        testScheduler.advanceTimeBy(2000)
        assertTrue("the second attempt resumes too", isResumeRequest())
        reconnectWebsocket()
        connectPeerConnection()
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun aMediaConnectionBetweenTwoFullReconnectsIsNotYetTheEnd() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        connect()
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        wsFactory.listener.onClosed(wsFactory.ws, 1001, "severed")
        if (singlePeerConnection) {
            getPublisherPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CONNECTED)
        } else {
            getSubscriberPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CONNECTED)
        }
        testScheduler.advanceTimeBy(2000)
        // The room says connected all through the second attempt
        assertEquals(Room.State.CONNECTED, room.state)
        assertEquals(true, room.isResuming)
        reconnectWebsocket()
        connectPeerConnection()
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun aResumeThatEscalatesIsStillTheSameLoss() = runTest {
        connect()
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)

        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        // Past the window in which the engine tries to resume again: the next attempt is a full reconnect
        ShadowSystemClock.advanceBy(Duration.ofSeconds(11))
        wsFactory.listener.onFailure(wsFactory.ws, Exception("resume failed"), null)
        testScheduler.advanceTimeBy(5000)
        assertEquals(Room.State.RECONNECTING, room.state)
        reconnectWebsocket()
        connectPeerConnection()
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun aResumeWhoseMediaFailedOnTheWayEnds() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        connect()
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        assertEquals(true, room.isResuming)

        // The media tries again, fails again and only then connects: the engine calls that connected, not resumed
        getSubscriberPeerConnection().moveToIceConnectionState(PeerConnection.IceConnectionState.CHECKING)
        disconnectPeerConnection()
        reconnectWebsocket()
        connectPeerConnection()
        advanceUntilIdle()

        assertEquals(false, room.isResuming)
        assertEquals(Room.State.CONNECTED, room.state)
    }

    @Test
    fun givingUpEndsTheResume() = runTest {
        room.reconnectPolicy = object : ReconnectPolicy {
            override fun getNextRetryDelay(context: ReconnectContext) = if (context.retryCount == 0) 0.seconds else null
        }
        connect()
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        wsFactory.listener.onFailure(wsFactory.ws, Exception("resume failed"), null)
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
        assertEquals(Room.State.DISCONNECTED, room.state)
    }

    @Test
    fun aHangUpMeanwhileEndsTheResume() = runTest {
        connect()
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        room.disconnect()
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
    }

    // The hang-up ran first and the reconnect, on its own thread, says it began a moment later: its end takes that back.
    @Test
    fun aReconnectReportedAfterTheHangUpDoesNotStayResuming() = runTest {
        connect()
        val engine = component.rtcEngine()
        val listener = engine.listener!!
        engine.listener = object : RTCEngine.Listener by listener {
            override fun onRecovering(isRecovering: Boolean) {
                if (isRecovering) room.disconnect()
                listener.onRecovering(isRecovering)
            }
        }
        val seen = FlowCollector(room::isResuming.flow, coroutineRule.scope)
        disconnectPeerConnection()
        advanceUntilIdle()

        assertEquals(listOf(false, true, false), seen.stopCollecting())
        assertEquals(Room.State.DISCONNECTED, room.state)
    }

    @Test
    fun softReconnectSendsSyncState() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        wsFactory.listener.onMessage(
            wsFactory.ws,
            TestData.PARTICIPANT_JOIN.toOkioByteString(),
        )

        room.onAddTrack(
            MockRtpReceiver.create(),
            MockVideoStreamTrack(),
            arrayOf(
                MockMediaStream(
                    id = createMediaStreamId(
                        TestData.REMOTE_PARTICIPANT.sid,
                        TestData.REMOTE_VIDEO_TRACK.sid,
                    ),
                ),
            ),
        )

        advanceUntilIdle()

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentSyncState = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            // Should send zero since we auto subscribe and don't want to unsub from anything.
            assertEquals(0, sentRequest.syncState.subscription.participantTracksCount)
            return@any sentRequest.hasSyncState()
        }

        assertTrue(sentSyncState)
    }

    @Test
    fun softReconnectSendsSyncStatePreSubscribe() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        wsFactory.listener.onMessage(
            wsFactory.ws,
            TestData.PARTICIPANT_JOIN.toOkioByteString(),
        )

        advanceUntilIdle()

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentSyncState = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            // Should send zero since we auto subscribe and don't want to unsub from anything.
            assertEquals(0, sentRequest.syncState.subscription.participantTracksCount)
            return@any sentRequest.hasSyncState()
        }

        assertTrue(sentSyncState)
    }

    @Test
    fun softReconnectSyncStateCarriesSubscriberDescriptions() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val syncState = wsFactory.ws.sentRequests
            .map { requestString ->
                LivekitRtc.SignalRequest.newBuilder()
                    .mergeFrom(requestString.toPBByteString())
                    .build()
            }
            .last { it.hasSyncState() }
            .syncState

        // The receiving peer connection's descriptions. A subscriber answers the server's offer,
        // while a single peer connection holds the server's answer to its own offer.
        val expectedAnswer: String
        val expectedOffer: String
        if (singlePeerConnection) {
            val peerConnection = getPublisherPeerConnection()
            expectedAnswer = peerConnection.remoteDescription!!.description
            expectedOffer = peerConnection.localDescription!!.description
        } else {
            expectedAnswer = getSubscriberPeerConnection().localDescription!!.description
            expectedOffer = TestData.OFFER.offer.sdp
        }
        assertEquals("answer", syncState.answer.type)
        assertEquals(expectedAnswer, syncState.answer.sdp)
        assertEquals("offer", syncState.offer.type)
        assertEquals(expectedOffer, syncState.offer.sdp)
    }

    @Test
    fun softReconnectSendsSyncStateUnsub() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        connect()

        wsFactory.listener.onMessage(
            wsFactory.ws,
            TestData.PARTICIPANT_JOIN.toOkioByteString(),
        )

        room.onAddTrack(
            MockRtpReceiver.create(),
            MockVideoStreamTrack(),
            arrayOf(
                MockMediaStream(
                    id = createMediaStreamId(
                        TestData.REMOTE_PARTICIPANT.sid,
                        TestData.REMOTE_VIDEO_TRACK.sid,
                    ),
                ),
            ),
        )

        advanceUntilIdle()

        val remoteTrackPub = room.remoteParticipants.values.first().getTrackPublication(Track.Source.CAMERA) as RemoteTrackPublication
        remoteTrackPub.setSubscribed(false)

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentSyncState = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            // Should include the track of the remote participant to unsubscribe.
            assertEquals(1, sentRequest.syncState.subscription.participantTracksCount)
            return@any sentRequest.hasSyncState()
        }

        assertTrue(sentSyncState)
    }

    @Test
    fun softReconnectResendsPackets() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)

        val publisherOfferHandler: SignalRequestHandler = { request ->
            if (request.hasOffer()) {
                val answer = with(LivekitRtc.SignalResponse.newBuilder()) {
                    answer = with(LivekitRtc.SessionDescription.newBuilder()) {
                        sdp = "remote_answer"
                        type = "answer"
                        id = request.offer.id
                        build()
                    }
                    build()
                }
                wsFactory.receiveMessage(answer)
                true
            } else {
                false
            }
        }
        wsFactory.registerSignalRequestHandler(publisherOfferHandler)
        connect()

        val lastMessageSeq = TestData.RECONNECT.reconnect.lastMessageSeq

        for (i in 1..5) {
            assertTrue(room.localParticipant.publishData(ByteArray(i), reliability = DataPublishReliability.RELIABLE).isSuccess)
        }
        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val pubPeerConnection = getPublisherPeerConnection()
        val pubDataChannel = pubPeerConnection.dataChannels[RTCEngine.RELIABLE_DATA_CHANNEL_LABEL] as MockDataChannel

        val expectedResentCount = (1..5).count { it > lastMessageSeq }
        assertEquals(5 + expectedResentCount, pubDataChannel.sentBuffers.size)
    }

    @Test
    fun softReconnectConfiguration() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        connect()
        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        val rtcConfig = getSubscriberPeerConnection().rtcConfig
        assertEquals(PeerConnection.IceTransportsType.RELAY, rtcConfig.iceTransportsType)

        val sentIceServers = TestData.RECONNECT.reconnect.iceServersList
            .map { server -> server.toWebrtc() }
        assertEquals(sentIceServers, rtcConfig.iceServers)
    }

    @Test
    fun fullReconnectRepublishesTracks() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        connect()

        // publish track
        room.localParticipant.publishAudioTrack(
            track = createMockLocalAudioTrack(),
        )

        disconnectPeerConnection()
        // Wait so that the reconnect job properly starts first.
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        connectPeerConnection()

        testScheduler.advanceUntilIdle()
        val sentRequests = wsFactory.ws.sentRequests
        val sentAddTrack = sentRequests.any { requestString ->
            val sentRequest = LivekitRtc.SignalRequest.newBuilder()
                .mergeFrom(requestString.toPBByteString())
                .build()

            return@any sentRequest.hasAddTrack()
        }

        println(sentRequests)
        assertTrue(sentAddTrack)
    }
}
