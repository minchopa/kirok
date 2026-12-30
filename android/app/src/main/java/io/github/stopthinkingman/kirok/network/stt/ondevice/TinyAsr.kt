package io.github.stopthinkingman.kirok.network.stt.ondevice

/** TinyASR (Korean), in the same native library as [RustAudio] (`android/rust/kirok-audio/src/tiny.rs`). One thread at a time. */
internal class TinyAsr private constructor(private var handle: Long) : AutoCloseable {
    /** A piece of a word; one that starts a word begins with a space. */
    data class Piece(val atMs: Long, val text: String)

    fun transcribe(samples: FloatArray): List<Piece> {
        check(handle != 0L) { "closed" }
        return parse(nativeSegment(handle, samples) ?: error("TinyASR stopped"))
    }

    override fun close() {
        val h = handle
        handle = 0L
        if (h != 0L) nativeFree(h)
    }

    companion object {
        /** It reads another version of Silero VAD than sherpa-onnx is given. */
        const val VAD = "silero-vad-v5"

        /** Null when the library is missing or a file cannot be read. */
        fun open(model: String, vad: String, threads: Int): TinyAsr? {
            if (!RustAudio.available) return null
            return nativeLoad(model, vad, threads).takeIf { it != 0L }?.let(::TinyAsr)
        }

        fun parse(lines: String): List<Piece> = lines.split('\n').mapNotNull { l ->
            val tab = l.indexOf('\t')
            val at = if (tab > 0) l.substring(0, tab).toLongOrNull() else null
            if (at == null || l.length == tab + 1) null else Piece(at, l.substring(tab + 1))
        }

        @JvmStatic private external fun nativeLoad(model: String, vad: String, threads: Int): Long
        @JvmStatic private external fun nativeSegment(handle: Long, samples: FloatArray): String?
        @JvmStatic private external fun nativeFree(handle: Long)
    }
}
