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

package io.livekit.android.webrtc

import io.livekit.android.audio.AudioProcessorInterface
import livekit.org.webrtc.ExternalAudioProcessingFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.mockito.Mockito.mockConstruction
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify

/**
 * One native factory and one pair of bridges for the process (Spiral): each more kept two JNI global references for good.
 * The only test that makes the real one: it is made once per process, here as a mock.
 */
class CustomAudioProcessingFactoryTest {
    @Test
    fun everyRoomUsesTheOneNativeFactoryAndItsTwoBridges() {
        mockConstruction(ExternalAudioProcessingFactory::class.java).use { made ->
            val first = CustomAudioProcessingFactory()
            val second = CustomAudioProcessingFactory()
            assertSame(first.getAudioProcessingFactory(), second.getAudioProcessingFactory())

            val noiseSuppression = mock<AudioProcessorInterface>()
            first.capturePostProcessor = mock()
            second.capturePostProcessor = noiseSuppression
            second.renderPreProcessor = mock()

            assertEquals(1, made.constructed().size)
            val native = made.constructed().single()
            val capture = argumentCaptor<ExternalAudioProcessingFactory.AudioProcessing>()
            verify(native, times(1)).setCapturePostProcessing(capture.capture())
            verify(native, times(1)).setRenderPreProcessing(any())
            // The room's processor is reached through the bridge
            capture.firstValue.initialize(48_000, 1)
            verify(noiseSuppression).initializeAudioProcessing(48_000, 1)
        }
    }
}
