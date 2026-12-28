package io.github.stopthinkingman.kirok.ui.common

import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import io.github.stopthinkingman.kirok.R
import io.github.stopthinkingman.kirok.ui.components.GtCard
import io.github.stopthinkingman.kirok.ui.components.ButtonSize
import io.github.stopthinkingman.kirok.network.bridge.BridgeHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.settings.rememberSecretDraft
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.ProviderNames
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.launch

/** Scans a pairing QR with Google's code scanner (no camera permission needed by this app). */
fun scanPairingQr(context: Context, onResult: (String) -> Unit, onError: (String) -> Unit) {
    val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
    GmsBarcodeScanning.getClient(context, options).startScan()
        .addOnSuccessListener { code -> code.rawValue?.let(onResult) ?: onError("QR 내용을 읽을 수 없습니다") }
        .addOnFailureListener { onError("QR 스캔을 사용할 수 없습니다: ${it.message}") }
}

@Composable
private fun Command(command: String) {
    val context = LocalContext.current
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(command, Modifier.weight(1f), style = Gt.type.supporting, fontFamily = FontFamily.Monospace)
        GtButton(stringResource(R.string.bridge_copy), {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("Kirok", command))
            Toast.makeText(context, "명령어를 복사했습니다", Toast.LENGTH_SHORT).show()
        }, variant = ButtonVariant.Secondary, size = ButtonSize.Sm)
    }
}

@Composable
private fun BridgeGuide() {
    val context = LocalContext.current
    var expanded by remember { mutableStateOf(false) }
    GtCard {
        Column(verticalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            Text(stringResource(R.string.bridge_why), style = Gt.type.label)
            Text(stringResource(R.string.bridge_use), style = Gt.type.supporting)
            GtButton((if (expanded) "▾ " else "▸ ") + stringResource(R.string.bridge_steps),
                { expanded = !expanded }, variant = ButtonVariant.Secondary)
            if (expanded) {
                Text(stringResource(R.string.bridge_download))
                GtButton(stringResource(R.string.bridge_link), {
                    val uri = Uri.parse("https://github.com/minchopa/kirok/blob/main/bridge/README.md")
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        .onFailure { Toast.makeText(context, "브라우저를 열 수 없습니다", Toast.LENGTH_SHORT).show() }
                }, variant = ButtonVariant.Secondary)
                Text(stringResource(R.string.bridge_pair))
                Command("kirok-bridge pair")
                Text(stringResource(R.string.bridge_serve))
                Command("tailscale serve --bg 8787")
                Command("kirok-bridge serve")
            }
        }
    }
}

internal fun pairingError(raw: String): Int {
    val type = runCatching { Json.parseToJsonElement(raw.trim()).jsonObject["type"]?.jsonPrimitive?.content }.getOrNull()
    return if (type == "galaxy-transcribe-bridge") R.string.bridge_old else R.string.bridge_invalid
}

internal fun bridgeBadge(h: BridgeHealth): String? {
    if (!h.ok) return null
    val available = h.providers.filter { it.installed && it.enabled && it.loggedIn != false && it.message.isNullOrBlank() }.joinToString(" · ") { ProviderNames.label(it.name) }
    return if (available.isEmpty()) "연결 완료" else "연결 완료 ($available 사용 가능)"
}

internal fun bridgeDetails(h: BridgeHealth): String {
    val providers = h.providers.joinToString("\n") { p ->
        val parts = listOfNotNull(
            if (p.installed) "설치됨" else "미설치",
            if (!p.enabled) "사용 안 함" else null,
            when (p.loggedIn) { true -> "로그인됨"; false -> "로그인 필요"; null -> null },
        )
        "• ${ProviderNames.label(p.name)}: ${parts.joinToString(" · ")}" + (p.message?.let { " ($it)" } ?: "")
    }
    return (if (h.ok) "브리지 상태" else "연결됨(일부 문제)") + (h.version?.let { " · v$it" } ?: "") +
        (if (providers.isNotEmpty()) "\n$providers" else "") +
        (if (h.fallbackOrder.isNotEmpty()) "\nPC 기본 순서: ${h.fallbackOrder.joinToString(" → ") { ProviderNames.label(it) }}" else "") +
        (if (h.capabilities.ask) "\nAI 질문·마인드맵 지원" else "\n구 버전 브리지: AI 질문·마인드맵·새 템플릿은 업데이트 필요")
}

@Composable
fun BridgeConnectSection(initialUrl: String, initialToken: String, onSaved: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Memory only, see SecretDrafts: the pasted pairing text has the token in it too.
    var url by rememberSecretDraft("bridge-url", initialUrl)
    var token by rememberSecretDraft("bridge-token", initialToken)
    var status by remember { mutableStateOf<String?>(null) }
    var badge by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var pasteOpen by rememberSaveable { mutableStateOf(false) }
    var raw by rememberSecretDraft("bridge-pairing", "")

    fun reset(message: String? = null) {
        job?.cancel()
        job = null
        badge = null
        status = message
    }

    fun check(address: String, secret: String, save: Boolean) {
        reset()
        if (address.isNotBlank() && !BridgeClient.isAllowedUrl(address)) {
            status = "HTTPS 주소만 사용할 수 있습니다"
            return
        }
        if (address.isBlank() != secret.isBlank()) {
            status = "주소와 토큰을 모두 입력하세요. 연결을 삭제하려면 둘 다 비워 주세요."
            return
        }
        status = "연결 확인 중…"
        val pending = if (save) context.graph.saveBridge(address, secret, onSaved) else null
        job = scope.launch(start = CoroutineStart.LAZY) {
            status = try {
                val h = if (pending != null) pending.await() else context.graph.bridgeProbe(address, secret).health()
                badge = h?.let(::bridgeBadge)
                if (h == null) "연결 정보를 삭제했습니다" else bridgeDetails(h)
            } catch (e: CancellationException) {
                throw e
            } catch (e: BridgeException.Offline) {
                "연결 실패: PC와 Tailscale, kirok-bridge serve 실행 상태를 확인하세요."
            } catch (e: BridgeException.Unauthorized) {
                "토큰이 거부되었습니다. PC에서 kirok-bridge pair를 다시 실행하세요."
            } catch (e: BridgeException.Api) {
                BridgeErrorCodes.messageKo(e.code, e.detail)
            } catch (e: Exception) {
                "브리지 정보를 확인할 수 없습니다. 주소와 토큰을 확인해 주세요."
            }
            job = null
        }
        job?.start()
    }

    fun applyPairing(input: String) {
        val p = BridgeClient.parsePairing(input) ?: return reset(context.getString(pairingError(input)))
        url = p.url
        token = p.token
        pasteOpen = false
        raw = ""
        check(p.url, p.token, true)
    }

    Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
        BridgeGuide()
        Row(horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            GtButton("QR 스캔", { scanPairingQr(context, ::applyPairing) { reset(it) } }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
            GtButton("JSON 붙여넣기", { pasteOpen = !pasteOpen }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
        }
        if (pasteOpen) {
            GtTextField(raw, { raw = it }, label = "페어링 JSON", singleLine = false, minLines = 3)
            GtButton("적용", { applyPairing(raw) }, enabled = raw.isNotBlank())
        }
        badge?.let {
            Text(it, Modifier.background(Gt.colors.successMuted, RoundedCornerShape(GtSpace.sm)).padding(GtSpace.sm),
                style = Gt.type.label, color = Gt.colors.textGreen)
        }
        GtTextField(url, { reset(); url = it }, label = "PC 브리지 주소", placeholder = "https://…")
        GtTextField(token, { reset(); token = it }, label = "Bearer 토큰", visualTransformation = PasswordVisualTransformation())
        Row(horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            GtButton("저장", { check(url.trim(), token.trim(), true) }, Modifier.weight(1f), enabled = job == null)
            GtButton("연결 테스트", { check(url.trim(), token.trim(), false) }, Modifier.weight(1f),
                variant = ButtonVariant.Secondary, loading = job != null, enabled = url.isNotBlank() && token.isNotBlank())
        }
        status?.let { Text(it, style = Gt.type.supporting, color = Gt.colors.textSecondary) }
    }
}
