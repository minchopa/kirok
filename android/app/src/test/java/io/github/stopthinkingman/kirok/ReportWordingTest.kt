package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.report.Report
import io.github.stopthinkingman.kirok.ui.report.ReportConsentText
import io.github.stopthinkingman.kirok.ui.report.ReportRetention
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.descriptors.elementDescriptors
import kotlinx.serialization.descriptors.elementNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** G9: the consent, the privacy policy in both languages, the READMEs and the Play texts promise the same, and what the app does. */
class ReportWordingTest {
    private fun doc(name: String) = File("../../$name").readText()
    private val policy = doc("PRIVACY_POLICY.md")
    /** Whether the release has a relay to send to. With one the documents must say all of it, without one nothing. */
    private val offered = "val reportRelay = \"\"\n" !in File("build.gradle.kts").readText()
    private val korean = policy.substringAfter("\n## 5. 오류 자동 보고").substringBefore("\n## 6.")
    private val english = policy.substringAfter("\n### Error reports")
    /** Kept out of the public repository. */
    private val play = File("../../PLAY_STORE_LISTING.md").takeIf(File::isFile)?.readText()
    private val consent = (listOf(ReportConsentText.WHY) + (ReportConsentText.SUMMARY + ReportConsentText.DETAILS).map { it.second }).joinToString("\n")

    @OptIn(ExperimentalSerializationApi::class)
    private fun leaves(d: SerialDescriptor, at: String = ""): List<String> = d.elementNames.zip(d.elementDescriptors).flatMap { (n, e) ->
        val inner = if (e.kind == StructureKind.LIST) e.getElementDescriptor(0) else e
        if (inner.kind == StructureKind.CLASS && !inner.isInline) leaves(inner, "$at$n.") else listOf(at + n)
    }

    @Test fun everyFieldThatIsSentIsInBothTables() {
        val sent = leaves(Report.serializer().descriptor)
        assertEquals(24, sent.size)
        if (!offered) return
        fun table(text: String, head: String) = text.substringAfter(head).lines().drop(2).takeWhile { it.startsWith("|") }.map { it.split("|")[2].trim().trim('`') }
        assertEquals(sent, table(korean, "| 항목 | 이름 | 설명 |"))
        assertEquals(sent, table(english, "| Item | Name | Description |"))
    }

    /** The consent is in the code either way; the documents have their part only when there is a relay. */
    private fun texts(vararg all: Pair<String, String>) = all.filter { offered || it.first == "consent" }

    private fun has(where: String, text: String, vararg parts: String) = parts.forEach { assertTrue("$where: $it", it in text) }

    /** Each promise with its own constant: the 30 days of the relay, of its recovery and of Claude are three. */
    @Test fun howLongThingsAreKept() {
        with(ReportRetention) {
            for ((where, text) in texts("consent" to consent, "policy" to korean)) has(where, text,
                "마지막으로 발생한 뒤 최대 ${ISSUE_DAYS}일까지 보관하고 개발자가 직접 지웁니다", "중계 서버의 기록은 마지막 발생 ${LEDGER_DAYS}일 뒤 자동으로 지워지고",
                "임의 번호는 ${REPORT_ID_HOURS}시간 뒤 지워집니다", "복구 기능에 최대 ${RECOVERY_DAYS}일 더 남을 수 있습니다",
                "Anthropic에 읽은 날부터 ${CLAUDE_DAYS}일 남을 수 있고", "AI 작업 기록에도 ${ISSUE_DAYS}일보다 오래")
            has("first screen", ReportConsentText.KEPT, "GitHub 기록은 마지막 발생 뒤 최대 ${ISSUE_DAYS}일, 중계 서버 기록은 ${LEDGER_DAYS}일.", "Anthropic에 읽은 날부터 ${CLAUDE_DAYS}일 남을 수 있습니다")
            if (offered) {
            has("table", korean, "| 보유 기간 | 마지막 발생 뒤 ${LEDGER_DAYS}일. 임의 번호는 ${REPORT_ID_HOURS}시간. 지운 기록이 복구 기능에 최대 ${RECOVERY_DAYS}일 더 남을 수 있습니다 | 마지막 발생 뒤 최대 ${ISSUE_DAYS}일 | 읽은 날부터 ${CLAUDE_DAYS}일.")
            has("english", english,
                "at most $ISSUE_DAYS days after the error last occurred, and the developer deletes them by hand", "deleted automatically $LEDGER_DAYS days after the last occurrence",
                "random number of each report after $REPORT_ID_HOURS hours", "recovery feature of Cloudflare for up to $RECOVERY_DAYS more days",
                "at Anthropic for $CLAUDE_DAYS days from the day it is read", "longer than $ISSUE_DAYS days in the records of AI work",
                "| Retention | $LEDGER_DAYS days after the last occurrence; the random number $REPORT_ID_HOURS hours. Deleted records may remain in the recovery feature for up to $RECOVERY_DAYS more days | at most $ISSUE_DAYS days after the last occurrence | $CLAUDE_DAYS days from the day they are read;")
            has("README", doc("README.md"), "GitHub 기록이 마지막 발생 뒤 최대 ${ISSUE_DAYS}일(개발자가 직접 삭제), 중계 서버 기록이 ${LEDGER_DAYS}일(자동 삭제)")
            has("changelog", doc("CHANGELOG.md"), "GitHub 기록은 마지막 발생 뒤 최대 ${ISSUE_DAYS}일까지 보관하고 개발자가 직접 지우며, 중계 서버 기록은 마지막 발생 ${LEDGER_DAYS}일 뒤 자동으로 지워짐")
            }
            // No other number of days stands anywhere: 14 are those on the phone.
            val known = setOf(ISSUE_DAYS, LEDGER_DAYS, RECOVERY_DAYS, CLAUDE_DAYS, 14)
            for ((where, text) in texts("consent" to consent, "policy" to korean, "english" to english))
                for (m in Regex("""\b(\d+)(?:일| (?:more )?days)""").findAll(text)) assertTrue("$where: ${m.value}", m.groupValues[1].toInt() in known)
        }
        // An app of GitHub cannot delete issues, so nobody promises that it happens by itself.
        for ((where, text) in texts("consent" to consent, "policy" to korean, "README" to doc("README.md"), "changelog" to doc("CHANGELOG.md")))
            for (s in text.split(Regex("(?<=[.,|])\\s|\n"))) if ("GitHub" in s && Regex("보관|기록").containsMatchIn(s)) assertFalse("$where: $s", Regex("GitHub[^,]*자동(?:으로)? ?(?:삭제|지워)").containsMatchIn(s))
        if (offered) assertFalse(Regex("GitHub[^.;|]*(?:deleted|removed) automatically").containsMatchIn(english))
    }

    @Test fun whoReceivesIt() {
        assertEquals("the five items of a transfer abroad", (1..5).toList(), ReportConsentText.DETAILS.map { it.first.substringBefore('.').toInt() })
        val receivers = ReportConsentText.DETAILS[2].second.lines().mapNotNull { Regex("""^(.+?) \((.+), (dpo@\S+)\)$""").find(it)?.destructured?.toList() }
        assertEquals(listOf("Cloudflare, Inc.", "GitHub, Inc.", "Anthropic PBC"), receivers.map { it[0] })
        if (offered) for (text in listOf(korean, english)) for ((name, address, mail) in receivers) has("policy", text, "$name, $address, $mail")
        if (offered) with(ReportConsentText.Countries) { has("policy", korean, EEA, CLOUDFLARE, GITHUB, ANTHROPIC, WORLDWIDE); has("english", english, WORLDWIDE)
            for ((list, head) in listOf(EEA to "European Economic Area (", ANTHROPIC to "published by Anthropic: ", GITHUB to "published by GitHub: "))
                assertEquals(head, list.split(", ").size, english.substringAfter(head).substringBefore(if (head.endsWith("(")) ")" else if ("Anthropic" in head) "." else " |").split(", ").size) }
        for ((where, text) in texts("consent" to consent, "policy" to korean)) has(where, text, "같은 오류를 묶는 값, 누적 건수, 처음과 마지막 발생 날짜, 버전별·기기별·종료 사유별 건수", "Claude(Anthropic)에 읽힐 수 있습니다", "더 늦어질 수 있습니다")
        if (offered) has("english", english, "read by Claude, an AI (Anthropic)", "counts per version, per device model and per exit reason", "it may take longer")
    }

    private fun strings(edition: String) = Regex("""<string name="(\w+)">(.*?)</string>""").findAll(File("src/$edition/res/values/strings.xml").readText()).associate { it.groupValues[1] to it.groupValues[2] }

    /** Resources of an edition win over src/main: the GitHub edition must bring its own words for what is only true of Play. */
    @Test fun whatIsOnlyTrueOfPlayStaysThere() {
        val said = "Google Play 판은 개발자 서버로 아무것도 보내지 않습니다."
        val main = strings("main"); val github = strings("github")
        val ofPlay = main.filterValues { said in it }.keys
        assertEquals(setOf("ob_consent_summary", "ob_consent_developer"), ofPlay)
        for (name in ofPlay) if (offered) has(name, github.getValue(name), "전사문·녹음·요약은 개발자에게 가지 않습니다.", "오류 자동 보고를 직접 켠 경우에만")
            else has(name, github.getValue(name), NOTHING)
        assertTrue(github.values.none { "Google Play 판" in it })
        play?.let { has("Play", it, said, "→ **아니요** (Google Play 판은 개발자 서버로 아무것도 보내지 않음;", "개발자 서버를 거치지 않음") }
    }

    /** Nobody reads of a switch that is not there, or of a server that gets nothing. */
    @Test fun withoutARelayNothingIsSaidOfReports() {
        val row = "| [`relay/`](relay/) | 준비 중이며 아직 쓰지 않습니다 |"
        val readme = doc("README.md")
        assertEquals(!offered, row in readme.lines())
        if (offered) return
        val about = Regex("""오류[^.\n|]{0,12}보고|자동 보고|중계 서버|릴레이|error report|\brelay\b|dpo@|Cloudflare|개발자에게[^.\n|]{0,20}(?:갑니다|보냅니다|보내는 기능)|개발자가 운영하는""", RegexOption.IGNORE_CASE)
        val texts = mapOf("README" to readme.replace(row, ""), "policy" to policy, "changelog" to doc("CHANGELOG.md").substringAfter("\n## v0.12.0").substringBefore("\n## "),
            "Play listing" to play.orEmpty()) + listOf("main", "github").associateWith { strings(it).values.joinToString("\n") }
        for ((where, text) in texts) assertEquals(where, null, about.find(text)?.value)
        val android = doc("android/README.md").lines()[2]
        assertEquals("android/README", null, about.find(android)?.value)
        has("README", readme, NOTHING, "This version sends nothing to the developer.")
        has("policy", policy, NOTHING, "This version sends nothing to the developer.")
        has("android/README", android, "이 버전은 개발자에게 아무것도 보내지 않는다.")
        // What leaves the phone for other reasons is still told.
        has("policy", policy, "**Google Gemini API**", "Microsoft Azure Foundry", "**사용자 본인의 Google Drive**", "**user's own Google Drive**")
    }

    /** There is a server of the developer now, whoever talks to it. */
    @Test fun nobodySaysThereIsNoServer() {
        val none = Regex("""개발자[^.\n|]{0,8}서버(?:는|가)?\s*없|서버가 없|서버 없이|서버는[^.\n]{0,10}수집하지|no developer server|do(?:es)? not (?:run|operate) (?:a|any) server""", RegexOption.IGNORE_CASE)
        val texts = listOf("README.md", "android/README.md", "PRIVACY_POLICY.md").associateWith(::doc) + ("PLAY_STORE_LISTING.md" to play.orEmpty()) +
            listOf("main", "github").associateWith { strings(it).values.joinToString("\n") } + ("consent" to consent)
        for ((where, text) in texts) assertEquals(where, null, none.find(text)?.value)
    }

    private companion object {
        const val NOTHING = "이 버전은 개발자에게 아무것도 보내지 않습니다."
    }
}
