package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.data.budget.NetworkHold
import io.github.stopthinkingman.kirok.data.budget.UploadPolicy
import io.github.stopthinkingman.kirok.data.budget.WifiWait
import io.github.stopthinkingman.kirok.data.model.RecordingState
import io.github.stopthinkingman.kirok.network.bridge.AskErrors
import io.github.stopthinkingman.kirok.network.bridge.AskRequest
import io.github.stopthinkingman.kirok.network.bridge.BridgeClient
import io.github.stopthinkingman.kirok.network.bridge.BridgeException
import io.github.stopthinkingman.kirok.network.bridge.PolishRequest
import io.github.stopthinkingman.kirok.network.bridge.PolishUtteranceWire
import io.github.stopthinkingman.kirok.network.bridge.SummaryFailurePolicy
import io.github.stopthinkingman.kirok.network.bridge.SummaryMeta
import io.github.stopthinkingman.kirok.network.bridge.SummaryRequest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

/**
 * Red-team 1/3 P1 (v3.1): the Wi-Fi-only decision is re-made right before every content POST, so a switch to mobile
 * data after the first check (search, DB reads, health) sends nothing.
 */
class WifiSendGateTest {
    private lateinit var server: MockWebServer
    /** Simulated "latest settings + network" read by the gate at send time. */
    private var wifiOnly = true
    private var metered = false
    private var gateCalls = 0

    @Before fun setUp() { server = MockWebServer().apply { start() } }
    @After fun tearDown() = runCatching { server.shutdown() }.let { }

    private fun client() = BridgeClient(
        OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build(), server.url("/").toString(), "tok",
        initialPollMs = 5, maxPollMs = 10,
        sendAllowed = { gateCalls++; UploadPolicy.bridgeAllowed(metered, wifiOnly) },
    )

    private val ask = AskRequest(question = "언제였지?", transcript = "[00:00] 화자 1: 비밀 내용")
    private val summary = SummaryRequest(
        idempotencyKey = "k", provider = "", fallbackOrder = listOf("claude"), template = "memo",
        transcript = "[00:00] 화자 1: 비밀 내용", meta = SummaryMeta(titleHint = "t", folderType = "voice", durationSec = 1.0),
    )
    private val polish = PolishRequest("p", listOf(PolishUtteranceWire(0, "비밀 내용")))

    private inline fun expectHold(block: () -> Unit) {
        try { block(); fail("expected WifiOnlyHold") } catch (_: BridgeException.WifiOnlyHold) { }
    }

    @Test fun switchToMobileAfterTheFirstCheckSendsNoBody(): Unit = runBlocking {
        // First check (screen / worker loop) passed on Wi-Fi …
        assertTrue(UploadPolicy.bridgeAllowed(metered, wifiOnly))
        // … then the phone moved to mobile data while searching / reading the DB / probing health.
        metered = true
        val c = client()
        expectHold { c.ask(ask) }
        expectHold { c.summarize(summary) }
        expectHold { c.submitPolish(polish) }
        expectHold { c.polish(polish) }
        assertEquals(0, server.requestCount) // not one body left the phone
        assertEquals(4, gateCalls)
    }

    @Test fun gateIsReadAtSendTimeNotAtClientCreation(): Unit = runBlocking {
        val c = client() // created while on mobile data …
        metered = true
        expectHold { c.ask(ask) }
        metered = false // … back on Wi-Fi: the same client sends
        server.enqueue(MockResponse().setBody("""{"answer":"3월 2일","citations":[],"follow_ups":[]}"""))
        assertEquals("3월 2일", c.ask(ask).answer)
        assertEquals(1, server.requestCount)
        // Wi-Fi only off: mobile data is fine (v3 behaviour).
        metered = true; wifiOnly = false
        server.enqueue(MockResponse().setBody("""{"answer":"네","citations":[],"follow_ups":[]}"""))
        assertEquals("네", c.ask(ask).answer)
        assertEquals(2, server.requestCount)
    }

    @Test fun resubmitAfterBridgeRestartIsGatedToo(): Unit = runBlocking {
        server.enqueue(MockResponse().setResponseCode(202).setBody("""{"job_id":"j1","status":"queued"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error_code":"not_found","error_message":"gone"}"""))
        // The first submit goes out on Wi-Fi; the job is lost; by the resubmit the phone is on mobile data.
        var first = true
        val gated = BridgeClient(
            OkHttpClient.Builder().readTimeout(2, TimeUnit.SECONDS).build(), server.url("/").toString(), "tok",
            initialPollMs = 5, maxPollMs = 10, sendAllowed = { if (first) { first = false; true } else false },
        )
        expectHold { gated.summarize(summary) }
        assertEquals(2, server.requestCount) // submit + poll; no second POST
        assertEquals("POST", server.takeRequest().method)
        assertEquals("GET", server.takeRequest().method)
    }

    @Test fun heldSummaryWaitsForWifiAndAskKeepsTheQuestion() {
        val d = SummaryFailurePolicy.decide(BridgeException.WifiOnlyHold())
        assertEquals(RecordingState.SUMMARY_PENDING, d.state) // waits, not a failure
        assertFalse(d.autoRetry) // no 5-minute retry timer …
        assertFalse(d.notifyUser)
        // … the worker records a Wi-Fi wait, which only arms the UNMETERED kick → resumes on Wi-Fi.
        assertEquals(setOf(NetworkHold.Wake.SUMMARY_WIFI), NetworkHold.afterSummaryPass(retryLater = false, wifiWait = true))
        // Ask shows the Wi-Fi message the screens use to put the question back into the field.
        assertEquals(WifiWait.ASK_BLOCKED, AskErrors.messageKo(BridgeException.WifiOnlyHold()))
    }
}
