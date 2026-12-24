package io.github.stopthinkingman.kirok.ui.settings

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.stt.SttEngineId

/** One-word status values shown at the right of settings rows and in the top status banner. Pure: unit tested. */
object SettingsSummary {
    /** Result of the main screen's PC bridge health probe; null while it is still running. */
    enum class Probe { OK, FAILED }

    /** Engine row value; [onDeviceModel] is the label of the selected phone model (e.g. "SenseVoice"). */
    fun engine(s: AppSettings, onDeviceModel: String?): String = when (s.sttEngine) {
        SttEngineId.AUTO -> "자동 선택"
        SttEngineId.GEMINI -> "Gemini"
        SttEngineId.MAI_2_5 -> "MAI 2.5"
        SttEngineId.LOCAL_COHERE -> "PC 로컬"
        SttEngineId.ON_DEVICE -> onDeviceModel?.takeIf { it.isNotBlank() } ?: "이 기기"
    }

    /** Banner line: the zero-cost preset is named as such, other engines by name. */
    fun engineBanner(s: AppSettings, onDeviceModel: String?): String =
        if (s.sttEngine == SttEngineId.ON_DEVICE) "0원 모드 · " + engine(s, onDeviceModel) else engine(s, onDeviceModel)

    /** True when transcription costs nothing per minute (phone or PC local engine). */
    fun isFree(s: AppSettings): Boolean = s.sttEngine.microsPerMinute == 0L

    /** A saved URL/token alone is not "connected": only a successful probe says so. */
    fun bridge(s: AppSettings, probe: Probe?): String = when {
        !s.bridgeConfigured -> "미연결"
        probe == null -> "확인 중"
        probe == Probe.OK -> "연결됨"
        else -> "응답 없음"
    }

    /** Combined backup state for the summary card. */
    fun backup(s: AppSettings): String {
        val drive = s.gdriveBackupActive
        val pc = s.backupPcEnabled
        return when {
            s.gdriveConnected && s.gdriveNeedsReconnect -> "재연결 필요"
            drive && pc -> "Drive · PC"
            drive -> "Google Drive"
            pc && s.backupLastOkMs > 0 -> "PC"
            pc -> "PC · 백업 전"
            s.backupSafTree != null -> "폴더"
            else -> "꺼짐"
        }
    }

    fun drive(s: AppSettings): String = when {
        s.gdriveConnected && s.gdriveNeedsReconnect -> "재연결 필요"
        s.gdriveBackupActive -> "켜짐"
        else -> "꺼짐"
    }

    fun pcAndFileBackup(s: AppSettings): String {
        val pc = when {
            !s.backupPcEnabled -> null
            s.backupLastOkMs > 0 -> "PC"
            else -> "PC · 백업 전"
        }
        val folder = if (s.backupSafTree != null) "폴더" else null
        return listOfNotNull(pc, folder).joinToString(" · ").ifEmpty { "꺼짐" }
    }

    /** Summary card title: the zero-cost preset by name, otherwise the transcription path. */
    fun headline(s: AppSettings): String = when (s.sttEngine) {
        SttEngineId.ON_DEVICE -> "키록 0원 모드"
        SttEngineId.LOCAL_COHERE -> "키록 PC 로컬 전사"
        else -> "키록 API 전사"
    }

    /** Summary card line 1: where transcription runs. */
    fun transcriptionLine(s: AppSettings, onDeviceModel: String?): String = when (s.sttEngine) {
        SttEngineId.ON_DEVICE -> "로컬 전사 · " + engine(s, onDeviceModel)
        SttEngineId.LOCAL_COHERE -> "PC 로컬 · Cohere 2.0 Nano"
        else -> engine(s, onDeviceModel) + " 전사"
    }

    fun bridgeLine(s: AppSettings, probe: Probe?): String = "PC 브리지 " + bridge(s, probe)

    fun backupLine(s: AppSettings): String = when (val b = backup(s)) {
        "꺼짐" -> "백업 꺼짐"
        "재연결 필요" -> "Drive 백업 재연결 필요"
        "Google Drive" -> "Drive 백업 연결됨"
        "PC · 백업 전" -> "PC 백업 켜짐 · 아직 백업 전"
        else -> "백업 $b"
    }

    fun backupOk(s: AppSettings): Boolean =
        (s.gdriveBackupActive && !s.gdriveNeedsReconnect) || (s.backupPcEnabled && s.backupLastOkMs > 0) || s.backupSafTree != null

    fun voice(enabled: Boolean, profiles: Int): String = if (enabled) count(profiles, "명") else "꺼짐"

    fun onOff(on: Boolean): String = if (on) "켜짐" else "꺼짐"

    fun autoProcess(s: AppSettings): String = when {
        s.autoVoice && s.autoCall -> "켜짐"
        s.autoVoice -> "음성만"
        s.autoCall -> "통화만"
        else -> "꺼짐"
    }

    fun network(s: AppSettings): String = if (s.wifiOnly) "Wi‑Fi 전용" else "모바일 데이터 허용"

    fun count(n: Int, unit: String = "개"): String = "$n$unit"
}
