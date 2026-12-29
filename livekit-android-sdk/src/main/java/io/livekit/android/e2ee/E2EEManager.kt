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

// Modified by the Spiral authors, 2026: setSenderKeyIndex, a concurrent frameCryptors map, a sender's cryptor
// installed before anything is negotiated for it (prepareSender) and taken over by its publication, no cryptor
// disabled before it is disposed, cleanup on dispose, and the lock taken wherever cryptors are changed.

package io.livekit.android.e2ee

import androidx.annotation.VisibleForTesting
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import io.livekit.android.annotations.Beta
import io.livekit.android.events.RoomEvent
import io.livekit.android.room.Room
import io.livekit.android.room.framemetadata.DefaultFrameTransformerFactory
import io.livekit.android.room.framemetadata.FrameTransformerFactory
import io.livekit.android.room.participant.LocalParticipant
import io.livekit.android.room.participant.Participant
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.track.LocalAudioTrack
import io.livekit.android.room.track.LocalVideoTrack
import io.livekit.android.room.track.RemoteAudioTrack
import io.livekit.android.room.track.RemoteVideoTrack
import io.livekit.android.room.track.Track
import io.livekit.android.room.track.TrackPublication
import io.livekit.android.util.LKLog
import livekit.LivekitModels.Encryption
import livekit.org.webrtc.FrameCryptor
import livekit.org.webrtc.FrameCryptor.FrameCryptionState
import livekit.org.webrtc.FrameCryptorAlgorithm
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpSender
import java.util.concurrent.ConcurrentHashMap

class E2EEManager
@AssistedInject
constructor(
    @Assisted val keyProvider: KeyProvider,
    val peerConnectionFactory: PeerConnectionFactory,
    dataPacketCryptorManagerFactory: DataPacketCryptorManager.Factory,
) {
    private var room: Room? = null
    // Written by the RTC thread, by delayed coroutines and by whichever coroutine publishes.
    @VisibleForTesting
    internal val frameCryptors: MutableMap<Pair<String, Participant.Identity>, FrameCryptor> = ConcurrentHashMap()

    /**
     * Guards a sender's cryptor from its index being set until its disposal. Never held while a cryptor
     * is created: that call waits for the signaling thread.
     */
    private val senderLock = Any()

    /** Cryptors made before their publication exists, by the track's client id. Guarded by [senderLock]. */
    private val preparedSenders = mutableMapOf<String, FrameCryptor>()

    /** Each sender cryptor's observer, which holds its states until the publication is known. Guarded by [senderLock]. */
    private val senderObservers = mutableMapOf<FrameCryptor, SenderObserver>()

    /** Senders kept apart from their publication, still moving with the index until [cleanup]. Guarded by [senderLock]. */
    private var keptSenders = 0
    private var algorithm: FrameCryptorAlgorithm = FrameCryptorAlgorithm.AES_GCM
    private lateinit var emitEvent: (roomEvent: RoomEvent) -> Unit?

    internal var dataPacketCryptorManager: DataPacketCryptorManager = dataPacketCryptorManagerFactory.create(keyProvider)

    internal var frameTransformerFactory: FrameTransformerFactory = DefaultFrameTransformerFactory(peerConnectionFactory)

    var enabled: Boolean = false
        set(value) {
            field = value
            synchronized(senderLock) {
                for (item in frameCryptors.entries) {
                    val frameCryptor = item.value
                    frameCryptor.isEnabled = enabled
                }
            }
        }

    /**
     * Enables data channel encryption. Decryption is always enabled for forward compatibility.
     */
    @Beta
    var dataChannelEncryptionEnabled = false

    fun isDataChannelEncryptionEnabled(): Boolean {
        return enabled && dataChannelEncryptionEnabled
    }

    /**
     * Whether data-track frames should be encrypted: the runtime flag plus a configured
     * encryption type (unlike the data-channel gate, which also requires
     * [dataChannelEncryptionEnabled]).
     */
    internal fun isDataTrackEncryptionEnabled(): Boolean {
        val type = room?.e2eeOptions?.encryptionType ?: return false
        return enabled && type != Encryption.Type.NONE
    }

    fun keyProvider(): KeyProvider {
        return this.keyProvider
    }

    fun setup(room: Room, emitEvent: (roomEvent: RoomEvent) -> Unit) {
        if (this.room != room && this.room != null) {
            // E2EEManager already setup, clean up first
            cleanup()
        }
        this.enabled = true
        this.room = room
        this.emitEvent = emitEvent
        this.room?.localParticipant?.trackPublications?.forEach { item ->
            val participant = this.room!!.localParticipant
            val publication = item.value
            val track = publication.track
            if (track != null) {
                val frameCryptor = addPublishedTrack(track, publication, participant, room)
                room.installSendTransformers(track, frameCryptor)
            }
        }
        this.room?.remoteParticipants?.forEach { item ->
            val participant = item.value
            participant.trackPublications.forEach { item ->
                val publication = item.value
                val track = publication.track
                if (track != null) {
                    val frameCryptor = addSubscribedTrack(track, publication, participant, room)
                    room.installReceiveTransformers(track, frameCryptor)
                }
            }
        }
    }

    /**
     * Creates the cryptor for a subscribed track, without installing it.
     */
    internal fun addSubscribedTrack(track: Track, publication: TrackPublication, participant: RemoteParticipant, room: Room): FrameCryptor {
        val rtpReceiver: RtpReceiver? = when (publication.track!!) {
            is RemoteAudioTrack -> (publication.track!! as RemoteAudioTrack).receiver
            is RemoteVideoTrack -> (publication.track!! as RemoteVideoTrack).receiver
            else -> {
                throw IllegalArgumentException("unsupported track type")
            }
        }
        val frameCryptor = addRtpReceiver(rtpReceiver!!, participant.identity!!, publication.sid, publication.track!!.kind.name.lowercase())
        frameCryptor.setObserver { trackId, state ->
            LKLog.i { "Receiver::onFrameCryptionStateChanged: $trackId, state:  $state" }
            emitEvent(
                RoomEvent.TrackE2EEStateEvent(
                    room,
                    publication.track!!,
                    publication,
                    participant,
                    state = e2eeStateFromFrameCryptoState(state),
                ),
            )
        }
        return frameCryptor
    }

    internal fun removeSubscribedTrack(track: Track, publication: TrackPublication, participant: RemoteParticipant, room: Room) {
        val trackId = publication.sid
        val participantId = participant.identity
        synchronized(senderLock) {
            // Spiral: never disabled first. The receiver keeps its native cryptor past this, and a disabled one hands frames
            // on as they came: still encrypted, they would be played.
            frameCryptors.remove(trackId to participantId)?.dispose()
        }
    }

    /**
     * Creates the cryptor for a published track, without installing it, or takes over the one [prepareSender] installed
     * ([isPrepared]).
     *
     * @return null if the room was cleaned up meanwhile: the prepared cryptor is disposed, and nothing takes its place.
     */
    internal fun addPublishedTrack(track: Track, publication: TrackPublication, participant: LocalParticipant, room: Room): FrameCryptor? {
        val rtpSender: RtpSender = when (publication.track!!) {
            is LocalAudioTrack -> (publication.track!! as LocalAudioTrack).sender
            is LocalVideoTrack -> (publication.track!! as LocalVideoTrack).sender
            else -> {
                throw IllegalArgumentException("unsupported track type")
            }
        } ?: throw IllegalArgumentException("rtpSender is null")

        val participantId = participant.identity!!
        val cid = publication.track!!.rtcTrack.id()
        val takenOver = synchronized(senderLock) {
            when (val prepared = preparedSenders.remove(cid)) {
                null -> null
                else -> {
                    // Gone if the room was cleaned up meanwhile: disposed already, nothing to take over.
                    frameCryptors.remove(PREPARED + cid to participantId) ?: return null
                    frameCryptors[publication.sid to participantId] = prepared
                    prepared
                }
            }
        }
        val frameCryptor = takenOver
            ?: addRtpSender(rtpSender, participantId, publication.sid, publication.track!!.kind.name.lowercase())
        synchronized(senderLock) {
            senderObservers[frameCryptor]?.attach { state ->
                emitEvent(
                    RoomEvent.TrackE2EEStateEvent(
                        room,
                        publication.track!!,
                        publication,
                        participant,
                        state = e2eeStateFromFrameCryptoState(state),
                    ),
                )
            }
        }
        return frameCryptor
    }

    internal fun removePublishedTrack(track: Track, publication: TrackPublication, participant: LocalParticipant, room: Room) {
        val trackId = publication.sid
        val participantId = participant.identity ?: return
        val sender = (track as? LocalAudioTrack)?.sender ?: (track as? LocalVideoTrack)?.sender
        val isSending = try {
            sender?.track() != null
        } catch (e: IllegalStateException) {
            // A disposed sender sends nothing
            false
        }
        synchronized(senderLock) {
            val frameCryptor = frameCryptors.remove(trackId to participantId) ?: return
            if (isSending) {
                // Unpublished while the sender couldn't be removed (not connected): it still sends, so its cryptor
                // keeps moving with the index until the room is cleaned up.
                frameCryptors[KEPT + keptSenders++ to participantId] = frameCryptor
                return
            }
            // Never disabled first: a disabled cryptor passes frames in the clear, and the sender still sends what it
            // had queued when its track was removed (measured: a republished microphone's last frames left in the
            // clear). Disposing lets go of the Java side only; the sender keeps its transformer, still encrypting.
            disposeSender(frameCryptor)
        }
    }

    /** Under [senderLock]. */
    private fun disposeSender(frameCryptor: FrameCryptor) {
        senderObservers.remove(frameCryptor)
        frameCryptor.dispose()
    }

    /** Whether [prepareSender] installed [frameCryptor] on its sender already. */
    internal fun isPrepared(frameCryptor: FrameCryptor): Boolean = synchronized(senderLock) {
        senderObservers[frameCryptor]?.isPrepared == true
    }

    /**
     * Creates and installs the cryptor as soon as the sender exists, before anything is negotiated for it, so that no
     * frame leaves in the clear. The publication takes it over by the track's client id. Runs on the RTC thread, so it
     * can't overlap the peer connection disposing the sender.
     */
    internal fun prepareSender(sender: RtpSender, participantId: Participant.Identity, cid: String) {
        synchronized(senderLock) {
            // A sender prepared for this track before and never taken over (its rollback was refused): it may still
            // send, so it is kept apart, moving with the index, until the room is cleaned up.
            frameCryptors.remove(PREPARED + cid to participantId)?.let { stale ->
                frameCryptors[KEPT + keptSenders++ to participantId] = stale
            }
            preparedSenders.remove(cid)
        }
        val frameCryptor = addRtpSender(sender, participantId, PREPARED + cid, "", isPrepared = true)
        synchronized(senderLock) {
            preparedSenders[cid] = frameCryptor
        }
        try {
            sender.setFrameTransformer(frameCryptor)
        } catch (e: IllegalStateException) {
            // Disposed if the room was cleaned up meanwhile, and the sender goes with it. Otherwise the publish must fail.
            val isKept = synchronized(senderLock) { preparedSenders[cid] === frameCryptor }
            if (isKept) throw e
        }
    }

    /** The publish failed: nothing will take the prepared cryptor over. */
    internal fun abandonSender(participantId: Participant.Identity, cid: String) {
        synchronized(senderLock) {
            val frameCryptor = preparedSenders.remove(cid) ?: return
            // Gone already if the room was cleaned up meanwhile: never disposed twice.
            frameCryptors.remove(PREPARED + cid to participantId) ?: return
            disposeSender(frameCryptor)
        }
    }

    /**
     * Moves every published track to the key at [keyIndex], which must already be set in the
     * [keyProvider]. [KeyProvider.getLatestKeyIndex] must answer [keyIndex] for the local participant
     * before this is called, so that a track published meanwhile starts there too.
     */
    fun setSenderKeyIndex(keyIndex: Int) {
        val participantId = room?.localParticipant?.identity ?: return
        synchronized(senderLock) {
            for ((key, frameCryptor) in frameCryptors) {
                if (key.second == participantId) {
                    frameCryptor.keyIndex = keyIndex
                }
            }
        }
    }

    private fun e2eeStateFromFrameCryptoState(state: FrameCryptionState?): E2EEState {
        return when (state) {
            FrameCryptionState.NEW -> E2EEState.NEW
            FrameCryptionState.OK -> E2EEState.OK
            FrameCryptionState.KEYRATCHETED -> E2EEState.KEY_RATCHETED
            FrameCryptionState.MISSINGKEY -> E2EEState.MISSING_KEY
            FrameCryptionState.ENCRYPTIONFAILED -> E2EEState.ENCRYPTION_FAILED
            FrameCryptionState.DECRYPTIONFAILED -> E2EEState.DECRYPTION_FAILED
            FrameCryptionState.INTERNALERROR -> E2EEState.INTERNAL_ERROR
            else -> E2EEState.INTERNAL_ERROR
        }
    }

    private fun addRtpSender(
        sender: RtpSender,
        participantId: Participant.Identity,
        trackId: String,
        kind: String,
        isPrepared: Boolean = false,
    ): FrameCryptor {
        val frameCryptor = frameTransformerFactory.createFrameCryptor(
            sender,
            participantId.value,
            algorithm,
            keyProvider.rtcKeyProvider,
        )

        // Once per cryptor, from its creation: states reported before its publication exists are kept, in order.
        val observer = SenderObserver(isPrepared)
        frameCryptor.setObserver(observer)
        synchronized(senderLock) {
            // Read and kept as one step, or setSenderKeyIndex could pass between them and miss this cryptor.
            frameCryptors[trackId to participantId] = frameCryptor
            frameCryptor.isEnabled = enabled
            frameCryptor.keyIndex = keyProvider.getLatestKeyIndex(participantId.value)
            senderObservers[frameCryptor] = observer
        }
        return frameCryptor
    }

    /** Holds a sender cryptor's states until its publication is known, then forwards them, all in order. */
    private class SenderObserver(val isPrepared: Boolean) : FrameCryptor.Observer {
        private val held = mutableListOf<FrameCryptionState>()
        private var target: ((FrameCryptionState) -> Unit)? = null

        @Synchronized
        override fun onFrameCryptionStateChanged(trackId: String, state: FrameCryptionState) {
            LKLog.i { "Sender::onFrameCryptionStateChanged: $trackId, state:  $state" }
            target?.invoke(state) ?: held.add(state)
        }

        @Synchronized
        fun attach(target: (FrameCryptionState) -> Unit) {
            held.forEach(target)
            held.clear()
            this.target = target
        }
    }

    private fun addRtpReceiver(receiver: RtpReceiver, participantId: Participant.Identity, trackId: String, kind: String): FrameCryptor {
        val frameCryptor = frameTransformerFactory.createFrameCryptor(
            receiver,
            participantId.value,
            algorithm,
            keyProvider.rtcKeyProvider,
        )

        frameCryptors[trackId to participantId] = frameCryptor
        frameCryptor.isEnabled = enabled
        frameCryptor.keyIndex = keyProvider.getLatestKeyIndex(participantId.value)
        return frameCryptor
    }

    /**
     * Enable or disable E2EE
     * @param enabled
     */
    fun enableE2EE(enabled: Boolean) {
        this.enabled = enabled
    }

    /**
     * Ratchet key for local participant
     */
    fun ratchetKey() {
        val newKey = keyProvider.ratchetSharedKey()
        LKLog.d { "ratchetSharedKey: newKey: $newKey" }
    }

    /** Lets go of every cryptor, prepared ones too. Safe to call twice. */
    internal fun cleanup() = synchronized(senderLock) {
        for (frameCryptor in frameCryptors.values) {
            frameCryptor.dispose()
        }
        frameCryptors.clear()
        preparedSenders.clear()
        senderObservers.clear()
    }

    internal fun dispose() {
        cleanup()
        dataPacketCryptorManager.dispose()
    }

    fun encrypt(byteArray: ByteArray): EncryptedPacket? {
        val participantId = room?.localParticipant?.identity ?: Participant.Identity("")
        return dataPacketCryptorManager.encrypt(
            participantId,
            keyIndex = keyProvider.getLatestKeyIndex(participantId.value),
            payload = byteArray,
        )
    }

    fun decrypt(participantId: Participant.Identity, packet: EncryptedPacket): ByteArray? {
        return dataPacketCryptorManager.decrypt(
            participantId = participantId,
            packet = packet,
        )
    }

    private companion object {
        const val PREPARED = "prepared:"
        const val KEPT = "kept:"
    }

    @AssistedFactory
    interface Factory {
        fun create(
            @Assisted keyProvider: KeyProvider,
        ): E2EEManager
    }
}
