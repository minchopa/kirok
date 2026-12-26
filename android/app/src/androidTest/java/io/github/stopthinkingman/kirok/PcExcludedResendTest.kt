package io.github.stopthinkingman.kirok

import android.app.Application
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.db.SummaryEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.ui.detail.DetailViewModel
import io.github.stopthinkingman.kirok.ui.home.HomeViewModel
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/** "PC 자동 저장 제외" also holds for "PC에 다시 저장" and the bulk save. Emulator only: it writes settings and recordings. */
@RunWith(AndroidJUnit4::class)
class PcExcludedResendTest {
    @Test fun anExcludedRecordingIsNeverSentAgain() = runBlocking {
        assumeTrue("emulator only", Build.HARDWARE == "ranchu")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val g = app.graph
        val sent = CopyOnWriteArrayList<String>()
        // Stands in for the bridge: nothing leaves the phone.
        val http = OkHttpClient.Builder().addInterceptor { c ->
            sent += c.request().url.encodedPath
            Response.Builder().request(c.request()).protocol(Protocol.HTTP_1_1).code(202).message("ok")
                .body("""{"queued":1}""".toResponseBody("application/json".toMediaType())).build()
        }.build()
        AppGraph::class.java.getDeclaredField("http\$delegate").apply { isAccessible = true }.set(g, lazyOf(http))
        g.settings.setBridge("https://bridge.test", "synthetic")
        suspend fun add(name: String): Long {
            val id = g.db.recordings().insert(
                RecordingEntity(
                    mediaUri = "file:///none/$name-${System.nanoTime()}", displayName = name, source = RecordingSource.VOICE, sizeBytes = 1,
                    durationMs = 1_000, dateAddedSec = 1, state = RecordingState.DONE, transcriptText = name,
                ),
            )
            g.db.summaries().insert(
                SummaryEntity(
                    recordingId = id, templateKey = "builtin:memo", templateName = "메모", templateHash = "", type = "memo",
                    state = SummaryEntity.STATE_DONE, resultJson = """{"title":"$name","type":"MEMO","summary":"요약","keywords":[]}""",
                ),
            )
            return id
        }
        val excluded = add("excluded"); val normal = add("normal")
        g.settings.setSummaryNoSink(excluded, true)

        DetailViewModel(app, excluded).deliverToSinks().join()
        assertEquals("detail, excluded", emptyList<String>(), sent)
        val home = HomeViewModel(app)
        home.deliverSinks(listOf(excluded)).join()
        assertEquals("bulk, excluded only", emptyList<String>(), sent)
        home.deliverSinks(listOf(excluded, normal)).join()
        assertEquals("bulk, one of two", listOf("/v1/sinks/deliver"), sent)
        // Allowed again: sent.
        g.settings.setSummaryNoSink(excluded, false)
        DetailViewModel(app, excluded).deliverToSinks().join()
        assertEquals("detail, allowed again", 2, sent.size)
    }
}
