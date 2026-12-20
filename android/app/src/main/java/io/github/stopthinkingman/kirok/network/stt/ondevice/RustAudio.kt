package io.github.stopthinkingman.kirok.network.stt.ondevice

import java.nio.ByteBuffer

/**
 * JNI binding of the Rust decode core (`android/rust/kirok-audio`, symphonia): AAC-LC in MP4, MP3, WAV and FLAC to
 * 16 kHz mono float. The fd stays owned by the caller's ParcelFileDescriptor (the native side works on a dup).
 * [available] is false when the library is missing (a build without the Rust step) or fails to load; callers then
 * use MediaCodec.
 */
internal object RustAudio {
    val available: Boolean by lazy {
        try {
            System.loadLibrary("kirok_audio")
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 1 = supported here, 0 = not supported, -1 = error. */
    @JvmStatic external fun nativeProbe(fd: Int): Int

    /** Decoder handle, or 0 when the file cannot be opened here. */
    @JvmStatic external fun nativeOpen(fd: Int): Long

    /** Fills [buffer] (direct, native-order float32); samples written, fewer than it holds only at the end; -1 = error. */
    @JvmStatic external fun nativeRead(handle: Long, buffer: ByteBuffer): Int

    /** Text of the last [nativeRead] error on [handle], or null. */
    @JvmStatic external fun nativeLastError(handle: Long): String?

    @JvmStatic external fun nativeClose(handle: Long)
}
