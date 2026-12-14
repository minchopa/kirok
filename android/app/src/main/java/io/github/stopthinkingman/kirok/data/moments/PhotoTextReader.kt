package io.github.stopthinkingman.kirok.data.moments

import android.content.Context
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import kotlin.coroutines.resume

/**
 * On-device text recognition (ML Kit Korean, model delivered by Play services, §11-2). Nothing leaves the phone.
 * Failure or no text → null (the photo is still kept for the timeline/export).
 */
class PhotoTextReader(private val context: Context) {
    suspend fun read(file: File): String? = runCatching {
        val image = InputImage.fromFilePath(context, Uri.fromFile(file))
        val recognizer = TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
        try {
            suspendCancellableCoroutine { cont ->
                recognizer.process(image)
                    .addOnSuccessListener { cont.resume(it.text.trim().take(2000).ifBlank { null }) }
                    .addOnFailureListener { cont.resume(null) }
            }
        } finally {
            recognizer.close()
        }
    }.getOrNull()
}
