// SPDX-License-Identifier: AGPL-3.0-or-later

package one.wabbit.parsing

import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.io.StringReader
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BufferedCharInputStatusTest {
    @Test
    fun ringAndStreamingReportBufferExhaustedInsteadOfSilentEof() {
        for (factory in listOf<(String, Int) -> CharInput<TextAndPosSpan>>(
            { s, cap -> CharInput.ring(StringReader(s), TextAndPosSpan.spanLike, capacity = cap) },
            { s, cap -> CharInput.streaming(StringReader(s), TextAndPosSpan.spanLike, capacity = cap) },
        )) {
            val input = factory("abcde", 4)
            input.use {
                val read = StringBuilder()
                while (input.status == CursorStatus.Available) {
                    read.append(input.current)
                    input.advance()
                }
                assertEquals("abcd", read.toString())
                val exhausted = assertIs<CursorStatus.BufferExhausted>(input.status)
                assertEquals(4, exhausted.capacity)
                assertEquals(0L, exhausted.protectedOffset)

                // Releasing unmarked prefix allows compaction to read the remaining character!
                input.releaseUnmarkedPrefix()
                assertEquals(CursorStatus.Available, input.status)
                assertEquals('e', input.current)
                input.advance()
                assertEquals(CursorStatus.EndOfInput, input.status)
            }
        }
    }

    @Test
    fun ringInputSurfacesReaderCharsetDecodeErrorWithoutThrowing() {
        val badBytes = byteArrayOf(0x61, 0x62, 0xFF.toByte())
        val decoder =
            StandardCharsets.UTF_8
                .newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = InputStreamReader(ByteArrayInputStream(badBytes), decoder)
        val input = CharInput.ring(reader, TextAndPosSpan.spanLike, capacity = 2)
        input.use {
            while (input.status == CursorStatus.Available) {
                input.advance()
                input.releaseUnmarkedPrefix()
            }
            val err = assertIs<CursorStatus.DecodeError>(input.status)
            assertEquals(DecodeErrorKind.MalformedInput, err.kind)
        }
    }

    @Test
    fun seekableTerminatesWithBufferExhaustedInsteadOfHangingWhenFull() {
        val temp = Files.createTempFile("charinput-seekable-full", ".txt")
        try {
            Files.write(temp, "abcde".toByteArray(StandardCharsets.UTF_8))
            FileChannel.open(temp, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 4,
                    )
                val read = StringBuilder()
                while (input.status == CursorStatus.Available) {
                    read.append(input.current)
                    input.advance()
                }
                assertEquals("abcd", read.toString())
                val exhausted = assertIs<CursorStatus.BufferExhausted>(input.status)
                assertEquals(4, exhausted.capacity)
                assertNull(input.currentOrNull())

                input.releaseUnmarkedPrefix()
                assertEquals(CursorStatus.Available, input.status)
                assertEquals('e', input.current)
                input.advance()
                assertEquals(CursorStatus.EndOfInput, input.status)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    @Test
    fun seekableSurfacesMalformedUtf8AsTypedDecodeError() {
        val temp = Files.createTempFile("charinput-seekable-badutf8", ".bin")
        try {
            Files.write(temp, byteArrayOf(0x61, 0x62, 0xFF.toByte()))
            FileChannel.open(temp, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 16,
                        byteBufferSize = 2,
                    )
                assertEquals(CursorStatus.Available, input.status)
                assertEquals('a', input.current)
                input.advance()
                assertEquals(CursorStatus.Available, input.status)
                assertEquals('b', input.current)
                input.advance()
                val err = assertIs<CursorStatus.DecodeError>(input.status)
                assertEquals(DecodeErrorKind.MalformedInput, err.kind)
                assertEquals(2L, err.byteOffset)
                assertEquals(1, err.malformedLength)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    @Test
    fun seekableHandlesSurrogatePairAtBufferCapacityBoundaryWithoutHanging() {
        val temp = Files.createTempFile("charinput-seekable-surrogate", ".txt")
        try {
            // "abc" (3 chars) + "😀" (2 UTF-16 chars) with charCapacity = 4 -> 1 slot left when decoding 😀
            Files.write(temp, "abc\uD83D\uDE00".toByteArray(StandardCharsets.UTF_8))
            FileChannel.open(temp, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 16,
                    )
                val out = StringBuilder()
                while (input.status == CursorStatus.Available) {
                    out.append(input.current)
                    input.advance()
                }
                assertEquals("abc", out.toString())
                assertIs<CursorStatus.BufferExhausted>(input.status)

                input.releaseUnmarkedPrefix()
                while (input.status == CursorStatus.Available) {
                    out.append(input.current)
                    input.advance()
                }
                assertEquals(CursorStatus.EndOfInput, input.status)
                assertTrue(out.toString() == "abc\uD83D\uDE00")
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    @Test
    fun seekableTerminatesInsteadOfHangingWhenByteBufferSmallerThanMultibyteSequence() {
        val temp = Files.createTempFile("charinput-seekable-euro", ".txt")
        try {
            // 'a' (1 byte) + '€' (3 UTF-8 bytes) with byteBufferSize = 2
            Files.write(temp, "a\u20AC".toByteArray(StandardCharsets.UTF_8))
            FileChannel.open(temp, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 16,
                        byteBufferSize = 2,
                    )
                assertEquals(CursorStatus.Available, input.status)
                assertEquals('a', input.current)
                input.advance()
                val exhausted = assertIs<CursorStatus.BufferExhausted>(input.status)
                assertEquals(BufferKind.ByteBuffer, exhausted.bufferKind)
                assertEquals(2, exhausted.capacity)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    @Test
    fun distinctMarksAtSamePositionDoNotCollideInActiveMarkTracking() {
        val input = CharInput.ring(StringReader("a\nb\nc"), TextAndPosSpan.spanLike, capacity = 4)
        input.use {
            val callerMark = input.mark()
            val parserMark = input.mark()
            input.advance()
            input.capture(parserMark) // removes parserMark, must NOT remove callerMark!
            input.releaseUnmarkedPrefix()
            // callerMark still pins offset 0 so resetting to it succeeds!
            input.reset(callerMark)
            assertEquals(0L, input.index)
            assertEquals('a', input.current)

            // Releasing callerMark allows full compaction across the rest of the stream
            input.releaseMark(callerMark)
            while (input.status == CursorStatus.Available) {
                input.advance()
                input.releaseUnmarkedPrefix()
            }
            assertEquals(CursorStatus.EndOfInput, input.status)
        }
    }

    @Test
    fun seekableResetAfterCompactionPreservesCrlfPositionAndPeekIsOverflowSafe() {
        val temp = Files.createTempFile("charinput-seekable-crlf-reset", ".txt")
        try {
            Files.write(temp, "a\r\nbcdef".toByteArray(StandardCharsets.UTF_8))
            FileChannel.open(temp, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 16,
                    )
                input.advance() // '\r'
                input.advance() // '\n' at 2:1
                assertEquals(2L, input.line)
                assertEquals(1L, input.column)
                val lfMark = input.mark()
                input.advance() // 'b' at 2:1
                input.capture(lfMark) // releases lfMark from activeMarks so compaction can drop it
                input.releaseUnmarkedPrefix()
                input.advance() // 'c' forces compaction past lfMark
                input.advance() // 'd'
                input.advance() // 'e'

                input.reset(lfMark)
                assertEquals(2L, input.line)
                assertEquals(1L, input.column)
                assertEquals('\n', input.current)
                input.advance()
                assertEquals(2L, input.line)
                assertEquals(1L, input.column)
                assertEquals('b', input.current)
            }
        } finally {
            Files.deleteIfExists(temp)
        }

        // Expired mark > charCapacity from checkpoint replays cleanly without negative arraycopy
        val tempLong = Files.createTempFile("charinput-seekable-expired-replay", ".txt")
        try {
            Files.write(tempLong, "abcdefghij".toByteArray(StandardCharsets.UTF_8))
            FileChannel.open(tempLong, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 16,
                    )
                repeat(4) {
                    input.advance()
                    input.releaseUnmarkedPrefix()
                }
                val markAt4 = input.mark()
                input.releaseMark(markAt4)
                repeat(4) {
                    input.advance()
                    input.releaseUnmarkedPrefix()
                }
                input.reset(markAt4)
                assertEquals(4L, input.index)
                assertEquals('e', input.current)
            }

            // Reset to expired mark whose capture boundary (offset 2) precedes mark (offset 5) preserves capture() == "cde"
            FileChannel.open(tempLong, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 16,
                    )
                repeat(2) { input.advance() }
                input.releaseUnmarkedPrefix() // capAbs = 2
                repeat(3) { input.advance() } // index = 5 ('f')
                val markAt5 = input.mark()
                input.releaseMark(markAt5)
                repeat(4) {
                    input.advance()
                    input.releaseUnmarkedPrefix()
                }
                input.reset(markAt5)
                assertEquals(5L, input.index)
                assertEquals('f', input.current)
                assertEquals("cde", input.capture().raw)
            }

            // Same case with checkpointChars = 4 (checkpoint at 4 > capAbs=2) AND in-buffer reset with evicted capAbs
            FileChannel.open(tempLong, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_8,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 16,
                        checkpointChars = 4L,
                    )
                repeat(2) { input.advance() }
                input.releaseUnmarkedPrefix() // capAbs = 2
                repeat(3) { input.advance() } // index = 5 ('f')
                val markAt5 = input.mark()
                input.releaseMark(markAt5)
                // Case A: markAt5 still in buffer after compacting to 5, but capAbs=2 was evicted
                input.releaseUnmarkedPrefix()
                input.advance() // index = 6
                input.reset(markAt5)
                assertEquals(5L, input.index)
                assertEquals('f', input.current)
                assertEquals("cde", input.capture().raw)

                // Case B: advance past markAt5 (past checkpoint 4) so replay must pick checkpoint 0, not 4
                val markAt5Again = input.mark()
                input.releaseMark(markAt5Again)
                repeat(4) {
                    input.advance()
                    input.releaseUnmarkedPrefix()
                }
                input.reset(markAt5)
                assertEquals(5L, input.index)
                assertEquals('f', input.current)
                assertEquals("cde", input.capture().raw)
            }
        } finally {
            Files.deleteIfExists(tempLong)
        }

        // UTF-16LE with BOM preserves byte order across checkpoint replay after byte 0
        val tempUtf16 = Files.createTempFile("charinput-seekable-utf16le", ".txt")
        try {
            val bomAndText = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "abcdefghijklm".toByteArray(StandardCharsets.UTF_16LE)
            Files.write(tempUtf16, bomAndText)
            FileChannel.open(tempUtf16, StandardOpenOption.READ).use { ch ->
                val input =
                    CharInput.seekable(
                        channel = ch,
                        charset = StandardCharsets.UTF_16,
                        spanFactory = TextAndPosSpan.spanLike,
                        charCapacity = 4,
                        byteBufferSize = 32,
                        checkpointChars = 4L,
                    )
                repeat(4) { input.advance() }
                input.releaseUnmarkedPrefix() // capAbs = 4
                repeat(3) { input.advance() } // index = 7 ('h')
                val markAt7 = input.mark()
                input.releaseMark(markAt7)
                input.releaseUnmarkedPrefix()
                input.advance() // forces eviction of capAbs=4
                input.reset(markAt7)
                assertEquals('h', input.current)
                assertEquals("efg", input.capture().raw)
            }
        } finally {
            Files.deleteIfExists(tempUtf16)
        }

        // Overflow safety for peekStatus / peek / peekOrNull with Int.MAX_VALUE
        for (cursor in listOf(
            CharInput.ring(StringReader("ab"), TextAndPosSpan.spanLike, capacity = 4),
            CharInput.streaming(StringReader("ab"), TextAndPosSpan.spanLike, capacity = 4),
        )) {
            cursor.use {
                it.advance()
                assertEquals(CursorStatus.EndOfInput, it.peekStatus(Int.MAX_VALUE))
                assertEquals(null, it.peekOrNull(Int.MAX_VALUE))
                assertEquals(CharInput.EOB, it.peek(Int.MAX_VALUE))
            }
        }
    }
}

private inline fun <T : CharInput<*>, R> T.use(block: (T) -> R): R =
    try {
        block(this)
    } finally {
        close()
    }
