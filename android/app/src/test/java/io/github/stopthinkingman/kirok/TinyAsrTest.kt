package io.github.stopthinkingman.kirok

import io.github.stopthinkingman.kirok.network.stt.ondevice.TinyAsr
import io.github.stopthinkingman.kirok.network.stt.ondevice.TinyAsr.Piece
import org.junit.Assert.assertEquals
import org.junit.Test

class TinyAsrTest {
    @Test
    fun linesBecomePieces() {
        assertEquals(listOf(Piece(400, " 바"), Piece(560, "울"), Piece(880, " 자신도.")), TinyAsr.parse("400\t 바\n560\t울\n880\t 자신도."))
        assertEquals(emptyList<Piece>(), TinyAsr.parse(""))
        assertEquals(listOf(Piece(1, "a\tb")), TinyAsr.parse("x\t버림\n\t버림\n5\n7\t\n1\ta\tb"))
    }
}
