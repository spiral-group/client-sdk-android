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

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Against the real `livekit.org.webrtc.FrameCryptor` of the WebRTC build this SDK ships: the members FrameCryptorObservers
 * needs are there. A WebRTC update that moves them fails here, instead of quietly bringing back a leaked observer per call.
 */
class FrameCryptorObserversTest {
    @Test
    fun webRtcsFrameCryptorHasWhatTheObserversNeed() {
        assertTrue(SpiralFrameCryptors.areObserversReleasable)
    }
}
