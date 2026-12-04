// SPDX-License-Identifier: AGPL-3.0-or-later

package one.wabbit.parsing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InMemoryCharInputStatusTest {
    @Test
    fun distinguishesUffffSourceCharFromEndOfInput() {
        val input = CharInput.withTextAndPosSpans("a\uFFFF,b")
        assertEquals(CursorStatus.Available, input.status)
        assertEquals('a', input.currentOrNull())
        assertEquals('\uFFFF', input.peekOrNull(1))
        assertEquals(',', input.peekOrNull(2))
        assertEquals('b', input.peekOrNull(3))
        assertNull(input.peekOrNull(4))
        assertNull(input.peekOrNull(-1))

        input.advance()
        assertEquals(CursorStatus.Available, input.status)
        assertEquals('\uFFFF', input.current)
        assertEquals('\uFFFF', input.currentOrNull())

        input.advance()
        assertEquals(CursorStatus.Available, input.status)
        assertEquals(',', input.currentOrNull())

        input.advance()
        input.advance()
        assertEquals(CursorStatus.EndOfInput, input.status)
        assertNull(input.currentOrNull())
        assertFalse(input.ensure(1))
        assertTrue(input.ensure(0))
    }

    @Test
    fun advanceAtEndOfInputIsIdempotentAndSafeForCapture() {
        val input = CharInput.withTextAndPosSpans("a")
        val mark = input.mark()
        input.advance()
        assertEquals(1L, input.index)
        assertEquals(CursorStatus.EndOfInput, input.status)
        input.advance()
        input.advance()
        assertEquals(1L, input.index)
        val span = input.capture(mark)
        assertEquals("a", span.raw)
    }

    @Test
    fun crlfLineTrackingMatchesBufferedCursorsAndPeekHandlesIntMaxValue() {
        val input = CharInput.withTextAndPosSpans("a\r\nb")
        input.advance() // at '\r' (1:2)
        assertEquals(1L, input.line)
        assertEquals(2L, input.column)
        input.advance() // at '\n' (2:1)
        assertEquals(2L, input.line)
        assertEquals(1L, input.column)
        val lfMark = input.mark()
        input.advance() // at 'b' (2:1)
        assertEquals(2L, input.line)
        assertEquals(1L, input.column)
        input.reset(lfMark)
        input.advance()
        assertEquals(2L, input.line)
        assertEquals(1L, input.column)

        assertEquals(CursorStatus.EndOfInput, input.peekStatus(Int.MAX_VALUE))
        assertNull(input.peekOrNull(Int.MAX_VALUE))
        assertEquals(CharInput.EOB, input.peek(Int.MAX_VALUE))
    }
}
