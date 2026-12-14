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

import io.livekit.android.util.LKLog
import livekit.org.webrtc.FrameCryptor
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Sets a cryptor's observer so that [FrameCryptor.dispose] lets it go. WebRTC's `FrameCryptor.setObserver` drops the
 * native observer that `nativeSetObserver` returns instead of keeping it in `observerPtr`, so `dispose` never releases it:
 * one JNI global reference (and the observer it holds) leaked per cryptor, every call. This keeps the pointer where
 * `dispose` looks. Should WebRTC's internals not be there (another WebRTC build), it falls back to `setObserver`.
 * `setObserver` itself is untouched: WebRTC's, in its AAR.
 */
internal object FrameCryptorObservers {
    private val internals: Triple<Method, Field, Field>? = try {
        val type = FrameCryptor::class.java
        Triple(
            type.getDeclaredMethod("nativeSetObserver", Long::class.javaPrimitiveType, FrameCryptor.Observer::class.java)
                .apply { isAccessible = true },
            type.getDeclaredField("nativeFrameCryptor").apply { isAccessible = true },
            type.getDeclaredField("observerPtr").apply { isAccessible = true },
        )
    } catch (e: ReflectiveOperationException) {
        LKLog.w(e) { "FrameCryptor's internals not found: its observer will leak" }
        null
    }

    /** Whether WebRTC's internals were found, so that observers are released; false means one leaks per cryptor. */
    val isReleasable: Boolean get() = internals != null

    fun set(frameCryptor: FrameCryptor, observer: FrameCryptor.Observer) {
        val (nativeSetObserver, nativeFrameCryptor, observerPtr) = internals ?: return frameCryptor.setObserver(observer)
        val native = nativeFrameCryptor.getLong(frameCryptor)
        // No native cryptor: a disposed one, which setObserver refuses as such (or a test's mock, which records it)
        if (native == 0L) return frameCryptor.setObserver(observer)
        // Set once per cryptor here; a second observer would replace the first in the native cryptor, so keep that rule
        check(observerPtr.getLong(frameCryptor) == 0L) { "FrameCryptor already has an observer." }
        observerPtr.setLong(frameCryptor, nativeSetObserver.invoke(null, native, observer) as Long)
    }
}

/**
 * Spiral: whether this build releases its cryptors' observers ([FrameCryptorObservers]). False after a WebRTC update that
 * moved its internals, or a release build whose R8 rules lost them: each call then leaks an observer per cryptor again. Read
 * by the app, which reports it (LiveKit's own log is off by default). Says nothing about any call or participant.
 */
object SpiralFrameCryptors {
    @JvmStatic
    val areObserversReleasable: Boolean get() = FrameCryptorObservers.isReleasable
}
