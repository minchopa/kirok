package io.github.stopthinkingman.kirok.network.stt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/** What the MAI servers said about a failure, in words that may be shown: no key, no address, no body that came back. */
internal object MaiErrors {
    const val MAX = 200
    const val BILLED = "요금이 청구됐을 수 있으니 확인 후 다시 시도해 주세요."
    const val BAD_RESPONSE = "MAI가 보낸 전사 결과가 비었거나 읽을 수 없습니다."
    private const val MAYBE_BILLED = "요금이 청구됐을 수 있습니다."
    /** Last, so that [withNext] can say before it what the next try does. */
    private const val OTHER_TOO = "다른 전사 엔진을 고를 수도 있습니다."
    const val LOST = "MAI의 응답을 받지 못했습니다. $MAYBE_BILLED $OTHER_TOO"

    /** Between what the user is told and the server's own words, which come last. [clean] leaves no line break in them. */
    const val SERVER = "\n서버 응답: "
    private const val NOT_BILLED = "요금은 없는 것으로 처리했습니다."
    /** OpenRouter's code for audio that the provider could not read; it may stand anywhere in the answer, also in JSON inside a text. */
    private const val BAD_AUDIO = "invalid_audio"
    private const val OTHER_ENGINE = "다른 전사 엔진을 골라 주세요."

    /**
     * The one rule about money: the text here, the budget entry and the retry follow it. A 4xx was turned down before any
     * work and costs nothing. A 408 may come after the server worked on the audio and ran out of time, so it may have been
     * billed like every 5xx.
     */
    fun billing(code: Int): Billing = if (code in 400..499 && code != 408) Billing.NOT_BILLED else Billing.UNKNOWN

    /** The audio was refused, not the request. */
    fun badAudio(code: Int, body: String?): Boolean = code == 400 && body != null && BAD_AUDIO in body

    /** The provider or its gateway gave up on it while working. */
    fun unanswered(code: Int): String = "MAI 서버가 처리 중에 응답하지 못했습니다 ($code). $MAYBE_BILLED $OTHER_TOO"

    /** [text] with what trying again will do; only for what really will be so. */
    fun withNext(text: String, next: String): String = when {
        OTHER_TOO in text -> text.replaceFirst(OTHER_TOO, "$next $OTHER_TOO")
        BILLED in text -> text.replaceFirst(BILLED, "$MAYBE_BILLED $next")
        else -> text
    }

    /** First what it means and what to do: lists and notifications cut the end. Only the server's words are shortened. */
    fun message(code: Int, body: String?, key: String): String {
        val text = when (code) {
            401, 403 -> "MAI API 키와 권한을 확인해 주세요 ($code)."
            402 -> "OpenRouter 크레딧을 충전해 주세요 ($code)."
            413 -> "오디오 파일이 너무 큽니다 ($code). $OTHER_ENGINE"
            429 -> "MAI가 요청이 많아 거절했습니다 ($code). $NOT_BILLED 잠시 뒤 다시 시도해 주세요."
            408, in 500..599 -> unanswered(code)
            400 -> if (!badAudio(code, body)) refused(code) else
                "MAI가 이 녹음의 오디오 형식을 읽지 못했습니다 ($code). $NOT_BILLED 다시 보내도 같을 수 있으니 $OTHER_ENGINE"
            in 400..499 -> refused(code)
            else -> "MAI 서버 오류 ($code). $BILLED"
        }
        return text + server(body?.let { reason(it, key) })
    }

    private fun refused(code: Int) = "MAI가 요청을 거절했습니다 ($code). $NOT_BILLED 되풀이되면 $OTHER_ENGINE"

    fun badResponse(body: String, key: String): String = "$BAD_RESPONSE $BILLED" + server(reason(body, key))

    private fun server(said: String?): String = said?.let { SERVER + it }.orEmpty()

    /**
     * `error.message`, else `error.code`; Azure Speech documents the same fields without the `error` around them. OpenRouter
     * may say only [GENERIC] there and pass the provider's own words in `error.metadata.raw`, which then come first, or its
     * code in `error.metadata.provider_code`. Each piece is hidden on its own: what is hidden in one ends with it.
     */
    fun reason(body: String, key: String): String? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val error = root["error"] as? JsonObject ?: root
        val metadata = error["metadata"] as? JsonObject
        val message = error.text("message")?.let { hide(it, key) }?.ifEmpty { null }
        val raw = metadata?.get("raw")?.let(::provider)?.let { hide(it, key) }?.takeIf { it.replace(HIDDEN, "").any(Char::isLetterOrDigit) }
        if (raw != null) return if (message == null || same(message, GENERIC)) cut(raw) else both(raw, message)
        val code = (metadata?.get("provider_code") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.let { hide(it, key) }?.ifEmpty { null }
        return when {
            code == null -> (message ?: error.text("code")?.let { hide(it, key) })?.ifEmpty { null }?.let { cut(it) }
            message == null -> cut(code)
            message.contains(code, ignoreCase = true) -> cut(message)
            else -> both(message, code)
        }
    }

    private const val GENERIC = "Provider returned error"
    private const val BETWEEN = " / "
    /** More than any reason needs. The patterns below take time by the square of a long text without spaces. */
    private const val READ = 4000
    private val MARKUP = Regex("(?i)^\\s*<|<(?:!doctype|html|head|body)\\b")
    /** What starts like this and cannot be read is a broken or cut answer, with anything in it. "[InvalidAudio] Too short" is not. */
    private val JSON = Regex("^\\s*(?:\\{|\\[\\s*[\\[{\"\\]])")

    private fun JsonObject.text(name: String) = (this[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    /** The reason in what the provider answered: an object, the same as text, or plain words. Of anything else nothing is shown. */
    private fun provider(raw: JsonElement): String? = when (raw) {
        is JsonObject -> {
            val error = raw["error"] as? JsonObject
            sequenceOf(error?.text("message"), raw.text("message"), error?.text("code"), raw.text("code")).filterNotNull().firstNotNullOfOrNull(::words)
        }
        is JsonPrimitive -> if (raw.isString) words(raw.content) else null
        else -> null
    }

    private fun words(text: String): String? {
        if (JSON.containsMatchIn(text)) return runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()?.let(::provider)
        if (text.isBlank() || MARKUP.containsMatchIn(text) || text.any { it == '\uFFFD' || it.isISOControl() && !it.isWhitespace() }) return null
        // A word that the end of what is read cuts in two could be the start of a key.
        return if (text.length <= READ) text else text.take(READ).dropLastWhile { !it.isWhitespace() }.ifBlank { null }
    }

    private fun same(a: String, b: String): Boolean = a.trimEnd('.').equals(b.trimEnd('.'), ignoreCase = true)

    /** Both are shown, in this order; when they are too long together, neither pushes the other out. The same words are said once. */
    private fun both(first: String, second: String): String {
        if (first.contains(second.trimEnd('.'), ignoreCase = true)) return cut(first)
        if (second.contains(first.trimEnd('.'), ignoreCase = true)) return cut(second)
        val room = MAX - BETWEEN.length
        val a = cut(first, maxOf(room / 2, room - second.length))
        return a + BETWEEN + cut(second, room - a.length)
    }

    private const val HIDDEN = "(가림)"
    private const val HEADERS = "(?:proxy-)?(?:authorization|authentication-info)|(?:proxy|www)-authenticate|ocp-apim-subscription-key|(?:x-)?(?:goog-)?api-?key|x-amz-[a-z0-9-]+|x-ms-[a-z0-9-]+|(?:set-)?cookie"
    /**
     * An authorization header has any number of fields, quoted or not, folded over lines, inside JSON inside the text:
     * where one ends is a guess, so nothing after its name is kept.
     */
    private val HEADER = Regex("(?is)(?<![\\w-])(?:$HEADERS)[\\\\\"'\\s]*[:=].*")
    /** The same without the header's name: "Digest username=…", "AWS4-HMAC-SHA256 Credential=…, Signature=…". */
    private val SCHEME = Regex("(?is)(?<![\\w-])(?:digest|aws4-[a-z0-9-]+|hmac[a-z0-9-]*|hawk|mac|oauth|signature|sharedkey(?:lite)?|bearer|basic|negotiate|ntlm)\\s+[a-z_-]+[\\\\\"'\\s]*=.*")
    private val TOKEN = Regex("(?i)(?<![\\w-])(?:bearer|basic|negotiate|ntlm|sharedkey(?:lite)?)\\s+[\\\\\"']?[^\\s\\\\\"',;]{6,}")
    private val BEARER = Regex("(?i)\\bbearer\\s+\\S+")
    /** The fields whose value is hidden, also at the end of a longer name: x_sig, session-token. The one list of them. */
    private const val FIELDS = "(?:[\\w-]*[_-])?(?:credential|signed-?headers|signature|sig|c?nonce|opaque|response|mac|hash|(?:client)?secret|password|passwd|(?:access|refresh|id|session|auth|sas)?token|(?:api|access)?key)"
    /**
     * `name=value`, `name: value`, `"name" : "value"`: the value goes however short it is and whatever stands between. After an
     * everyday word ("key: …") a word of a plain explanation may go too.
     */
    private val FIELD = Regex(
        "(?i)(?<![\\w-])$FIELDS[\\\\\"'`)\\]\\s]*(?:[:=]|%3[ad])[:=>\\s]*(?:[\\[{(]\\s*)*(?:(?:bearer|basic|digest|negotiate|ntlm|sharedkey(?:lite)?)\\s+)?" +
            "(?:\\\\*\"[^\"]*\"?|\\\\*'[^']*'?|[^\\s,;]+)",
    )
    private val URL = Regex("(?i)\\b[a-z][a-z0-9+.-]*://\\S+")
    /** An address without a scheme. Hidden whole before [FIELD] would take only the signature out of it. */
    private val SIGNED = Regex("(?i)[^\\s\"']*[?&](?:sig|signature|token|key|x-amz-[a-z-]+|se|sv)=[^\\s\"']*")
    private val KEY_LIKE = Regex("(?i)\\bsk-[a-z0-9_*.-]+")
    /** This long without a space: a key, a signature or audio in base64, unless it is made of [NAMES]. */
    private val LONG = Regex("[A-Za-z0-9+/=_.*%-]{24,}")
    /** Field and model names, which say what was wrong: enhancedMode.modelOptions.timestamps, mai-transcribe-2.5. */
    private val NAMES = Regex("(?:[A-Za-z]{1,30}|[0-9]{1,4})(?:[/._-](?:[A-Za-z]{1,30}|[0-9]{1,4}))*[.]?")
    private const val PART = 6

    /** Hidden first and shortened after that, so that no cut leaves the start of a key behind. */
    fun clean(text: String, key: String): String = cut(hide(text, key))

    private fun hide(text: String, key: String): String {
        var s = text.map { if (it.isISOControl() || it == '\uFFFD' || it.isWhitespace()) ' ' else it }.joinToString("")
        if (key.length >= PART) s = s.replace(key, HIDDEN)
        for (r in listOf(HEADER, SCHEME, TOKEN, BEARER, URL, SIGNED, FIELD, KEY_LIKE)) s = r.replace(s, HIDDEN)
        s = LONG.replace(s) { if (NAMES.matches(it.value)) it.value else HIDDEN }
        // Servers repeat a part of a wrong key ("abc123***9z"): any word that shares six characters in a row with it.
        val parts = key.lowercase().windowed(PART).toSet()
        return s.split(' ').filter { it.isNotEmpty() }
            .joinToString(" ") { w -> if (w != HIDDEN && w.lowercase().windowed(PART).any { it in parts }) HIDDEN else w }
    }

    private fun cut(s: String, max: Int = MAX): String {
        if (s.length <= max) return s
        var end = max - 1
        if (s[end - 1].isHighSurrogate()) end--
        return s.take(end) + "…"
    }
}
