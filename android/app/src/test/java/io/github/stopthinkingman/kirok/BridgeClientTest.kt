package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.db.RecordingEntity
import io.github.stopthinkingman.kirok.data.model.RecordingSource
import io.github.stopthinkingman.kirok.worker.summaryMeta
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.data.model.SummaryParser
import io.github.stopthinkingman.kirok.network.bridge.AskErrors
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.network.bridge.AskTurn
import io.github.stopthinkingman.kirok.network.bridge.BridgeCapabilities
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.PROMPT_VERSION
import io.github.stopthinkingman.kirok.network.bridge.BridgeErrorCodes
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.SummaryFailurePolicy
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class BridgeClientTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() { server = MockWebServer().apply { start() } }

    @After
    fun tearDown() = runCatching { server.shutdown() }.let { }

    private fun client(token: String = "tok-123", url: String = server.url("/").toString()) =
        BridgeClient(OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build(), url, token, initialPollMs = 5, maxPollMs = 10)

    private fun request(provider: String = "", template: String = "call") = SummaryRequest(
        idempotencyKey = BridgeClient.idempotencyKey("a".repeat(64), template, provider.ifEmpty { "auto" }),
        provider = provider,
        fallbackOrder = listOf("agy", "claude", "codex"),
        template = template,
        transcript = "[00:00] 화자 1: 안녕하세요",
        meta = SummaryMeta(titleHint = "홍길동와(과)의 통화", folderType = "call", durationSec = 180.0, speakers = listOf("나", "홍길동")),
    )

    @Test
    fun idempotencyKeyCombinesAudioHashPromptVersionAndProvider() {
        val a = BridgeClient.idempotencyKey("abc", "call", "auto")
        assertEquals(a, BridgeClient.idempotencyKey("abc", "call", "auto"))
        assertTrue(a.startsWith("abc:$PROMPT_VERSION"))
        assertTrue(a.endsWith(":auto"))
        assertNotEquals(a, BridgeClient.idempotencyKey("abc", "call", "claude"))
        assertNotEquals(a, BridgeClient.idempotencyKey("abd", "call", "auto"))
        assertNotEquals(a, BridgeClient.idempotencyKey("abc", "meeting", "auto"))
    }

    @Test
    fun callFolderProtectsLegacyVoiceRowsOnSubmit() = runBlocking {
        val rec = RecordingEntity(
            mediaUri = "content://media/1", displayName = "Voice 001.m4a", relativePath = "Recordings/Call/",
            source = RecordingSource.VOICE, sizeBytes = 100, durationMs = 1000, dateAddedSec = 0,
            state = RecordingState.TRANSCRIBED,
        )
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"job-1","status":"queued"}"""))
        client().submit(request(template = "memo").copy(meta = rec.summaryMeta(emptyList())))
        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("call", body.getValue("meta").jsonObject.getValue("folder_type").jsonPrimitive.content)
        assertEquals("voice", rec.copy(relativePath = "Recordings/").summaryMeta(emptyList()).folderType)
    }

    @Test
    fun submitThenPollWithBearerAuth() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"job-1","status":"queued"}"""))
        server.enqueue(MockResponse().setBody("""{"job_id":"job-1","status":"running","provider_used":"","error_code":"","error_message":"","result":null,"attempts":[]}"""))
        server.enqueue(MockResponse().setBody(
            """{"job_id":"job-1","status":"done","provider_used":"claude","error_code":"","error_message":"","attempts":[],"result":{"title":"점심 약속","type":"call","summary":"금요일 점심","keywords":["점심"],"call_details":{"counterparty":"홍길동","purpose":"점심","commitments":["금요일 12시"],"my_todos":["식당 예약"],"their_todos":[]}}}""",
        ))
        val req = request()
        val result = client().summarize(req)
        val parsed = SummaryParser.parse(result)
        assertEquals("점심 약속", parsed.title)
        assertEquals(listOf("식당 예약"), parsed.call!!.myTodos)
        assertEquals("홍길동", parsed.call!!.counterpart)
        assertEquals(listOf("금요일 12시"), parsed.call!!.promises)

        val post = server.takeRequest()
        assertEquals("POST", post.method)
        assertEquals("/v1/summaries", post.path)
        assertEquals("Bearer tok-123", post.getHeader("Authorization"))
        assertEquals(req.idempotencyKey, post.getHeader("Idempotency-Key"))
        val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
        assertEquals(req.idempotencyKey, body["idempotency_key"]!!.jsonPrimitive.content)
        assertEquals("call", body["template"]!!.jsonPrimitive.content)
        assertEquals("", body["provider"]!!.jsonPrimitive.content) // "" = auto (bridge rejects unknown names)
        assertEquals(listOf("agy", "claude", "codex"), body["fallback_order"]!!.jsonArray.map { it.jsonPrimitive.content })
        val meta = body["meta"]!!.jsonObject
        assertEquals(false, body["no_sink"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(setOf("idempotency_key", "provider", "fallback_order", "template", "transcript", "meta", "no_sink"), body.keys)
        assertEquals(setOf("title_hint", "folder_type", "duration_sec", "speakers"), meta.keys)
        assertEquals("call", meta["folder_type"]!!.jsonPrimitive.content)
        assertEquals("180.0", meta["duration_sec"]!!.jsonPrimitive.content)
        assertEquals(listOf("나", "홍길동"), meta["speakers"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("/v1/summaries/job-1", server.takeRequest().path)
        val last = server.takeRequest()
        assertEquals("/v1/summaries/job-1", last.path)
        assertEquals("Bearer tok-123", last.getHeader("Authorization"))
    }

    @Test
    fun offlinePcKeepsSummaryPending() = runBlocking {
        val url = server.url("/").toString()
        server.shutdown()
        try {
            client(url = url).summarize(request())
            fail("expected offline")
        } catch (e: BridgeException.Offline) {
            val d = SummaryFailurePolicy.decide(e)
            assertEquals(RecordingState.SUMMARY_PENDING, d.state)
            assertTrue(d.autoRetry)
            assertFalse(d.notifyUser)
        }
    }

    @Test
    fun gatewayErrorsCountAsOffline() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(502))
        try {
            client().health(); fail()
        } catch (e: BridgeException.Offline) {
            assertEquals(RecordingState.SUMMARY_PENDING, SummaryFailurePolicy.decide(e).state)
        }
    }

    @Test
    fun notConfiguredWaitsWithoutNetwork() = runBlocking {
        val c = BridgeClient(OkHttpClient(), "", "")
        assertFalse(c.isConfigured)
        try {
            c.summarize(request()); fail()
        } catch (e: BridgeException.NotConfigured) {
            val d = SummaryFailurePolicy.decide(e)
            assertEquals(RecordingState.SUMMARY_PENDING, d.state)
            assertFalse(d.notifyUser)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun authExpiredIsSaidAndTriedAgain() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error_code":"auth_expired","error_message":"claude login"}"""))
        try {
            client().submit(request()); fail()
        } catch (e: BridgeException.Api) {
            assertEquals(BridgeErrorCodes.AUTH_EXPIRED, e.code)
            val d = SummaryFailurePolicy.decide(e)
            assertEquals(RecordingState.SUMMARY_PENDING, d.state)
            assertTrue(d.notifyUser && d.autoRetry)
            assertTrue(d.reasonKo.contains("로그인"))
        }
    }

    @Test
    fun rateLimitedStaysPendingAndRetries() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"code":"rate_limited"}}"""))
        try {
            client().submit(request()); fail()
        } catch (e: BridgeException.Api) {
            val d = SummaryFailurePolicy.decide(e)
            assertEquals(RecordingState.SUMMARY_PENDING, d.state)
            assertTrue(d.autoRetry)
            assertTrue(d.reasonKo.contains("한도"))
        }
    }

    @Test
    fun failedJobWithProviderUnavailable() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"j","status":"queued"}"""))
        server.enqueue(MockResponse().setBody("""{"job_id":"j","status":"failed","provider_used":"","error_code":"provider_unavailable","error_message":"all CLIs failed","result":null}"""))
        try {
            client().summarize(request()); fail()
        } catch (e: BridgeException.Api) {
            assertEquals(BridgeErrorCodes.PROVIDER_UNAVAILABLE, e.code)
            val d = SummaryFailurePolicy.decide(e)
            assertEquals(RecordingState.SUMMARY_PENDING, d.state)
            assertTrue(d.autoRetry)
            assertTrue(d.reasonKo.contains("CLI"))
        }
    }

    @Test
    fun timeoutAndQueueFullRetryAutomatically() {
        listOf("timeout" to 200, "queue_full" to 503).forEach { (code, http) ->
            val d = SummaryFailurePolicy.decide(BridgeException.Api(http, code, null))
            assertEquals(RecordingState.SUMMARY_PENDING, d.state)
            assertTrue(d.autoRetry)
        }
        assertEquals(RecordingState.NEEDS_ACTION, SummaryFailurePolicy.decide(BridgeException.Api(200, "invalid_output", null)).state)
    }

    @Test
    fun expiredJobIsResubmittedWithSameKey() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"old","status":"queued"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error_code":"not_found","error_message":"unknown or expired job id"}"""))
        server.enqueue(MockResponse().setBody("""{"job_id":"new","status":"done","result":{"title":"t","type":"memo","summary":"s","keywords":[],"memo_details":{"cleaned_body":"b","ideas":[],"next_actions":[]}}}"""))
        val req = request()
        val result = client().summarize(req)
        assertEquals("b", SummaryParser.parse(result).memo!!.body)
        val first = server.takeRequest(); server.takeRequest(); val third = server.takeRequest()
        assertEquals("POST", third.method)
        assertEquals(first.getHeader("Idempotency-Key"), third.getHeader("Idempotency-Key"))
    }

    @Test
    fun badTokenIsUnauthorized() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error_code":"unauthorized","error_message":"missing or invalid bearer token"}"""))
        try {
            client().health(); fail()
        } catch (e: BridgeException.Unauthorized) {
            assertEquals(RecordingState.NEEDS_ACTION, SummaryFailurePolicy.decide(e).state)
        }
    }

    @Test
    fun healthParsesListAndMapForms() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"ok":true,"version":"0.1.0","providers":[{"name":"claude","installed":true,"logged_in":true},{"name":"agy","installed":false}]}""",
        ))
        server.enqueue(MockResponse().setBody("""{"ok":true,"providers":{"codex":{"name":"codex","installed":true,"enabled":false,"version":"1.2","error":"not logged in"}},"fallback_order":["agy","claude","codex"]}"""))
        val h1 = client().health()
        assertTrue(h1.ok)
        assertEquals("0.1.0", h1.version)
        assertEquals(listOf("claude", "agy"), h1.providers.map { it.name })
        assertEquals(true, h1.providers[0].loggedIn)
        val h2 = client().health()
        assertTrue(h2.ok)
        assertEquals("codex", h2.providers.single().name)
        assertFalse(h2.providers.single().enabled)
        assertEquals("not logged in", h2.providers.single().message)
        assertEquals(listOf("agy", "claude", "codex"), h2.fallbackOrder)
        assertEquals("/v1/health", server.takeRequest().path)
    }

    @Test
    fun pairingPayload() {
        val p = BridgeClient.parsePairing("""{"v":1,"type":"kirok-bridge","url":"https://my-pc.example.invalid/","token":"abc"}""")!!
        assertEquals("https://my-pc.example.invalid", p.url)
        assertEquals("abc", p.token)
        assertEquals("t", BridgeClient.parsePairing("""{"bridge_url":"https://h.invalid","bearer_token":"t"}""")!!.token)
        assertNull(BridgeClient.parsePairing("""{"url":"http://insecure.invalid","token":"t"}"""))
        assertNull(BridgeClient.parsePairing("""{"url":"https://h.invalid"}"""))
        assertNull(BridgeClient.parsePairing("not json"))
    }

    @Test
    fun pairingRejectsWrongTypeOrVersion() {
        val tail = """"url":"https://h.invalid","token":"t""""
        // absent envelope fields stay accepted (manual paste)
        assertEquals("t", BridgeClient.parsePairing("""{$tail}""")!!.token)
        assertEquals("t", BridgeClient.parsePairing("""{"type":"kirok-bridge",$tail}""")!!.token)
        assertEquals("t", BridgeClient.parsePairing("""{"v":1,$tail}""")!!.token)
        // wrong type
        assertNull(BridgeClient.parsePairing("""{"v":1,"type":"other-app",$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"type":"GALAXY-TRANSCRIBE-BRIDGE",$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"type":null,$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"type":{},$tail}"""))
        // wrong version
        assertNull(BridgeClient.parsePairing("""{"v":2,"type":"kirok-bridge",$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"v":"1",$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"v":1.5,$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"v":null,$tail}"""))
        assertNull(BridgeClient.parsePairing("""{"v":[1],$tail}"""))
    }

    // ---- v0.2 contract (V2_UX_PLAN §6)

    @Test
    fun promptVersionV2AndMindmapKeySuffix() {
        assertEquals("v2", PROMPT_VERSION)
        assertEquals("abc:v2-call:auto", BridgeClient.idempotencyKey("abc", "call", "auto"))
        assertEquals("abc:v2-call+mm:auto", BridgeClient.idempotencyKey("abc", "call", "auto", includeMindmap = true))
    }

    @Test
    fun includeMindmapSentOnlyWhenRequested() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"j","status":"queued"}"""))
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"j2","status":"queued"}"""))
        client().submit(request())
        client().submit(request().copy(includeMindmap = true))
        val plain = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertFalse(plain.containsKey("include_mindmap")) // old bridges see exactly the v1 shape
        val mm = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("true", mm["include_mindmap"]!!.jsonPrimitive.content)
    }

    @Test
    fun healthCapabilitiesParsedWithLegacyDefault() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"ok":true,"version":"0.2.0","providers":{},"capabilities":{"ask":true,"mindmap":true,"templates":["auto","call","meeting","lecture","memo","interview","brief"]}}""",
        ))
        server.enqueue(MockResponse().setBody("""{"ok":true,"providers":{}}"""))
        val h = client().health()
        assertTrue(h.capabilities.ask)
        assertTrue(h.capabilities.mindmap)
        assertTrue(h.capabilities.supportsTemplate("interview"))
        val old = client().health()
        assertEquals(BridgeCapabilities.LEGACY, old.capabilities)
        assertFalse(old.capabilities.ask)
        assertFalse(old.capabilities.supportsTemplate("brief"))
        assertEquals(BridgeCapabilities.LEGACY, BridgeClient.parseCapabilities(Json.parseToJsonElement("""{"templates":[]}""")))
    }

    private fun askRequest() = AskRequest(
        question = "내가 해야 할 일만 정리해줘",
        transcript = "[00:12] 김팀장: 금요일까지 보내주세요",
        summary = "요약",
        history = listOf(AskTurn("user", "이전 질문"), AskTurn("assistant", "이전 답")),
        fallbackOrder = listOf("agy", "claude", "codex"),
    )

    @Test
    fun askPostsAndParsesAnswer() = runBlocking {
        server.enqueue(MockResponse().setBody(
            """{"answer":"금요일까지 견적서를 보내야 합니다.","citations":[{"t":"03:12","quote":"금요일까지 보내드릴게요"},{"t":"","quote":""}],"follow_ups":["상대가 하기로 한 일은?"],"provider_used":"agy","elapsed_ms":18240}""",
        ))
        val r = client().ask(askRequest())
        assertEquals("금요일까지 견적서를 보내야 합니다.", r.answer)
        assertEquals(1, r.citations.size)
        assertEquals("03:12", r.citations[0].t)
        assertEquals(listOf("상대가 하기로 한 일은?"), r.followUps)
        assertEquals("agy", r.providerUsed)
        assertEquals(18240L, r.elapsedMs)
        val post = server.takeRequest()
        assertEquals("/v1/ask", post.path)
        assertEquals("Bearer tok-123", post.getHeader("Authorization"))
        val body = Json.parseToJsonElement(post.body.readUtf8()).jsonObject
        assertEquals("내가 해야 할 일만 정리해줘", body["question"]!!.jsonPrimitive.content)
        assertEquals("assistant", body["history"]!!.jsonArray[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals(listOf("agy", "claude", "codex"), body["fallback_order"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(body.containsKey("meta"))
    }

    @Test
    fun askOnOldBridgeIsUnsupported() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(404).setBody("404 page not found\n"))
        server.enqueue(MockResponse().setResponseCode(405).setBody("Method Not Allowed"))
        repeat(2) {
            try {
                client().ask(askRequest()); fail()
            } catch (e: BridgeException.Unsupported) {
                assertEquals("PC 브리지를 업데이트하면 사용할 수 있어요", AskErrors.messageKo(e))
            }
        }
    }

    @Test
    fun askErrorsMapToKoreanMessages() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429).setHeader("Retry-After", "5").setBody("""{"error_code":"busy","error_message":"lane busy"}"""))
        server.enqueue(MockResponse().setResponseCode(504).setBody("""{"error_code":"timeout","error_message":"too slow"}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error_code":"bad_request","error_message":"question"}"""))
        server.enqueue(MockResponse().setResponseCode(200).setBody("""{"answer":"","citations":[],"follow_ups":[]}"""))
        val messages = (1..4).map { runCatching { client().ask(askRequest()) }.exceptionOrNull()!!.let(AskErrors::messageKo) }
        assertEquals("이전 질문에 답하는 중이에요", messages[0])
        assertEquals("시간이 너무 오래 걸려요 · 다시 시도해 주세요", messages[1])
        assertEquals("질문을 다시 입력해 주세요", messages[2])
        assertTrue(messages[3].startsWith("질문에 답하지 못했어요"))
    }
}
