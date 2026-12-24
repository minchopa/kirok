package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelState
import io.github.stopthinkingman.kirok.network.stt.ondevice.ModelStates
import org.junit.Assert.assertEquals
import org.junit.Test

/** "받는 중" ends with the download, whoever ends it. */
class ModelStatesTest {
    private val s = ModelStates()
    private val half = ModelState.Downloading(1, 2)

    @Test fun `stopped by the system it waits for the next start`() {
        s.queued("m"); s.progress("m", half); s.stopped("m")
        assertEquals(ModelState.Queued, s["m"])
        s.progress("m", half); s.set("m", ModelState.Ready)
        assertEquals(ModelState.Ready, s["m"])
    }

    @Test fun `cancelled by the user nothing the dying download says comes through`() {
        s.queued("m"); s.progress("m", half); s.cancel("m")
        s.progress("m", half); s.progress("m", ModelState.Extracting)
        assertEquals(ModelState.Absent, s["m"])
        s.stopped("m"); assertEquals(ModelState.Absent, s["m"])
    }

    @Test fun `asked for again while the cancelled one still ends`() {
        s.queued("m"); s.cancel("m"); s.queued("m"); s.stopped("m")
        assertEquals("the new one is queued", ModelState.Queued, s["m"])
        s.progress("m", half); assertEquals(half, s["m"])
        assertEquals(mapOf("m" to half), s.flow.value)
    }
}
