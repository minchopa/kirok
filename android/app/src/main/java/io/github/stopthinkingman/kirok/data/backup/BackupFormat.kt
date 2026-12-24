package io.github.stopthinkingman.kirok.data.backup

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Backup format 1 (BACKUP_PLAN §2): JSON + content-addressed objects. The format is our own DTO, independent of the
 * Room schema version; readers ignore unknown fields and default missing ones.
 */
object BackupFormat {
    const val KIND = "kirok-backup"
    const val FORMAT = 1
    const val ROOM_SCHEMA = 7

    /** Decompressed caps (zip bomb): a unit / global object, a photo (§3.8). */
    const val MAX_UNIT_BYTES = 64L * 1024 * 1024
    const val MAX_PHOTO_BYTES = 10L * 1024 * 1024
    /** Child rows per table per unit (R-6), on top of the existing per-kind caps. */
    const val MAX_CHILD_ROWS = 10_000

    val HASH = Regex("^[0-9a-f]{64}$")
    val DEVICE_ID = Regex("^[0-9a-f]{32}$")
    val SNAPSHOT_ID = Regex("^[0-9]{8}T[0-9]{6}Z-[0-9a-f]{8}$")

    fun isHash(s: String?) = s != null && HASH.matches(s)
    fun isSnapshotId(s: String?) = s != null && SNAPSHOT_ID.matches(s)

    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        coerceInputValues = true
    }

    fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).hex()

    fun sha256(file: File): String = file.inputStream().use { sha256(it) }

    fun sha256(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().hex()
    }

    fun ByteArray.hex(): String {
        val out = CharArray(size * 2)
        val digits = "0123456789abcdef"
        for (i in indices) {
            val v = this[i].toInt() and 0xff
            out[i * 2] = digits[v ushr 4]
            out[i * 2 + 1] = digits[v and 0x0f]
        }
        return String(out)
    }

    /** gzip with a fixed header (no mtime), so the same JSON always gives the same object hash. */
    fun gzip(text: String): ByteArray {
        val bos = ByteArrayOutputStream(maxOf(256, text.length / 4))
        GZIPOutputStream(bos).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return bos.toByteArray()
    }

    /** Inflates at most [cap] bytes; more → [BackupException.Corrupt] (the declared size is never trusted). */
    fun gunzip(bytes: InputStream, cap: Long = MAX_UNIT_BYTES): String {
        val out = ByteArrayOutputStream()
        GZIPInputStream(bytes).use { gz -> copyCapped(gz, out, cap) }
        return out.toString(Charsets.UTF_8.name())
    }

    fun copyCapped(input: InputStream, out: java.io.OutputStream, cap: Long): Long {
        val buf = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) return total
            total += n
            if (total > cap) throw BackupException.Corrupt("too_large")
            out.write(buf, 0, n)
        }
    }

    /** The manifest reader rule (§2.2): another kind or a newer minimum reader → refuse, never a destructive fallback. */
    fun checkReadable(m: SnapshotManifest) {
        if (m.kind != KIND) throw BackupException.NotABackup()
        if (m.minReaderFormat > FORMAT) throw BackupException.NewerFormat()
        if (m.format < 1) throw BackupException.NotABackup()
    }

    fun parseManifest(text: String): SnapshotManifest {
        val m = runCatching { json.decodeFromString(SnapshotManifest.serializer(), text) }.getOrElse { throw BackupException.NotABackup() }
        checkReadable(m)
        // The id names restore staging and commit marks: only the exact generated shape (never "", "..", "a/b").
        if (!isSnapshotId(m.snapshotId)) throw BackupException.Corrupt("snapshot_id")
        val bad = m.units.any { u -> !isHash(u.objectSha) || u.photos.any { !isHash(it) } || (u.audio != null && !isHash(u.audio.sha256)) } ||
            m.globals.all().any { !isHash(it) }
        if (bad) throw BackupException.Corrupt("bad_hash")
        return m
    }

    fun snapshotId(nowMs: Long, random: ByteArray): String {
        val t = java.time.Instant.ofEpochMilli(nowMs).atZone(java.time.ZoneOffset.UTC)
        return "%04d%02d%02dT%02d%02d%02dZ-%s".format(t.year, t.monthValue, t.dayOfMonth, t.hour, t.minute, t.second, random.copyOf(4).hex())
    }
}

/** Counts how many bytes went through, for progress and caps. */
class CountingInputStream(input: InputStream) : FilterInputStream(input) {
    var count = 0L
        private set
    override fun read(): Int = super.read().also { if (it >= 0) count++ }
    override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count += it }
}

sealed class BackupException(val reason: String, message: String) : Exception(message) {
    class NotABackup : BackupException("not_a_backup", "손상되었거나 Kirok 백업이 아닙니다")
    class NewerFormat : BackupException("newer_format", "더 새 버전의 앱에서 만든 백업입니다. 앱을 업데이트해 주세요")
    class Corrupt(detail: String) : BackupException(detail, "손상되었거나 Kirok 백업이 아닙니다")
    class SecretLeak : BackupException("secret", "백업 내용에 API 키나 PC 연결 정보와 같은 문자열이 있어 백업을 멈췄습니다. 메모·제목에서 지운 뒤 다시 시도해 주세요")
    class WrongPassword : BackupException("password", "암호가 맞지 않거나 파일이 손상되었습니다")
    class NoSpace : BackupException("space", "저장 공간이 부족합니다")
    class Busy : BackupException("busy", "다른 백업이나 복원이 진행 중입니다")
    class KeyLost : BackupException("key_lost", "암호 정보를 읽을 수 없어 저장하지 않았습니다. 암호를 다시 입력해 주세요")
    class FolderLost : BackupException("folder", "백업 폴더에 접근할 수 없습니다. 폴더를 다시 지정해 주세요")
    class WifiOnly : BackupException("wifi_only", "Wi‑Fi에 연결되면 Google Drive에서 복원할 수 있습니다")
    class ExportFailed : BackupException("export_failed", "녹음 일부를 읽지 못해 백업을 중단했습니다. 다음에 다시 시도해 주세요")
}

@Serializable
data class DeviceInfo(
    val id: String,
    val name: String = "",
    @SerialName("app_version") val appVersion: String = "",
    @SerialName("app_version_code") val appVersionCode: Int = 0,
)

@Serializable
data class BackupCounts(val recordings: Int = 0, val tombstones: Int = 0, val audio: Int = 0, val photos: Int = 0)

@Serializable
data class AudioRef(val sha256: String, val bytes: Long = 0, val mime: String = "audio/mp4")

@Serializable
data class UnitRef(
    val key: String,
    @SerialName("object") val objectSha: String,
    val bytes: Long = 0,
    val tombstone: Boolean = false,
    /** Only when the audio really is in the backup (never `{}`: the bridge reads a present object as a reference). */
    val audio: AudioRef? = null,
    val photos: List<String> = emptyList(),
)

@Serializable
data class BackupGlobals(
    val templates: String? = null,
    val glossary: String? = null,
    val collections: String? = null,
    val sources: String? = null,
    val ledger: String? = null,
    val settings: String? = null,
    @SerialName("ask_threads") val askThreads: List<String> = emptyList(),
    /** Global voice profiles and samples (VOICE_FINGERPRINT_PLAN §3). */
    val voice: String? = null,
    /**
     * M2 단어 등록 추천 rows. A new slot within format 1: older app readers ignore unknown keys (`ignoreUnknownKeys`),
     * and the bridge keeps every hash found in an unknown global slot (snapshots.go `default:` branch).
     */
    @SerialName("term_suggestions") val termSuggestions: String? = null,
) {
    fun all(): List<String> = listOfNotNull(templates, glossary, collections, sources, ledger, settings, voice, termSuggestions) + askThreads
}

@Serializable
data class SnapshotManifest(
    val kind: String = BackupFormat.KIND,
    val format: Int = BackupFormat.FORMAT,
    @SerialName("min_reader_format") val minReaderFormat: Int = 1,
    @SerialName("snapshot_id") val snapshotId: String = "",
    @SerialName("created_at") val createdAt: String = "",
    val device: DeviceInfo = DeviceInfo(""),
    @SerialName("room_schema") val roomSchema: Int = BackupFormat.ROOM_SCHEMA,
    @SerialName("includes_audio") val includesAudio: Boolean = false,
    val counts: BackupCounts = BackupCounts(),
    val units: List<UnitRef> = emptyList(),
    val globals: BackupGlobals = BackupGlobals(),
) {
    /** Every object hash referenced (units, photos, globals) — not audio. */
    fun objectHashes(): Set<String> = buildSet {
        units.forEach { add(it.objectSha); addAll(it.photos) }
        addAll(globals.all())
    }

    fun audioHashes(): Set<String> = units.mapNotNullTo(linkedSetOf()) { it.audio?.sha256 }
}

/** One recording with all its child rows (§2.3). Rows are column → SQLite value, original ids kept for remapping. */
@Serializable
data class UnitObject(
    val kind: String = "unit",
    val key: String,
    @SerialName("src_uri") val srcUri: String? = null,
    val tombstone: Boolean = false,
    val recording: JsonObject,
    /** Table name → rows ([BackupTables.UNIT_CHILDREN]); `moments` rows carry `photo` (object hash) instead of a path. */
    val children: Map<String, List<JsonObject>> = emptyMap(),
)

@Serializable
data class RowsObject(val kind: String, val rows: List<JsonObject> = emptyList())

@Serializable
data class AskThreadObject(
    val kind: String = "ask_thread",
    val thread: JsonObject,
    val messages: List<JsonObject> = emptyList(),
    val sources: List<JsonObject> = emptyList(),
)

@Serializable
data class SettingsObject(val kind: String = "settings", val values: JsonObject = JsonObject(emptyMap()))

@Serializable
data class VoiceObject(
    val kind: String = "voice",
    val profiles: List<JsonObject> = emptyList(),
    /** Voice sample rows; `vector` is a base64 string of the little-endian float32 blob. */
    val samples: List<JsonObject> = emptyList(),
    /**
     * v0.11.0: samples added by a sure automatic match, with the speaker they came from. Apart from [samples] on
     * purpose: v0.10.1 does not know this list and leaves it out, where it would take them for confirmed voices.
     */
    @SerialName("auto_samples") val autoSamples: List<JsonObject> = emptyList(),
)
