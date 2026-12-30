package io.github.stopthinkingman.kirok.report

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json

/**
 * Error report, schema 1: every field that can ever leave the phone. Texts exist only as the checked types below, so a
 * transcript, a name or a path has nowhere to go; everything else is a number or one of a fixed list.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class Report(
    @EncodeDefault val schema: Int = SCHEMA,
    val reportId: ReportId,
    val kind: ReportKind,
    val app: ReportApp,
    val device: ReportDevice,
    val domain: ReportDomain,
    val code: ReportCode,
    val httpStatus: Int? = null,
    val engineModel: ReportModel? = null,
    /** With [exit], only for a process that ended by itself. */
    val stage: ReportStage? = null,
    val exit: ReportExit? = null,
    /** Class names of the exception and its causes. */
    @EncodeDefault val exceptions: List<ClassName> = emptyList(),
    @EncodeDefault val frames: List<ReportFrame> = emptyList(),
    @EncodeDefault val count: Int = 1,
    val day: ReportDay,
) {
    init {
        require(schema == SCHEMA)
        require(httpStatus == null || httpStatus in 100..599 && httpStatus !in 200..299)
        require(exceptions.size <= MAX_EXCEPTIONS && frames.size <= MAX_FRAMES)
        require(count in 1..MAX_COUNT)
        val ended = kind == ReportKind.NATIVE_EXIT || kind == ReportKind.ANR
        require(ended == (stage != null) && ended == (exit != null))
    }

    companion object {
        const val SCHEMA = 1
        const val MAX_BYTES = 8192
        const val MAX_EXCEPTIONS = 3
        const val MAX_FRAMES = 30
        const val MAX_COUNT = 999

        /** Unknown fields are refused on reading, absent optional ones are left out on writing. */
        val json = Json { explicitNulls = false }

        fun encode(r: Report): String = json.encodeToString(serializer(), r)

        /** Throws when anything about [text] is not schema 1 to the letter. */
        fun decode(text: String): Report = json.decodeFromString(serializer(), text).also {
            // Numbers in quotes, explicit nulls and spaces are read as well, but never written.
            require(encode(it) == text)
        }
    }
}

@Serializable
data class ReportApp(val versionName: VersionName, val versionCode: Int, val flavor: ReportFlavor, val buildId: BuildId) {
    init { require(versionCode in 1..99_999) }
}

@Serializable
data class ReportDevice(val sdk: Int, val abi: ReportAbi, val maker: DeviceMaker, val model: DeviceModel) {
    init { require(sdk in 33..45) }
}

/** Numbers of ApplicationExitInfo: why the process ended, and the signal. */
@Serializable
data class ReportExit(val reason: Int, val status: Int) {
    init { require(reason in 0..20 && status in -1..255) }
}

/** [l] is a position in the bytecode, not a source line: only the build's mapping.txt turns it into one. */
@Serializable
data class ReportFrame(val c: ClassName, val m: MethodName, val l: Int) {
    init { require(l in -2..99_999) }

    companion object { val OTHER = ReportFrame(ClassName.OTHER, MethodName.OTHER, 0) }
}

private val REPORT_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")
private val VERSION_NAME = Regex("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}")
private val BUILD_ID = Regex("[0-9a-f]{7,12}")
private val DAY = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val MAKER = Regex("[a-z0-9]{1,20}")
private val MODEL = Regex("[A-Za-z0-9 _-]{1,32}")
private val CLASS_NAME = Regex("[A-Za-z0-9_.$-]{1,200}")
private val METHOD_NAME = Regex("[A-Za-z0-9_$<>-]{1,160}")

@Serializable @JvmInline
value class ReportId(val value: String) { init { require(REPORT_ID.matches(value)) } }

@Serializable @JvmInline
value class VersionName(val value: String) { init { require(VERSION_NAME.matches(value)) } }

@Serializable @JvmInline
value class BuildId(val value: String) { init { require(BUILD_ID.matches(value)) } }

/** UTC. The time of day is never sent. */
@Serializable @JvmInline
value class ReportDay(val value: String) { init { require(DAY.matches(value)) } }

@Serializable @JvmInline
value class DeviceMaker(val value: String) { init { require(MAKER.matches(value)) } }

@Serializable @JvmInline
value class DeviceModel(val value: String) { init { require(MODEL.matches(value)) } }

/** A class of this app, the system or a known library, or [OTHER]. */
@Serializable @JvmInline
value class ClassName(val value: String) {
    init { require(value == "other" || allowed(value)) }

    companion object {
        const val APP = "io.github.stopthinkingman.kirok."
        private val PREFIXES = listOf(
            APP, "android.", "androidx.", "java.", "javax.", "kotlin.", "kotlinx.", "okhttp3.", "okio.", "com.k2fsa.",
            "com.android.", "com.google.", "org.json.", "dalvik.", "libcore.", "sun.",
        )
        val OTHER = ClassName("other")

        private fun allowed(name: String) = CLASS_NAME.matches(name) && PREFIXES.any(name::startsWith)

        fun of(name: String): ClassName = if (allowed(name)) ClassName(name) else OTHER
    }
}

@Serializable @JvmInline
value class MethodName(val value: String) {
    init { require(METHOD_NAME.matches(value)) }

    companion object {
        val OTHER = MethodName("other")

        fun of(name: String): MethodName = if (METHOD_NAME.matches(name)) MethodName(name) else OTHER
    }
}

/** Something of a fixed list, written as [wire]. */
interface Wire { val wire: String }

abstract class WireSerializer<T>(name: String, private val all: List<T>) : KSerializer<T> where T : Enum<T>, T : Wire {
    override val descriptor = PrimitiveSerialDescriptor("report.$name", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: T) = encoder.encodeString(value.wire)
    override fun deserialize(decoder: Decoder): T = decoder.decodeString().let { w -> all.single { it.wire == w } }
}

@Serializable(ReportKind.S::class)
enum class ReportKind : Wire {
    CRASH, NATIVE_EXIT, ANR, ERROR;

    override val wire = name.lowercase()
    object S : WireSerializer<ReportKind>("kind", entries)
}

@Serializable(ReportFlavor.S::class)
enum class ReportFlavor : Wire {
    GITHUB, PLAY;

    override val wire = name.lowercase()
    object S : WireSerializer<ReportFlavor>("flavor", entries)
}

@Serializable(ReportAbi.S::class)
enum class ReportAbi(override val wire: String) : Wire {
    ARM64("arm64-v8a"), ARM("armeabi-v7a"), X86_64("x86_64"), X86("x86");

    object S : WireSerializer<ReportAbi>("abi", entries)
}

/** [network]: an IOException there says something about the connection, not about the app. */
@Serializable(ReportDomain.S::class)
enum class ReportDomain(val network: Boolean) : Wire {
    TRANSCRIBE_GEMINI(true), TRANSCRIBE_MAI(true), TRANSCRIBE_ONDEVICE(false), TRANSCRIBE_PC(true),
    SUMMARY(true), CORRECT(true), ASK(true), BACKUP_DRIVE(true), BACKUP_PC(true),
    DIARIZE(false), VOICE(false), UPDATE(true), DB(false), CRASH(false);

    override val wire = name.lowercase()
    object S : WireSerializer<ReportDomain>("domain", entries)
}

/** What native code was doing. One byte in a file, so that the next process can tell where this one ended. */
@Serializable(ReportStage.S::class)
enum class ReportStage : Wire {
    IDLE, ONDEVICE_STT, DIARIZE, VOICE_EMBED, AUDIO_DECODE;

    override val wire = name.lowercase()
    object S : WireSerializer<ReportStage>("stage", entries)
}

/** Models this app was built with. One the user typed in, or that a later catalog brought, is [CUSTOM]. */
@Serializable(ReportModel.S::class)
enum class ReportModel(override val wire: String) : Wire {
    GEMINI_TRANSCRIBE_1("gemini-transcribe-1"),
    MAI_TRANSCRIBE_2_5("mai-transcribe-2.5"),
    SENSE_VOICE("sense-voice-2024-07-17"),
    WHISPER_TINY("whisper-tiny"),
    WHISPER_LARGE_V3_TURBO("whisper-large-v3-turbo"),
    NEMOTRON_3_5("nemotron-3.5-asr-streaming-0.6b"),
    TINYASR_KO("tinyasr-ko"),
    PARAKEET_V3("parakeet-tdt-0.6b-v3"),
    PARAKEET_V2("parakeet-tdt-0.6b-v2"),
    PARAKEET_UNIFIED_EN("parakeet-unified-en-0.6b"),
    CUSTOM("custom");

    object S : WireSerializer<ReportModel>("engineModel", entries)
}
