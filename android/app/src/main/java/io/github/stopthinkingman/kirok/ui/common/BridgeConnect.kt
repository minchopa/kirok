package io.github.stopthinkingman.kirok.ui.common

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import io.github.stopthinkingman.kirok.graph
import io.github.stopthinkingman.kirok.ui.components.ButtonVariant
import io.github.stopthinkingman.kirok.ui.components.GtButton
import io.github.stopthinkingman.kirok.ui.components.GtTextField
import io.github.stopthinkingman.kirok.ui.theme.Gt
import io.github.stopthinkingman.kirok.ui.theme.GtSpace
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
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

suspend fun testBridge(context: Context, url: String, token: String): String = try {
    if (!BridgeClient.isAllowedUrl(url)) "HTTPS 주소만 사용할 수 있습니다 (예: Tailscale serve 주소)"
    else {
        val h = context.graph.bridgeProbe(url, token).health()
        val providers = h.providers.joinToString("\n") { p ->
            val parts = listOfNotNull(
                if (p.installed) "설치됨" else "미설치",
                if (!p.enabled) "사용 안 함" else null,
                p.version,
                when (p.loggedIn) { true -> "로그인됨"; false -> "로그인 필요"; null -> null },
            )
            "• ${p.name}: ${parts.joinToString(" · ")}" + (p.message?.let { " ($it)" } ?: "")
        }
        (if (h.ok) "연결 성공" else "연결됨(일부 문제)") + (h.version?.let { " · v$it" } ?: "") +
            (if (providers.isNotEmpty()) "\n$providers" else "") +
            (if (h.fallbackOrder.isNotEmpty()) "\nPC 기본 순서: ${h.fallbackOrder.joinToString(" → ")}" else "") +
            (if (h.capabilities.ask) "\nAI 질문·마인드맵 지원" else "\n구 버전 브리지: 업데이트하면 AI 질문·마인드맵·신규 템플릿을 쓸 수 있어요")
    }
} catch (e: BridgeException.Offline) {
    "연결 실패: PC가 꺼져 있거나 Tailscale이 연결되지 않았습니다"
} catch (e: BridgeException.Unauthorized) {
    "토큰이 거부되었습니다. PC에서 페어링 정보를 다시 확인하세요."
} catch (e: BridgeException.Api) {
    BridgeErrorCodes.messageKo(e.code, e.detail)
} catch (e: Exception) {
    "연결 실패: ${e.message}"
}

/** URL/token input + QR scan + JSON paste + connection test. */
@Composable
fun BridgeConnectSection(initialUrl: String, initialToken: String, onSave: (String, String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember(initialUrl) { mutableStateOf(initialUrl) }
    var token by remember(initialToken) { mutableStateOf(initialToken) }
    var status by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var pasteOpen by remember { mutableStateOf(false) }
    var raw by remember { mutableStateOf("") }

    fun applyPairing(raw: String) {
        val p = BridgeClient.parsePairing(raw)
        if (p == null) status = "페어링 정보 형식이 올바르지 않습니다 ({\"url\":\"https://…\",\"token\":\"…\"})"
        else { url = p.url; token = p.token; onSave(p.url, p.token); status = "페어링 정보를 저장했습니다" }
    }

    Column(verticalArrangement = Arrangement.spacedBy(GtSpace.md)) {
        Row(horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            GtButton("QR 스캔", { scanPairingQr(context, ::applyPairing) { status = it } }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
            GtButton("JSON 붙여넣기", { pasteOpen = !pasteOpen }, Modifier.weight(1f), variant = ButtonVariant.Secondary)
        }
        if (pasteOpen) {
            GtTextField(raw, { raw = it }, label = "페어링 JSON", singleLine = false, minLines = 3)
            GtButton("적용", { applyPairing(raw); pasteOpen = false }, enabled = raw.isNotBlank())
        }
        GtTextField(url, { url = it }, label = "PC 브리지 주소", placeholder = "https://…")
        GtTextField(token, { token = it }, label = "Bearer 토큰", visualTransformation = PasswordVisualTransformation())
        Row(horizontalArrangement = Arrangement.spacedBy(GtSpace.sm)) {
            GtButton("저장", {
                if (url.isNotBlank() && !BridgeClient.isAllowedUrl(url)) status = "HTTPS 주소만 사용할 수 있습니다"
                else { onSave(url, token); status = "저장했습니다" }
            }, Modifier.weight(1f))
            GtButton("연결 테스트", {
                testing = true
                status = "연결 확인 중…"
                scope.launch { status = testBridge(context, url, token); testing = false }
            }, Modifier.weight(1f), variant = ButtonVariant.Secondary, loading = testing, enabled = url.isNotBlank() && token.isNotBlank())
        }
        status?.let { Text(it, style = Gt.type.supporting, color = Gt.colors.textSecondary) }
    }
}
