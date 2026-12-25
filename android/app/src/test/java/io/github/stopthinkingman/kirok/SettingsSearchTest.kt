package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.ui.report.ReportConsentText
import io.github.stopthinkingman.kirok.ui.settings.SecretDrafts
import io.github.stopthinkingman.kirok.ui.settings.SettingsEntry
import io.github.stopthinkingman.kirok.ui.settings.SettingsIndex
import io.github.stopthinkingman.kirok.ui.settings.SettingsSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsSearchTest {
    private val src = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
    private fun find(q: String) = SettingsIndex.find(q, selfUpdate = true, speakerModel = true, errorReports = true)

    @Test fun `spaces, case and the special hyphen do not matter`() {
        assertEquals("Wi‑Fi에서만 전사·요약", find("wifi").first { it.section == SettingsSection.NETWORK }.row)
        assertEquals(find("녹음버튼"), find("녹음 버튼"))
        assertTrue(find("openrouter").any { it.section == SettingsSection.STT })
        assertTrue(find("  ").isEmpty())
        assertTrue(find("없는설정이름").isEmpty())
    }

    @Test fun `a hit in the name comes before one in the explanation`() {
        val names = find("화자 분리").map { SettingsIndex.plain(it.row).contains("화자분리") }
        assertEquals(names.sortedDescending(), names)
    }

    @Test fun `every category can be found and only the github build finds the update check`() {
        assertEquals(SettingsSection.entries.toSet(), SettingsIndex.entries.map { it.section }.toSet())
        assertTrue(find("업데이트 확인").any { it.needs == SettingsEntry.Needs.SELF_UPDATE })
        assertTrue(SettingsIndex.find("업데이트 확인", selfUpdate = false, speakerModel = true, errorReports = true).none { it.row == "업데이트 확인" })
    }

    @Test fun `the error reports are found where they exist only`() {
        assertEquals(ReportConsentText.ROW, find("오류 자동 보고").first().row)
        assertTrue(find("오류 자동 보고").all { it.section == SettingsSection.PRIVACY })
        val play = SettingsIndex.find("오류", selfUpdate = false, speakerModel = true, errorReports = false) + SettingsIndex.find("보고", selfUpdate = false, speakerModel = true, errorReports = false)
        assertTrue(play.none { it.needs == SettingsEntry.Needs.ERROR_REPORTS || "오류 자동 보고" in it.row + it.about })
    }

    /** A renamed row would silently lose its place: every name and header of the index has to be in the screens. */
    @Test fun `the names of the index are the names on screen`() {
        val kt = (listOf("ui/settings", "ui/backup", "ui/report").flatMap { d -> File(src, "io/github/stopthinkingman/kirok/$d").listFiles()!!.toList() })
            .filter { it.name != "SettingsSearch.kt" }.joinToString("\n") { it.readText() } +
            File(src.parentFile, "res/values/strings.xml").readText() + File(src.parentFile.parentFile, "github/java/io/github/stopthinkingman/kirok/ui/Updates.kt").readText() +
            File(src, "io/github/stopthinkingman/kirok/network/stt/TranscribeEngine.kt").readText()
        for (e in SettingsIndex.entries) {
            assertTrue(e.row, "\"${e.row}\"" in kt || ">${e.row}<" in kt || e.row in GROUPS_ONLY)
            e.group?.let { assertTrue(it, "\"$it\"" in kt || ">$it<" in kt) }
        }
    }

    @Test fun `a typed secret is kept until the stored one changes, and never put into the saved state`() {
        val drafts = SecretDrafts()
        val first = drafts.of("key", "").also { it.value = "typed" }
        assertSame(first, drafts.of("key", ""))
        assertNotSame(first, drafts.of("other", ""))
        assertEquals("stored", drafts.of("key", "stored").value)
        val code = listOf("ui/settings/EnginePanel.kt", "ui/settings/SettingsScreen.kt", "ui/common/BridgeConnect.kt")
            .flatMap { File(src, "io/github/stopthinkingman/kirok/$it").readLines() }
        for (name in listOf("url", "token", "raw", "value", "endpoint", "text")) {
            val made = code.filter { Regex("""\bvar $name by """).containsMatchIn(it) }
            assertTrue(name, made.all { "rememberSecretDraft(" in it || "words" in it })
        }
    }

    private companion object {
        /** Found by the header of their group; there is no row of that name. */
        val GROUPS_ONLY = setOf("PC 브리지 연결", "구독 CLI 상태")
    }
}
