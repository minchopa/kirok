@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package io.github.stopthinkingman.kirok.ui.settings

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.stopthinkingman.kirok.network.stt.MaiProvider
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtBadge
import io.github.stopthinkingman.kirok.ui.components.GtBottomSheet
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.Tone
import io.github.stopthinkingman.kirok.ui.onboarding.KeyRules
import io.github.stopthinkingman.kirok.ui.onboarding.openUrl
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace

/**
 * Official API key issuance guides for every external AI/STT provider the app actually supports.
 * Summary, mindmap and AI Q&A run through the user's PC bridge subscriptions (no app API key),
 * and on-device / PC-local transcription need no API key.
 */
object ApiKeyGuides {
    const val OPENROUTER_KEYS_URL = "https://openrouter.ai/settings/keys"
    /** learn.microsoft.com/azure/ai-services/speech-service/mai-transcribe, "Supported regions" (read 2026-12-23). */
    const val AZURE_REGIONS = "centralindia, centralus, eastus, northeurope, southeastasia, swedencentral, westeurope, westus, westus2"
    const val AZURE_PORTAL_URL = "https://portal.azure.com/"

    data class ProviderGuide(
        val id: String,
        val name: String,
        val subtitle: String,
        val usage: String,
        val url: String,
        val urlLabel: String,
        val buttonLabel: String,
        val steps: List<String>,
        val note: String? = null,
    )

    val providers: List<ProviderGuide> = listOf(
        ProviderGuide(
            id = "gemini",
            name = "Google Gemini (AI Studio)",
            subtitle = "클라우드 전사 · Gemini Transcribe 1",
            usage = "용도: 클라우드 전사 (Gemini · 자동 선택)",
            url = KeyRules.AI_STUDIO_URL,
            urlLabel = "aistudio.google.com/apikey",
            buttonLabel = "Google AI Studio 열기",
            steps = listOf(
                "Google AI Studio에서 Google 계정으로 로그인합니다.",
                "API 키 만들기(Create API key)를 눌러 새 키를 생성합니다.",
                "만들어진 키를 복사해 설정 > 전사 모델 > Gemini API 키에 붙여넣고 저장합니다.",
            ),
            note = "무료 등급은 입력 데이터가 Google 제품 개선에 쓰일 수 있어 유료 등급(결제 사용) 키를 권장합니다.",
        ),
        ProviderGuide(
            id = "openrouter",
            name = "OpenRouter",
            subtitle = "클라우드 전사 · MAI-Transcribe 2.5 (기본)",
            usage = "용도: 클라우드 전사 (MAI 2.5 · 자동 선택)",
            url = OPENROUTER_KEYS_URL,
            urlLabel = "openrouter.ai/settings/keys",
            buttonLabel = "OpenRouter 키 페이지 열기",
            steps = listOf(
                "OpenRouter에 로그인한 뒤 Keys 페이지로 이동합니다.",
                "Create Key로 새 API 키를 만들고 크레딧을 충전합니다.",
                "키를 복사해 설정 > 전사 모델 > MAI 2.5(OpenRouter)에 붙여넣고 저장합니다.",
            ),
            note = "MAI-Transcribe 2.5의 기본 연결 경로이며, 최대 2시간 회의·다인원 화자 분리에 적합합니다.",
        ),
        ProviderGuide(
            id = "azure",
            name = "Microsoft Azure Foundry (Speech)",
            subtitle = "클라우드 전사 · MAI-Transcribe 2.5 직접 연결",
            usage = "용도: 클라우드 전사 (MAI 2.5 직접 연결 · 자동 선택)",
            url = AZURE_PORTAL_URL,
            urlLabel = "portal.azure.com",
            buttonLabel = "Azure Portal 열기",
            steps = listOf(
                "Azure Portal에 로그인하고 MAI-Transcribe를 지원하는 리전에 Speech용 Foundry 리소스를 만듭니다: $AZURE_REGIONS",
                "리소스의 키 및 엔드포인트에서 키와 https://<이름>.cognitiveservices.azure.com 주소를 복사합니다. 이 주소가 없을 때만 https://<이름>.services.ai.azure.com을 씁니다.",
                "설정 > 전사 모델 > MAI 2.5에서 Azure Foundry를 고르고 엔드포인트와 키를 입력해 저장합니다.",
            ),
            note = "OpenRouter를 거치지 않고 본인 Azure 구독으로 직접 연결할 때 사용합니다.",
        ),
    )

    const val NO_KEY_NOTE =
        "이 기기에서 전사(무료)와 Cohere Transcribe 2.0 Nano (PC 로컬) 전사는 API 키가 필요하지 않습니다. 요약·마인드맵·AI 질문은 API 키 없이 PC 브리지에 로그인된 본인 AI 구독을 사용합니다."

    const val BRIDGE_LOCAL_STT_URL = "https://github.com/minchopa/kirok/blob/main/bridge/README.md"

    val localCohereGuide = ProviderGuide(
        id = "local_cohere",
        name = "Cohere Transcribe 2.0 Nano (PC 로컬)",
        subtitle = "API 키 불필요 · 내 PC에서 무료 로컬 전사",
        usage = "용도: PC 로컬 전사 (kirok-bridge · 무료)",
        url = BRIDGE_LOCAL_STT_URL,
        urlLabel = "github.com/minchopa/kirok · bridge/README.md",
        buttonLabel = "PC 로컬 전사 설정 가이드 열기",
        steps = listOf(
            "PC에서 Cohere Transcribe 2.0 Nano 로컬 러너(cohere-transcribe-nano.service)를 실행합니다(127.0.0.1 전용, 유휴 시 메모리 자동 해제).",
            "PC의 ~/.config/kirok-bridge/config.yaml에서 transcribe.enabled: true와 model: CohereLabs/cohere-transcribe-2.0-nano를 설정하고 kirok-bridge를 재시작합니다.",
            "설정 > AI 분석 및 PC 브리지에서 PC를 연결한 뒤, 설정 > 전사 모델에서 Cohere Transcribe 2.0 Nano (PC 로컬)을 선택합니다.",
        ),
        note = "외장 GPU가 없는 PC에서도 CPU(float32)로 빠르게 한국어를 전사하며 10ms 단어 타임스탬프를 지원하고, PC 브리지 설정에서 clean/verbatim 모드를 선택할 수 있습니다. 화자 구분과 용어집은 적용되지 않습니다.",
    )

    fun byId(id: String): ProviderGuide? = providers.firstOrNull { it.id == id }

    fun forMaiProvider(provider: MaiProvider): ProviderGuide = when (provider) {
        MaiProvider.OPENROUTER -> providers.first { it.id == "openrouter" }
        MaiProvider.AZURE -> providers.first { it.id == "azure" }
    }
}

@Composable
internal fun ApiKeyGuideSheet(
    provider: ApiKeyGuides.ProviderGuide,
    onDismiss: () -> Unit,
    onOpenStt: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    GtBottomSheet(
        onDismiss = onDismiss,
        title = provider.name,
        actions = {
            Column(verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
                GtButton(
                    text = provider.buttonLabel,
                    onClick = {
                        if (!openUrl(context, provider.url)) {
                            Toast.makeText(
                                context,
                                "브라우저를 열 수 없어요. ${provider.urlLabel} 주소를 직접 열어 주세요.",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (onOpenStt != null) {
                    GtButton(
                        text = "전사 모델 설정으로 이동",
                        onClick = onOpenStt,
                        modifier = Modifier.fillMaxWidth(),
                        variant = ButtonVariant.Secondary,
                    )
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
            GtBadge(provider.usage, Tone.INFO)
            Text("공식 경로: ${provider.urlLabel}", style = Gt.type.supporting, color = Gt.colors.textSecondary)
            GtCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    provider.steps.forEachIndexed { index, step ->
                        Text("${index + 1}. $step", style = Gt.type.body, color = Gt.colors.textPrimary)
                    }
                }
            }
            provider.note?.let {
                Text(it, style = Gt.type.supporting, color = Gt.colors.textSecondary)
            }
            Text(
                "입력한 키는 Android Keystore로 암호화되어 이 기기에만 저장됩니다.",
                style = Gt.type.supporting,
                color = Gt.colors.textSecondary,
            )
        }
    }
}

@Composable
internal fun LocalSttGuideSheet(
    onDismiss: () -> Unit,
    onOpenStt: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    val guide = ApiKeyGuides.localCohereGuide
    GtBottomSheet(
        onDismiss = onDismiss,
        title = guide.name,
        actions = {
            Column(verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
                GtButton(
                    text = guide.buttonLabel,
                    onClick = {
                        if (!openUrl(context, guide.url)) {
                            Toast.makeText(
                                context,
                                "브라우저를 열 수 없어요. ${guide.url} 주소를 직접 열어 주세요.",
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (onOpenStt != null) {
                    GtButton(
                        text = "전사 모델 설정으로 이동",
                        onClick = onOpenStt,
                        modifier = Modifier.fillMaxWidth(),
                        variant = ButtonVariant.Secondary,
                    )
                }
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
            GtBadge(guide.usage, Tone.SUCCESS)
            Text("안내 문서: ${guide.urlLabel}", style = Gt.type.supporting, color = Gt.colors.textSecondary)
            GtCard {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    guide.steps.forEachIndexed { index, step ->
                        Text("${index + 1}. $step", style = Gt.type.body, color = Gt.colors.textPrimary)
                    }
                }
            }
            guide.note?.let {
                Text(it, style = Gt.type.supporting, color = Gt.colors.textSecondary)
            }
            Text(
                "API 키가 필요 없으며 오디오는 Tailscale 개인 네트워크를 통해 본인 PC로만 전송됩니다.",
                style = Gt.type.supporting,
                color = Gt.colors.textSecondary,
            )
        }
    }
}
