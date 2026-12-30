package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.prefs.AppSettings
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.stt.SttEngineId
import io.github.stopthinkingman.kirok.network.stt.ondevice.SttCatalog
import io.github.stopthinkingman.kirok.ui.settings.LicenseNotices
import io.github.stopthinkingman.kirok.ui.settings.SettingsSection
import io.github.stopthinkingman.kirok.ui.settings.SettingsSummary
import io.github.stopthinkingman.kirok.ui.settings.SettingsSummary.Probe
import io.github.stopthinkingman.kirok.voice.VoiceModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SettingsSummaryTest {
    private val base = AppSettings(consentGiven = true)
    private val pc = base.copy(bridgeUrl = "https://pc.invalid", bridgeToken = "t", bridgeCapabilities = BridgeCapabilities(backup = true))

    @Test
    fun engineValuesNameEachEngineAndZeroCostPreset() {
        assertEquals("자동 선택", SettingsSummary.engine(base.copy(sttEngine = SttEngineId.AUTO), null))
        assertEquals("Gemini", SettingsSummary.engine(base.copy(sttEngine = SttEngineId.GEMINI), null))
        assertEquals("MAI 2.5", SettingsSummary.engine(base.copy(sttEngine = SttEngineId.MAI_2_5), null))
        assertEquals("PC 로컬", SettingsSummary.engine(base.copy(sttEngine = SttEngineId.LOCAL_COHERE), null))
        val phone = base.copy(sttEngine = SttEngineId.ON_DEVICE)
        assertEquals("SenseVoice", SettingsSummary.engine(phone, "SenseVoice"))
        assertEquals("이 기기", SettingsSummary.engine(phone, " "))
        assertEquals("0원 모드 · SenseVoice", SettingsSummary.engineBanner(phone, "SenseVoice"))
        assertEquals("Gemini", SettingsSummary.engineBanner(base, null))
        assertTrue(SettingsSummary.isFree(phone))
        assertTrue(SettingsSummary.isFree(base.copy(sttEngine = SttEngineId.LOCAL_COHERE)))
        assertFalse(SettingsSummary.isFree(base))
    }

    @Test
    fun bridgeIsConnectedOnlyAfterSuccessfulProbe() {
        assertEquals("미연결", SettingsSummary.bridge(base, Probe.OK))
        val saved = base.copy(bridgeUrl = "http://pc:8765", bridgeToken = "t")
        assertEquals("확인 중", SettingsSummary.bridge(saved, null))
        assertEquals("연결됨", SettingsSummary.bridge(saved, Probe.OK))
        assertEquals("응답 없음", SettingsSummary.bridge(saved, Probe.FAILED))
    }

    @Test
    fun backupSummaryPrefersReconnectWarningThenActiveTargets() {
        assertEquals("꺼짐", SettingsSummary.backup(base))
        assertEquals("PC · 백업 전", SettingsSummary.backup(pc.copy(backupPcEnabled = true)))
        assertEquals("PC", SettingsSummary.backup(pc.copy(backupPcEnabled = true, backupLastOkMs = 5)))
        assertEquals("폴더", SettingsSummary.backup(base.copy(backupSafTree = "content://tree")))
        val drive = pc.copy(gdriveAccount = "a", gdriveEnabled = true)
        assertEquals("Google Drive", SettingsSummary.backup(drive))
        assertEquals("Drive · PC", SettingsSummary.backup(drive.copy(backupPcEnabled = true)))
        assertEquals("재연결 필요", SettingsSummary.backup(drive.copy(gdriveNeedsReconnect = true)))
        // Drive switched on without consent is not active.
        assertEquals("꺼짐", SettingsSummary.backup(drive.copy(consentGiven = false)))
    }

    /** Turned on once, but the bridge is gone or keeps no backups: the switch of the backup screen is off then as well. */
    @Test
    fun pcBackupCountsOnlyWithABridgeThatKeepsBackups() {
        val on = pc.copy(backupPcEnabled = true, backupLastOkMs = 5)
        assertEquals("PC", SettingsSummary.backupPlaces(on))
        for (s in listOf(on.copy(bridgeUrl = "", bridgeToken = ""), on.copy(bridgeCapabilities = BridgeCapabilities.LEGACY))) {
            assertEquals("꺼짐", SettingsSummary.backupPlaces(s))
            assertEquals("백업 꺼짐", SettingsSummary.backupLine(s))
            assertFalse(SettingsSummary.backupOk(s))
        }
    }

    @Test
    fun backupRowNamesEveryPlace() {
        assertEquals("꺼짐", SettingsSummary.backupPlaces(base))
        val drive = pc.copy(gdriveAccount = "a", gdriveEnabled = true)
        assertEquals("Drive", SettingsSummary.backupPlaces(drive))
        assertEquals("꺼짐", SettingsSummary.backupPlaces(drive.copy(gdriveEnabled = false)))
        assertEquals("PC(백업 전)", SettingsSummary.backupPlaces(pc.copy(backupPcEnabled = true)))
        assertEquals("폴더", SettingsSummary.backupPlaces(base.copy(backupSafTree = "t")))
        val all = drive.copy(backupPcEnabled = true, backupLastOkMs = 1)
        assertEquals("Drive · PC", SettingsSummary.backupPlaces(all))
        assertEquals("Drive 재연결 필요 · PC · 폴더", SettingsSummary.backupPlaces(all.copy(gdriveNeedsReconnect = true, backupSafTree = "t")))
    }

    @Test
    fun summaryCardCarriesEngineBridgeAndBackup() {
        val phone = base.copy(sttEngine = SttEngineId.ON_DEVICE)
        assertEquals("키록 0원 모드", SettingsSummary.headline(phone))
        assertEquals("키록 PC 로컬 전사", SettingsSummary.headline(base.copy(sttEngine = SttEngineId.LOCAL_COHERE)))
        assertEquals("키록 API 전사", SettingsSummary.headline(base))
        assertEquals("로컬 전사 · SenseVoice", SettingsSummary.transcriptionLine(phone, "SenseVoice"))
        assertEquals("PC 로컬 · Cohere 2.0 Nano", SettingsSummary.transcriptionLine(base.copy(sttEngine = SttEngineId.LOCAL_COHERE), null))
        assertEquals("Gemini 전사", SettingsSummary.transcriptionLine(base, null))
        assertEquals("PC 브리지 미연결", SettingsSummary.bridgeLine(phone, null))
        assertEquals("백업 꺼짐", SettingsSummary.backupLine(phone))
        assertFalse(SettingsSummary.backupOk(phone))
        val saved = phone.copy(bridgeUrl = "http://pc:8765", bridgeToken = "t", gdriveAccount = "a", gdriveEnabled = true)
        assertEquals("PC 브리지 연결됨", SettingsSummary.bridgeLine(saved, Probe.OK))
        assertEquals("Drive 백업 연결됨", SettingsSummary.backupLine(saved))
        assertTrue(SettingsSummary.backupOk(saved))
        assertEquals("Drive 백업 재연결 필요", SettingsSummary.backupLine(saved.copy(gdriveNeedsReconnect = true)))
        assertFalse(SettingsSummary.backupOk(saved.copy(gdriveNeedsReconnect = true)))
        assertEquals("PC 백업 켜짐 · 아직 백업 전", SettingsSummary.backupLine(pc.copy(backupPcEnabled = true)))
        assertEquals("3명", SettingsSummary.voice(true, 3))
        assertEquals("꺼짐", SettingsSummary.voice(false, 3))
    }

    @Test
    fun shortValues() {
        assertEquals("켜짐", SettingsSummary.autoProcess(base.copy(autoVoice = true, autoCall = true)))
        assertEquals("음성만", SettingsSummary.autoProcess(base.copy(autoVoice = true, autoCall = false)))
        assertEquals("통화만", SettingsSummary.autoProcess(base.copy(autoVoice = false, autoCall = true)))
        assertEquals("꺼짐", SettingsSummary.autoProcess(base.copy(autoVoice = false, autoCall = false)))
        assertEquals("Wi‑Fi 전용", SettingsSummary.network(base.copy(wifiOnly = true)))
        assertEquals("모바일 데이터 허용", SettingsSummary.network(base.copy(wifiOnly = false)))
        assertEquals("3명", SettingsSummary.count(3, "명"))
        assertEquals("켜짐", SettingsSummary.onOff(true))
    }

    @Test
    fun sectionRoutesRoundTrip() {
        SettingsSection.entries.forEach { assertEquals(it, SettingsSection.of(it.route)) }
        assertNull(SettingsSection.of("nope"))
        assertEquals(SettingsSection.entries.size, SettingsSection.entries.map { it.route }.toSet().size)
    }

    @Test
    fun licenseScreenListsEveryCatalogModelAndVoiceModelWithLicenseAndLink() {
        val file = listOf("src/main/assets/stt-catalog.json", "app/src/main/assets/stt-catalog.json", "android/app/src/main/assets/stt-catalog.json")
            .map(::File).first { it.isFile }
        val catalog = SttCatalog.parse(file.readText())!!
        val sections = LicenseNotices.sections(catalog, VoiceModels.candidates)
        val entries = sections.flatMap { it.entries }
        val names = entries.map { it.name }
        catalog.models.forEach { assertTrue(it.label, it.label in names) }
        catalog.support.forEach { assertTrue(it.label, it.label in names) }
        VoiceModels.candidates.forEach { assertTrue(it.displayName, it.displayName in names) }
        listOf("sherpa-onnx", "ONNX Runtime", "Apache Commons Compress", "Google Play services Auth").forEach { assertTrue(it, it in names) }
        entries.forEach {
            assertTrue("${it.name} license", it.license.isNotBlank())
            assertTrue("${it.name} url", it.url.startsWith("https://"))
        }
        entries.filter { it.name.contains("Parakeet") || it.name.contains("Nemotron") }
            .forEach { assertTrue(it.name, it.note.contains(LicenseNotices.NVIDIA_DISCLAIMER)) }
        assertTrue(LicenseNotices.MIT_TEXT.contains("Copyright (c) Microsoft Corporation"))
        assertTrue(LicenseNotices.APACHE_TEXT.contains("http://www.apache.org/licenses/LICENSE-2.0"))
    }

    @Test
    fun `the app carries the whole Apache licence`() {
        val shipped = File("src/main/assets/" + LicenseNotices.APACHE_FULL_ASSET).readText()
        assertEquals(File("../rust/tinyasr/LICENSE").readText(), shipped)
        val shown = LicenseNotices.paragraphs(shipped)
        fun words(t: String) = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
        assertEquals(words(shipped), words(shown))
        assertTrue(shown.contains("END OF TERMS AND CONDITIONS"))
        assertFalse(shown.lines().any { it.startsWith(" ") })
    }
}
