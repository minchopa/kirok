package io.github.stopthinkingman.kirok.network.gdrive

import kotlinx.serialization.Serializable

@Serializable
data class DriveFile(
    val id: String = "",
    val name: String = "",
    /** Drive returns int64 as a string. */
    val size: String? = null,
    val createdTime: String = "",
    val parents: List<String> = emptyList(),
    val appProperties: Map<String, String> = emptyMap(),
    /** True when the file is in the trash (explicitly or through a trashed parent). */
    val trashed: Boolean = false,
) {
    val sizeBytes: Long? get() = size?.toLongOrNull()
}

@Serializable
data class DriveFileList(
    val nextPageToken: String? = null,
    val files: List<DriveFile> = emptyList(),
)

@Serializable
data class DriveAbout(val user: DriveUser? = null)

@Serializable
data class DriveUser(val emailAddress: String = "")

@Serializable
data class UploadMeta(
    val name: String,
    val parents: List<String>? = null,
    val appProperties: Map<String, String> = emptyMap(),
    val mimeType: String? = null,
)

@Serializable
data class UploadedFile(val id: String = "")

@Serializable
data class DriveErrorBody(val error: DriveErrorEnvelope? = null)

@Serializable
data class DriveErrorEnvelope(
    val code: Int = 0,
    val message: String = "",
    val status: String = "",
    val errors: List<DriveErrorItem> = emptyList(),
)

@Serializable
data class DriveErrorItem(val reason: String = "", val message: String = "")

/** What a chunk PUT or a status query concluded. */
sealed class UploadOutcome {
    data class Done(val fileId: String, val size: Long) : UploadOutcome()
    /** The run stopped between chunks (deadline / restore): continue from [offset] with the same session URI. */
    data class Incomplete(val offset: Long) : UploadOutcome()
    /** The session is gone (404): discard the session URI and start a new upload with the same pending file. */
    object Expired : UploadOutcome()
}

sealed class UploadStatus {
    data class Resume(val offset: Long) : UploadStatus()
    data class Complete(val fileId: String?, val size: Long) : UploadStatus()
    object Expired : UploadStatus()
}
