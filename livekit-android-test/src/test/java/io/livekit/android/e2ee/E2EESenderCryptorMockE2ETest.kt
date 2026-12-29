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

import io.livekit.android.events.RoomEvent
import io.livekit.android.room.DefaultsManager
import io.livekit.android.room.ReconnectType
import io.livekit.android.room.Room
import io.livekit.android.room.participant.BackupVideoCodec
import io.livekit.android.room.participant.VideoTrackPublishOptions
import io.livekit.android.room.track.LocalTrackPublication
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.LocalVideoTrackOptions
import io.livekit.android.room.track.VideoCaptureParameter
import io.livekit.android.room.track.VideoCodec
import io.livekit.android.test.MockE2ETest
import io.livekit.android.test.events.EventCollector
import io.livekit.android.test.mock.MockEglBase
import io.livekit.android.test.mock.MockMediaStream
import io.livekit.android.test.mock.MockRTCThreadToken
import io.livekit.android.test.mock.MockRtpReceiver
import io.livekit.android.test.mock.MockVideoCapturer
import io.livekit.android.test.mock.MockVideoStreamTrack
import io.livekit.android.test.mock.TestData
import io.livekit.android.test.mock.createMediaStreamId
import io.livekit.android.test.mock.e2ee.NoopKeyProvider
import io.livekit.android.test.mock.room.track.createMockLocalAudioTrack
import io.livekit.android.util.toOkioByteString
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import livekit.LivekitModels
import livekit.LivekitRtc
import livekit.org.webrtc.FrameCryptor
import livekit.org.webrtc.MockRtpTransceiver
import livekit.org.webrtc.RtpSender
import livekit.org.webrtc.VideoSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner

/** Spiral's sender cryptors: made before negotiation, taken over by the publication, never disabled before disposal. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class E2EESenderCryptorMockE2ETest : MockE2ETest() {

    private val created get() = component.frameTransformerFactory().senderCryptors

    /** Whether the track had a publication at each install on a sender, in order. */
    private val publishedAtInstall = mutableListOf<Boolean>()

    /** The index the key handler last announced, as Spiral's own key provider says it. */
    private class MovingKeyProvider : KeyProvider by NoopKeyProvider() {
        var index = 0
        override fun getLatestKeyIndex(participantId: String) = index
    }

    private suspend fun connectEncrypted(fast: Boolean = false, keys: KeyProvider = NoopKeyProvider()) {
        room.e2eeOptions = E2EEOptions(keyProvider = keys)
        connect()
        room.localParticipant.setEnabledPublishCodecs(
            if (fast) listOf(LivekitModels.Codec.newBuilder().setMime("video/VP8").build()) else emptyList(),
        )
        watchInstalls()
    }

    /** Fills [publishedAtInstall] for the senders of the connection there is now. */
    private fun watchInstalls(onInstall: () -> Unit = {}) {
        val publisher = getPublisherPeerConnection()
        publisher.onAddTransceiver = {
            val sender = publisher.transceivers.last().sender
            doAnswer {
                publishedAtInstall += room.localParticipant.trackPublications.isNotEmpty()
                onInstall()
            }.whenever(sender).setFrameTransformer(any())
        }
    }

    @Test
    fun thePreparedCryptorIsTakenOverBeforeThePublication() = runTest {
        connectEncrypted(fast = false)
        room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        assertTakenOver()
    }

    @Test
    fun thePreparedCryptorIsTakenOverBeforeThePublicationOnTheFastPath() = runTest {
        connectEncrypted(fast = true)
        room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        assertTakenOver()
    }

    private fun assertTakenOver() {
        assertEquals("one cryptor per published track", 1, created.size)
        // Once: a second install would rebuild the running send stream
        assertEquals("installed before the publication exists, and once", listOf(false), publishedAtInstall)
        val sender = getPublisherPeerConnection().transceivers.single().sender
        verify(sender, times(1)).setFrameTransformer(any())
        verify(sender).setFrameTransformer(created.single())
        val manager = room.e2eeManager!!
        val own = room.localParticipant.identity!!
        val sid = room.localParticipant.trackPublications.keys.single()
        assertSame(created.single(), manager.frameCryptors[sid to own])
        assertEquals(1, manager.frameCryptors.size)
    }

    @Test
    fun theCryptorIsEnabledAndOnItsIndexBeforeItIsInstalled() = runTest {
        connectEncrypted()
        val sender = mock<RtpSender>()
        doAnswer {
            verify(created.single()).keyIndex = any()
            verify(created.single()).isEnabled = true
        }.whenever(sender).setFrameTransformer(any())
        room.e2eeManager!!.prepareSender(sender, room.localParticipant.identity!!, "TR_cid")
        verify(sender).setFrameTransformer(created.single())
    }

    @Test
    fun aSenderThatCannotTakeItsCryptorFailsThePublishUnlessTheRoomIsGone() = runTest {
        connectEncrypted()
        val manager = room.e2eeManager!!
        val own = room.localParticipant.identity!!
        val broken = mock<RtpSender>()
        doAnswer { throw IllegalStateException("refused") }.whenever(broken).setFrameTransformer(any())
        assertThrows(IllegalStateException::class.java) { manager.prepareSender(broken, own, "TR_broken") }

        // Hung up as the sender is made: the cryptor is disposed before it is installed
        val late = mock<RtpSender>()
        doAnswer {
            manager.cleanup()
            throw IllegalStateException("FrameCryptor has been disposed.")
        }.whenever(late).setFrameTransformer(any())
        manager.prepareSender(late, own, "TR_late")
        assertTrue(manager.frameCryptors.isEmpty())
    }

    @Test
    fun theIndexReachesAPreparedCryptorAndAnAbandonedOneIsDisposedOnce() = runTest {
        connectEncrypted()
        val manager = room.e2eeManager!!
        val own = room.localParticipant.identity!!
        manager.prepareSender(mock<RtpSender>(), own, "TR_cid")
        val prepared = created.single()

        manager.setSenderKeyIndex(7)
        verify(prepared).keyIndex = 7

        manager.abandonSender(own, "TR_cid")
        manager.abandonSender(own, "TR_cid")
        manager.cleanup()
        verify(prepared, times(1)).dispose()
        verify(prepared, never()).isEnabled = false
        assertTrue(manager.frameCryptors.isEmpty())
    }

    @Test
    fun anUnpublishedSenderIsDisposedWithoutBeingDisabledAndNotKept() = runTest {
        val track = createMockLocalAudioTrack()
        connectEncrypted()
        room.localParticipant.publishAudioTrack(track)
        room.localParticipant.unpublishTrack(track)
        val cryptor = created.single()
        verify(cryptor, never()).isEnabled = false
        verify(cryptor, times(1)).dispose()
        assertTrue(room.e2eeManager!!.frameCryptors.isEmpty())
    }

    @Test
    fun disconnectingLetsGoOfEveryCryptorOnce() = runTest {
        connectEncrypted()
        room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        val cryptor = created.single()
        room.disconnect()
        verify(cryptor, times(1)).dispose()
        assertNull(room.e2eeManager)
    }

    @Test
    fun noBackupCodecUnderEndToEndEncryption() = runTest {
        room.videoTrackPublishDefaults = room.videoTrackPublishDefaults.copy(
            videoCodec = VideoCodec.VP9.codecName,
            scalabilityMode = "L3T3",
            backupCodec = BackupVideoCodec(codec = VideoCodec.VP8.codecName),
        )
        connectEncrypted()
        room.localParticipant.publishVideoTrack(createLocalVideoTrack())
        val sid = room.localParticipant.videoTrackPublications.first().first.sid
        // The server asks for the backup codec: it is refused, no second sender is made
        wsFactory.receiveMessage(
            LivekitRtc.SignalResponse.newBuilder().setSubscribedQualityUpdate(
                LivekitRtc.SubscribedQualityUpdate.newBuilder().setTrackSid(sid).addAllSubscribedCodecs(
                    listOf("vp9", "vp8").map {
                        LivekitRtc.SubscribedCodec.newBuilder().setCodec(it).addQualities(
                            LivekitRtc.SubscribedQuality.newBuilder().setQuality(LivekitModels.VideoQuality.HIGH).setEnabled(true),
                        ).build()
                    },
                ),
            ).build().toOkioByteString(),
        )
        assertEquals(1, getPublisherPeerConnection().transceivers.size)
        assertEquals(1, created.size)
        // The publish guard on its own: the publication carries no backup codec
        val options = (room.localParticipant.videoTrackPublications.first().first as LocalTrackPublication).options as VideoTrackPublishOptions
        assertNull(options.backupCodec)
    }

    @Test
    fun statesArriveInOrderWhileReconnecting() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        connectEncrypted()
        room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        val observer = argumentCaptor<FrameCryptor.Observer>()
        // One observer per sender, from its creation
        verify(created.single(), times(1)).setObserver(observer.capture())

        val events = EventCollector(room.events, coroutineRule.scope)
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        assertEquals(Room.State.RECONNECTING, room.state)
        val states = listOf(
            FrameCryptor.FrameCryptionState.OK,
            FrameCryptor.FrameCryptionState.KEYRATCHETED,
            FrameCryptor.FrameCryptionState.MISSINGKEY,
        )
        states.forEach { observer.lastValue.onFrameCryptionStateChanged("TR_x", it) }

        val seen = events.stopCollecting().filterIsInstance<RoomEvent.TrackE2EEStateEvent>().map { it.state }
        assertEquals(listOf(E2EEState.OK, E2EEState.KEY_RATCHETED, E2EEState.MISSING_KEY), seen)
    }

    // The republish makes a new sender on a new connection: it needs all that the first publish had.
    @Test
    fun aFullReconnectPublishesAgainEncryptedOnTheIndexOfNow() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        val keys = MovingKeyProvider()
        connectEncrypted(keys = keys)
        room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        val before = created.single()
        val manager = room.e2eeManager!!

        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        // Someone left during the reconnect: our key moves while we have no sender at all
        keys.index = 5
        manager.setSenderKeyIndex(5)
        reconnectWebsocket()
        val indexAtInstall = mutableListOf<Int>()
        publishedAtInstall.clear()
        watchInstalls {
            val index = argumentCaptor<Int>()
            verify(created.last()).keyIndex = index.capture()
            verify(created.last()).isEnabled = true
            indexAtInstall += index.lastValue
        }
        connectPeerConnection()
        advanceUntilIdle()

        assertEquals(Room.State.CONNECTED, room.state)
        assertEquals("one more cryptor, for the one republished track", 2, created.size)
        assertEquals("installed before the publication exists, and once", listOf(false), publishedAtInstall)
        assertEquals("on the index of now as it is installed", listOf(5), indexAtInstall)
        val after = created.last()
        val sender = getPublisherPeerConnection().transceivers.single().sender
        verify(sender, times(1)).setFrameTransformer(after)
        assertSame(after, manager.frameCryptors[room.localParticipant.trackPublications.keys.single() to room.localParticipant.identity!!])

        keys.index = 6
        manager.setSenderKeyIndex(6)
        verify(after).keyIndex = 6
        verify(before, never()).isEnabled = false
    }

    // The index moves after the new sender is made and before its publication is: the prepared cryptor moves with it.
    @Test
    fun theIndexMovingDuringTheRepublishReachesTheNewSender() = runTest {
        room.setReconnectionType(ReconnectType.FORCE_FULL_RECONNECT)
        val keys = MovingKeyProvider()
        connectEncrypted(keys = keys)
        room.localParticipant.publishAudioTrack(createMockLocalAudioTrack())
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        reconnectWebsocket()
        // The server has not answered AddTrack yet: on the fast path the sender is already made
        val request = holdAddTrack()
        connectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        assertNotNull(request())
        assertEquals(2, created.size)
        assertTrue(room.localParticipant.trackPublications.isEmpty())

        keys.index = 7
        room.e2eeManager!!.setSenderKeyIndex(7)
        verify(created.last()).keyIndex = 7
    }

    @Test
    fun anUnsubscribedReceiverIsDisposedWithoutBeingDisabled() = runTest {
        connectEncrypted()
        simulateMessageFromServer(TestData.PARTICIPANT_JOIN)
        room.onAddTrack(
            MockRtpReceiver.create(),
            MockVideoStreamTrack(),
            arrayOf(MockMediaStream(id = createMediaStreamId(TestData.REMOTE_PARTICIPANT.sid, TestData.REMOTE_VIDEO_TRACK.sid))),
        )
        advanceUntilIdle()
        val cryptor = component.frameTransformerFactory().receiverCryptors.single()

        simulateMessageFromServer(TestData.PARTICIPANT_DISCONNECT)
        advanceUntilIdle()

        verify(cryptor, times(1)).dispose()
        // The receiver keeps its native cryptor: disabled, it would hand the last frames on still encrypted
        verify(cryptor, never()).isEnabled = false
        assertTrue(room.e2eeManager!!.frameCryptors.isEmpty())
    }

    @Test
    fun aRefusedRollbackKeepsTheCryptorMovingWithTheIndex() = runTest {
        connectEncrypted(fast = true)
        holdAddTrack()
        val publishing = async { room.localParticipant.publishAudioTrack(createMockLocalAudioTrack()) }.also { runCurrent() }
        val prepared = created.single()
        // A resume is under way, so the rollback is refused and the sender keeps its track
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        publishing.cancel()
        runCurrent()

        verify(prepared, never()).dispose()
        room.e2eeManager!!.setSenderKeyIndex(3)
        verify(prepared).keyIndex = 3
    }

    @Test
    fun aSenderMadeAsThePublishIsCancelledStillGetsItsCryptor() = runTest {
        connectEncrypted(fast = true)
        holdAddTrack()
        // The publish's parent job, cancelled the moment its sender is made
        val parent = Job()
        getPublisherPeerConnection().onAddTransceiver = { parent.cancel() }
        async(parent) { room.localParticipant.publishAudioTrack(createMockLocalAudioTrack()) }
        runCurrent()
        assertEquals("a cryptor for the sender that was made", 1, created.size)
        // The rollback detached it, so it is let go
        verify(created.single(), times(1)).dispose()
    }

    @Test
    fun aStateBeforeThePublicationIsDeliveredFirstAndInOrder() = runTest {
        connectEncrypted(fast = true)
        val add = holdAddTrack()
        val publishing = async { room.localParticipant.publishAudioTrack(createMockLocalAudioTrack()) }.also { runCurrent() }
        val observer = argumentCaptor<FrameCryptor.Observer>()
        verify(created.single(), times(1)).setObserver(observer.capture())
        val events = EventCollector(room.events, coroutineRule.scope)

        observer.lastValue.onFrameCryptionStateChanged("TR_x", FrameCryptor.FrameCryptionState.OK)
        simulateMessageFromServer(
            LivekitRtc.SignalResponse.newBuilder().setTrackPublished(
                LivekitRtc.TrackPublishedResponse.newBuilder().setCid(requireNotNull(add()).cid).setTrack(TestData.LOCAL_AUDIO_TRACK),
            ).build(),
        )
        runCurrent()
        assertTrue(publishing.await())
        observer.lastValue.onFrameCryptionStateChanged("TR_x", FrameCryptor.FrameCryptionState.KEYRATCHETED)

        val seen = events.stopCollecting().filterIsInstance<RoomEvent.TrackE2EEStateEvent>().map { it.state }
        assertEquals(listOf(E2EEState.OK, E2EEState.KEY_RATCHETED), seen)
    }

    @Test
    fun theServerCannotAddABackupCodecUnderEndToEndEncryption() = runTest {
        room.videoTrackPublishDefaults = room.videoTrackPublishDefaults.copy(
            videoCodec = VideoCodec.VP9.codecName,
            scalabilityMode = "L3T3",
            backupCodec = BackupVideoCodec(codec = VideoCodec.VP8.codecName),
        )
        connectEncrypted()
        // Published with a backup codec as if encryption were off, so only the server-request guard is left
        room.localParticipant.isE2EEEnabled = false
        room.localParticipant.publishVideoTrack(createLocalVideoTrack())
        room.localParticipant.isE2EEEnabled = true
        requestBackupCodec(room.localParticipant.videoTrackPublications.first().first.sid)
        assertEquals(1, getPublisherPeerConnection().transceivers.size)
    }

    @Test
    fun aPublishWithoutASenderLeavesAnotherPublishsCryptor() = runTest {
        connectEncrypted(fast = false)
        holdAddTrack()
        val track = createMockLocalAudioTrack()
        val manager = room.e2eeManager!!
        val own = room.localParticipant.identity!!
        // Another publish of the same track prepared a cryptor for its sender
        manager.prepareSender(mock<RtpSender>(), own, track.rtcTrack.id())
        val others = created.single()

        // This one fails before it made a sender (the legacy path negotiates after the server's answer)
        val publishing = async { room.localParticipant.publishAudioTrack(track) }
        runCurrent()
        publishing.cancel()
        runCurrent()

        verify(others, never()).dispose()
        assertSame(others, manager.frameCryptors["prepared:${track.rtcTrack.id()}" to own])
    }

    @Test
    fun aTakeoverAfterTheRoomWasCleanedUpTouchesNothing() = runTest {
        connectEncrypted()
        val manager = room.e2eeManager!!
        val own = room.localParticipant.identity!!
        val track = createMockLocalAudioTrack()
        track.transceiver = MockRtpTransceiver.create(track.rtcTrack)
        manager.prepareSender(track.sender!!, own, track.rtcTrack.id())
        // Cleaned up between the takeover's lookup and its use: the cryptor is gone from the map, disposed
        manager.frameCryptors.remove("prepared:${track.rtcTrack.id()}" to own)
        val publication = mock<LocalTrackPublication> {
            on { sid } doReturn "TR_late"
            on { this.track } doReturn track
        }

        assertNull("nothing to install", manager.addPublishedTrack(track, publication, room.localParticipant, room))

        assertEquals("no second cryptor", 1, created.size)
        assertNull(manager.frameCryptors["TR_late" to own])
    }

    @Test
    fun anUnpublishedSenderThatStillSendsKeepsMovingWithTheIndex() = runTest {
        // A resume: the engine isn't CONNECTED, and nothing of the tracks is touched
        room.setReconnectionType(ReconnectType.FORCE_SOFT_RECONNECT)
        val track = createMockLocalAudioTrack()
        connectEncrypted()
        room.localParticipant.publishAudioTrack(track)
        val cryptor = created.single()
        // Not connected: the sender can't be removed and keeps its track
        disconnectPeerConnection()
        testScheduler.advanceTimeBy(1000)
        whenever(track.sender!!.track()).thenReturn(track.rtcTrack)
        room.localParticipant.unpublishTrack(track, stopOnUnpublish = false)

        verify(cryptor, never()).dispose()
        room.e2eeManager!!.setSenderKeyIndex(4)
        verify(cryptor).keyIndex = 4
    }

    /** The server's answer to AddTrack is held back; returns the request once sent. */
    private fun holdAddTrack(): () -> LivekitRtc.AddTrackRequest? {
        var add: LivekitRtc.AddTrackRequest? = null
        wsFactory.registerSignalRequestHandler { request ->
            if (request.hasAddTrack()) {
                add = request.addTrack
                true
            } else {
                false
            }
        }
        return { add }
    }

    private fun requestBackupCodec(sid: String) {
        wsFactory.receiveMessage(
            LivekitRtc.SignalResponse.newBuilder().setSubscribedQualityUpdate(
                LivekitRtc.SubscribedQualityUpdate.newBuilder().setTrackSid(sid).addAllSubscribedCodecs(
                    listOf("vp9", "vp8").map {
                        LivekitRtc.SubscribedCodec.newBuilder().setCodec(it).addQualities(
                            LivekitRtc.SubscribedQuality.newBuilder().setQuality(LivekitModels.VideoQuality.HIGH).setEnabled(true),
                        ).build()
                    },
                ),
            ).build().toOkioByteString(),
        )
    }

    private fun createLocalVideoTrack() = LocalVideoTrack(
        capturer = MockVideoCapturer(),
        source = mock<VideoSource>(),
        name = "",
        options = LocalVideoTrackOptions(
            isScreencast = false,
            deviceId = null,
            position = null,
            captureParams = VideoCaptureParameter(width = 1280, height = 720, maxFps = 30),
        ),
        rtcTrack = MockVideoStreamTrack(),
        peerConnectionFactory = component.peerConnectionFactory(),
        context = context,
        eglBase = MockEglBase(),
        defaultsManager = DefaultsManager(),
        trackFactory = mock<LocalVideoTrack.Factory>(),
        rtcThreadToken = MockRTCThreadToken(),
    )
}
