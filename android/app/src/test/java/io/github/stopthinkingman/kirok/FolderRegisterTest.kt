package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.WatchSourceEntity
import io.github.stopthinkingman.kirok.data.model.RecordingType
import io.github.stopthinkingman.kirok.data.templates.TemplateKey
import io.github.stopthinkingman.kirok.ui.folders.BackfillEstimate
import io.github.stopthinkingman.kirok.ui.folders.RegisterPlanner
import io.github.stopthinkingman.kirok.worker.IngestCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** §3.3 picker → source kind, §4.5 confirmation sheet numbers, §5.2 template keys. */
class FolderRegisterTest {
    private val ext = "com.android.externalstorage.documents"

    @Test fun internalStorageBecomesMediaStore() {
        val t = RegisterPlanner.plan("tree://a", ext, "primary:Recordings/Call", emptySet())
        assertEquals(WatchSourceEntity.KIND_MEDIASTORE, t.kind)
        assertEquals("external_primary", t.volume)
        assertEquals("Recordings/Call/", t.relativePath)
        assertEquals("Call", t.displayName)
        assertEquals("tree://a", t.treeUri) // kept for the auxiliary scan
    }

    @Test fun indexedSdCardIsMediaStoreOtherwiseSaf() {
        val sd = RegisterPlanner.plan("tree://b", ext, "1234-ABCD:Meetings/회의록", setOf("external_primary", "1234-abcd"))
        assertEquals(WatchSourceEntity.KIND_MEDIASTORE, sd.kind)
        assertEquals("1234-abcd", sd.volume)
        assertEquals(WatchSourceEntity.KIND_SAF, RegisterPlanner.plan("tree://b", ext, "1234-ABCD:Meetings", setOf("external_primary")).kind)
        assertEquals(WatchSourceEntity.KIND_SAF, RegisterPlanner.plan("tree://c", "com.google.android.apps.docs.storage", "doc=1", emptySet()).kind)
        // volume root has no RELATIVE_PATH to match on → SAF
        assertEquals(WatchSourceEntity.KIND_SAF, RegisterPlanner.plan("tree://d", ext, "primary:", emptySet()).kind)
    }

    private fun c(d: Long) = IngestCandidate("u$d", "n", null, null, null, 1, d, null, 1)

    @Test fun backfillEstimateGatesAutoProcessing() {
        val est = BackfillEstimate.of(listOf(c(60 * 60_000L), c(30 * 60_000L)), budgetMicros = 10_000_000, spentMicros = 1_000_000)
        assertEquals(2, est.count)
        assertEquals(90 * 60_000L, est.knownMs)
        assertEquals(9_000_000, est.remainingMicros)
        assertTrue(est.costMicros > 0)
        assertTrue(est.autoAllowed)
        assertNull(est.blockReason)
        // over budget → auto disabled with a reason
        val over = BackfillEstimate.of(listOf(c(60 * 60_000L)), budgetMicros = 1, spentMicros = 0)
        assertFalse(over.autoAllowed)
        assertTrue(over.blockReason!!.contains("예산"))
        // SAF files without duration: cost unknown → only "목록에만 넣기"
        val unknown = BackfillEstimate.of(listOf(c(0), c(60_000)), 10_000_000, 0)
        assertEquals(1, unknown.unknownDuration)
        assertFalse(unknown.autoAllowed)
        assertFalse(BackfillEstimate.of(emptyList(), 10_000_000, 0).autoAllowed)
    }

    @Test fun templateKeys() {
        assertEquals(TemplateKey.Builtin(RecordingType.MEETING), TemplateKey.parse("builtin:meeting"))
        assertEquals("builtin:meeting", TemplateKey.of(RecordingType.MEETING).key)
        assertEquals(TemplateKey.Custom(7), TemplateKey.parse("custom:7"))
        assertNull(TemplateKey.parse("custom:0"))
        assertNull(TemplateKey.parse("builtin:custom"))
        assertNull(TemplateKey.parse("builtin:nope"))
        assertNull(TemplateKey.parse(null))
    }
}
