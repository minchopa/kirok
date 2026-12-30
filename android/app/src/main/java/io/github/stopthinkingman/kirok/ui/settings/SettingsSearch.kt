package io.github.stopthinkingman.kirok.ui.settings

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.ui.report.ReportConsentText
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.grouped
import kotlinx.coroutines.delay

/**
 * Every setting that can be found by its name or explanation. [row] is the title on screen and [group] the header above
 * it: a setting that is hidden at the moment leads to its group. Pure data: unit tested against the screens' source.
 */
data class SettingsEntry(
    val section: SettingsSection, val row: String, val about: String, val group: String? = null, val needs: Needs = Needs.NOTHING,
) {
    /** Where it is, as the results say it. The backup screen has several places in one category. */
    val place: String get() = if (section == SettingsSection.BACKUP && group != null) section.title + " · " + group else section.title

    enum class Needs { NOTHING, SELF_UPDATE, SPEAKER_MODEL, ERROR_REPORTS }
}

object SettingsIndex {
    private fun of(section: SettingsSection, group: String?, vararg rows: Pair<String, String>) =
        rows.map { (row, about) -> SettingsEntry(section, row, about, group) }

    private const val ON_DEVICE = "이 기기에서 전사를 고르면 보입니다"

    val entries: List<SettingsEntry> = buildList {
        this += of(SettingsSection.STT, "전사 엔진",
            "API 비용 0원 모드" to "이 기기에서 무료로 전사하고 요약은 내 PC 구독으로",
            "전사 엔진" to "자동 선택, Gemini, MAI 2.5, PC 로컬 Cohere, 이 기기에서 전사")
        this += of(SettingsSection.STT, "엔진 설정",
            "Gemini API 키" to "Gemini나 자동 선택을 고르면 보입니다",
            "MAI 연결과 키" to "OpenRouter API 키, Azure Foundry 엔드포인트와 Speech 리소스 키. MAI 2.5나 자동 선택을 고르면 보입니다",
            "15분 이하도 비용 우선(MAI 2.5)" to "자동 선택을 고르면 보입니다",
            "고급 · 모델 설정" to "Gemini 모델 ID, MAI 모델 ID, 모델 목록 새로고침",
            "이 기기의 전사 모델" to "모델 내려받기와 삭제. $ON_DEVICE",
            "화자 분리" to "베타. $ON_DEVICE",
            "화자 수" to "자동 또는 2~6명. $ON_DEVICE",
            "긴 녹음 화자 분리는 충전 중에만" to "30분 이상 녹음. $ON_DEVICE",
            "충전 중에만 전사" to ON_DEVICE)
        this += of(SettingsSection.STT, "예산", "월간 전사 예산 (USD)" to "한 달에 쓸 전사 비용")
        this += of(SettingsSection.STT, "다시 보내기", "실패하면 한 번 더 보내기" to "자동 재시도. 요금이 두 번 나갈 수 있습니다")
        this += of(SettingsSection.BRIDGE, "연결", "PC 브리지 연결" to "주소, Bearer 토큰, QR 스캔, JSON 붙여넣기, 연결 테스트")
        this += of(SettingsSection.BRIDGE, "구독 CLI · 자동 저장", "구독 CLI 상태" to "로그인 상태와 순서, 자동 저장 대상")
        this += of(SettingsSection.BRIDGE, "PC 웹 뷰어",
            "PC 웹 뷰어" to "PC 브라우저에서 기록 보기와 고치기. 웹 보관함", "브라우저로 열기" to "PC 웹 뷰어를 켜면 보입니다",
            "로그인 코드 보기" to "PC 웹 뷰어를 켜면 보입니다", "지금 동기화" to "PC 웹 뷰어를 켜면 보입니다")
        this += of(SettingsSection.BRIDGE, "PC 자동 처리",
            "추천만" to "업무 시작 자유도 1단계. PC에 자동 처리 도구를 연결하면 보입니다",
            "조사와 초안" to "업무 시작 자유도 2단계. PC에 자동 처리 도구를 연결하면 보입니다",
            "내 PC 작업까지" to "업무 시작 자유도 3단계. PC에 자동 처리 도구를 연결하면 보입니다")
        this += of(SettingsSection.VOICE, "음성 지문",
            "이름 자동 표시" to "끄면 등록된 목소리가 지워집니다",
            "자동으로 목소리 보강" to "음성 지문을 켜면 보입니다",
            "등록된 목소리" to "목소리 목록과 삭제",
            "다른 사람 목소리 등록" to "최근 녹음이나 직접 녹음으로",
            "내 목소리 등록" to "짧게 말해서 등록")
        add(SettingsEntry(SettingsSection.VOICE, io.github.stopthinkingman.kirok.network.stt.PHONE_SPEAKERS_SWITCH,
            "전사에 화자가 없으면 이 기기에서 나눕니다", "화자 분리", SettingsEntry.Needs.SPEAKER_MODEL))
        this += of(SettingsSection.VOICE, "백업", "PC 백업에 음성 지문 포함" to "화자 프로필")
        this += of(SettingsSection.VOICE, "고급", "모델 설정" to "음성 모델 선택과 상태")
        this += of(SettingsSection.SUMMARY, "요약",
            "기본 템플릿" to "회의, 강의, 통화, 메모", "요약 템플릿" to "템플릿 편집", "요약 언어" to "템플릿에 정한 언어가 우선합니다")
        this += of(SettingsSection.SUMMARY, "요약 유형", "통화 폴더는 항상 통화로 고정" to "통화 템플릿을 사용합니다")
        this += of(SettingsSection.SUMMARY, "추가 요약", "모든 녹음에 추가로 만들 요약" to "자동으로 더 만들 요약")
        this += of(SettingsSection.RECORDING, "자동 처리",
            "음성 녹음 자동 처리" to "새 음성 녹음을 자동으로 전사", "통화 녹음 자동 처리" to "새 통화 녹음을 자동으로 전사",
            "최소 길이 (초)" to "이보다 짧은 녹음은 자동 처리하지 않습니다")
        this += of(SettingsSection.RECORDING, "앱에서 녹음",
            "홈에 녹음 버튼 표시" to "Recordings/Kirok 폴더에 저장됩니다", "녹음 후 자동 처리" to "앱에서 녹음한 파일을 자동으로 전사")
        this += of(SettingsSection.RECORDING, "저장 공간", "가져온 사본" to "공유로 가져온 녹음의 사본 크기")
        this += of(SettingsSection.BACKUP, BackupGroups.DRIVE,
            "Google Drive 백업" to "계정 연결", "자동 백업" to "연결하면 보입니다", "Drive에 원본 오디오도 백업" to "Drive 용량을 사용합니다. 연결하면 보입니다",
            "음성 지문 포함" to "연결하면 보입니다", "백업 암호" to "연결하면 보입니다", "Drive에 지금 백업" to "연결하면 보입니다",
            "읽기용 파일(.md·HTML)" to "앱 없이 읽는 사본. 연결하면 보입니다",
            "Google Drive에서 복원" to "기기·시점 선택. 연결하면 보입니다",
            "Drive 백업 삭제" to "이 기기의 백업 / 전체. 연결하면 보입니다", "연결 해제" to "Google Drive 연결 정보를 지웁니다. 연결하면 보입니다")
        this += of(SettingsSection.BACKUP, BackupGroups.PC,
            "PC 백업" to "녹음이 끝나거나 바뀌면 PC로 백업", "PC에 원본 오디오도 백업" to "PC 백업을 켜면 보입니다",
            "오디오는 Wi‑Fi에서만" to "PC에 원본 오디오 백업을 켜면 보입니다", "PC에 지금 백업" to "PC 백업을 켜면 보입니다",
            "읽기용 파일(.md·HTML)" to "앱 없이 읽는 사본. PC 백업을 켜면 보입니다",
            "이 기기의 PC 백업 삭제" to "PC에 저장된 이 기기의 백업")
        this += of(SettingsSection.BACKUP, BackupGroups.FILES,
            "백업 파일 만들기" to "암호 설정 권장", "백업 폴더 지정" to "한 번 지정하면 원탭으로 백업", "폴더에 지금 백업" to "백업 폴더를 지정하면 보입니다",
            "읽기용 파일(.md·HTML)" to "앱 없이 읽는 사본. 백업 폴더를 지정하면 보입니다", "읽기용 파일 저장(.zip)" to "앱 없이 읽는 사본을 파일 하나로")
        this += of(SettingsSection.BACKUP, BackupGroups.CONTENT, "첨부 사진도 백업" to "PC 백업과 파일·폴더 백업에 모두 적용됩니다")
        this += of(SettingsSection.BACKUP, BackupGroups.RESTORE, "PC에서 복원" to "기기·시점 선택", "파일에서 복원" to "백업 파일을 골라 복원")
        this += of(SettingsSection.DATA, null,
            "감지 폴더" to "새 녹음을 감지할 폴더를 관리합니다", "용어집" to "이름·전문 용어·잘못 들리는 표기", "태그 관리" to "이름 바꾸기, 합치기, 삭제",
            "휴지통" to "지운 녹음을 30일 안에 복원하거나 영구 삭제")
        this += of(SettingsSection.DISPLAY, null, "화면 모드" to "시스템 설정, 라이트, 다크 테마")
        this += of(SettingsSection.NETWORK, null,
            "Wi‑Fi에서만 전사·요약" to "모바일 데이터와 테더링에서는 보내지 않습니다", "셀룰러 한도 (MB)" to "모바일 데이터로 보낼 최대 크기")
        this += of(SettingsSection.HELP, null, "시작 체크리스트 다시 보기" to "홈 상단에 다시 표시합니다", "녹음 감지 진단" to "새 녹음을 언제, 어떻게 찾았는지. 신호, 주기, 앱 열기, 재확인")
        this += of(SettingsSection.HELP, "화자 구분", "화자 · 음성 지문 설정" to "화자 구분 도움말")
        this += of(SettingsSection.HELP, "API 키 발급 안내", "API 키 발급 안내" to "Google Gemini, OpenRouter, Microsoft Azure 발급 방법")
        this += of(SettingsSection.HELP, "무료 PC 로컬 전사 안내", "무료 PC 로컬 전사 안내" to "Cohere Transcribe 2.0 Nano")
        this += of(SettingsSection.PRIVACY, null,
            "개인정보처리방침" to "브라우저에서 엽니다", "영구 삭제한 녹음 다시 표시" to "미처리 목록에 추가합니다", "데이터 전송 동의 철회" to "자동 감지와 전송을 중단합니다")
        for ((row, about) in listOf(
            ReportConsentText.ROW to "오류 종류와 코드 위치 같은 기술 정보를 개발자에게 보냅니다. 켜기 전에 동의를 받습니다",
            ReportConsentText.ROW_WAITING to "오류 자동 보고를 켜면 보입니다",
            ReportConsentText.ROW_CLEAR to "오류 자동 보고를 켜면 보입니다",
        )) add(SettingsEntry(SettingsSection.PRIVACY, row, about, null, SettingsEntry.Needs.ERROR_REPORTS))
        this += of(SettingsSection.ABOUT, null, "현재 버전" to "앱 버전")
        add(SettingsEntry(SettingsSection.ABOUT, "업데이트 확인", "새 버전 찾기", null, SettingsEntry.Needs.SELF_UPDATE))
        this += of(SettingsSection.LICENSES, null, "전체 고지 보기" to "오픈소스 라이선스")
    }

    /** Case, spaces and the hyphens of "Wi‑Fi" do not matter. */
    internal fun plain(s: String): String = s.lowercase().filterNot { it.isWhitespace() || it in "-‑·" }

    /** Settings that have every word of [query], those with a word in the name first. */
    fun find(query: String, selfUpdate: Boolean, speakerModel: Boolean, errorReports: Boolean): List<SettingsEntry> {
        val words = query.split(' ', '\n').map(::plain).filter { it.isNotEmpty() }
        if (words.isEmpty()) return emptyList()
        return entries.filter { e ->
            val shown = when (e.needs) {
                SettingsEntry.Needs.NOTHING -> true
                SettingsEntry.Needs.SELF_UPDATE -> selfUpdate
                SettingsEntry.Needs.SPEAKER_MODEL -> speakerModel
                SettingsEntry.Needs.ERROR_REPORTS -> errorReports
            }
            val text = plain(e.row + "\n" + e.about + "\n" + e.section.title + "\n" + e.group.orEmpty())
            shown && words.all { it in text }
        }.sortedByDescending { e -> words.count { it in plain(e.row) } }
    }
}

/** Where the open pane should scroll to. */
class SettingsFocus {
    class Target(val group: String?, val row: String?, val flash: Boolean)

    var target by mutableStateOf<Target?>(null)
    internal var done: Target? = null
}

val LocalSettingsFocus = staticCompositionLocalOf<SettingsFocus?> { null }
internal val LocalSettingsGroupName = compositionLocalOf<String?> { null }

/** Marks the place of a setting for search: scrolls it into view and flashes it. [title] null marks the whole group. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Modifier.settingsAnchor(title: String?): Modifier {
    val focus = LocalSettingsFocus.current ?: return this
    val group = LocalSettingsGroupName.current
    val target = focus.target
    val hit = target != null && if (title == null) group != null && group == target.group
        else title == target.row && (target.group == null || target.group == group)
    val requester = remember { BringIntoViewRequester() }
    val flash = remember { Animatable(0f) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val below = with(LocalDensity.current) { 280.dp.toPx() }
    val color = Gt.colors.grouped.flash
    LaunchedEffect(target, hit) {
        if (!hit || target == null) return@LaunchedEffect
        // The row itself goes first; its group is for a row that is not shown at the moment.
        delay(if (title == null && target.row != null) 600 else 150)
        if (focus.done === target) return@LaunchedEffect
        focus.done = target
        requester.bringIntoView(Rect(0f, 0f, size.width.toFloat(), size.height + below))
        if (!target.flash) return@LaunchedEffect
        flash.snapTo(1f)
        delay(900)
        flash.animateTo(0f, tween(700))
    }
    return this.bringIntoViewRequester(requester).onSizeChanged { size = it }
        .drawWithContent {
            drawContent()
            if (flash.value > 0f) drawRoundRect(color, cornerRadius = CornerRadius(16.dp.toPx()), alpha = flash.value)
        }
}
