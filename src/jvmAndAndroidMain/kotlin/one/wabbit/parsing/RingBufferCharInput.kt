// SPDX-License-Identifier: AGPL-3.0-or-later

package one.wabbit.parsing

import java.io.Reader
import java.nio.charset.CharacterCodingException
import java.nio.charset.MalformedInputException
import java.nio.charset.UnmappableCharacterException
import java.util.WeakHashMap

/**
 * [CharInput] backed by a bounded ring buffer over a [Reader].
 *
 * Active marks and the implicit capture boundary protect buffered regions from compaction.
 * Resetting or capturing from a mark whose region has been compacted fails with
 * `IllegalArgumentException`.
 *
 * @param Span span type produced by captures.
 * @param reader source reader; closed by [close].
 * @param spanFactory factory used to build captured spans.
 * @param capacity maximum number of buffered characters.
 */
class RingBufferCharInput<out Span>(
    private val reader: Reader,
    private val spanFactory: SpanFactory<Span>,
    private val capacity: Int = 64 * 1024,
) : CharInput<Span>(), AutoCloseable {
    private val buf: CharArray
    private var baseAbs: Long = 0L // absolute offset of buf[0]
    private var head: Int = 0 // read cursor
    private var tail: Int = 0 // write cursor (exclusive)
    private var eofSeen = false
    private var bufferExhausted = false
    private var pendingDecodeError: CursorStatus.DecodeError? = null
    private var lastConsumedWasCr = false

    override var line: Long = 1L
    override var column: Long = 1L
    override val index: Long
        get() = baseAbs + head

    override var current: Char = EOB

    override val status: CursorStatus
        get() =
            when {
                head < tail -> CursorStatus.Available
                pendingDecodeError != null -> pendingDecodeError!!
                eofSeen -> CursorStatus.EndOfInput
                else -> CursorStatus.BufferExhausted(capacity, earliestProtectedAbs())
            }

    // Weakly track active marks so compaction doesn't drop their region
    private val activeMarks: WeakHashMap<Mark, Long> = WeakHashMap()

    private class Mark(
        val abs: Long,
        val line: Long,
        val col: Long,
        val capAbs: Long,
        val capLine: Long,
        val capCol: Long,
        val lastWasCr: Boolean,
    ) : CharInput.Mark {
        override val pos: Pos
            get() = Pos(line, col, abs)
    }

    private var lastCapAbs: Long = 0L
    private var lastCapLine: Long = 1L
    private var lastCapCol: Long = 1L

    init {
        require(capacity > 0) { "capacity must be positive: $capacity" }
        buf = CharArray(capacity)
        ensure(1)
        current = if (head < tail) buf[head] else EOB
    }

    override fun close() {
        reader.close()
    }

    override fun releaseUnmarkedPrefix() {
        lastCapAbs = index
        lastCapLine = line
        lastCapCol = column
        if (bufferExhausted) {
            compact()
            if (tail < capacity) {
                bufferExhausted = false
                ensure(1)
            }
        }
    }

    override fun ensure(n: Int): Boolean {
        if (n <= 0) return true
        while ((tail - head) < n && !eofSeen && pendingDecodeError == null) {
            if (tail >= capacity) compact()
            val space = capacity - tail
            if (space <= 0) {
                bufferExhausted = true
                break
            }
            val read =
                try {
                    reader.read(buf, tail, space)
                } catch (e: MalformedInputException) {
                    pendingDecodeError =
                        CursorStatus.DecodeError(
                            kind = DecodeErrorKind.MalformedInput,
                            byteOffset = null,
                            malformedLength = e.inputLength,
                        )
                    break
                } catch (e: UnmappableCharacterException) {
                    pendingDecodeError =
                        CursorStatus.DecodeError(
                            kind = DecodeErrorKind.UnmappableCharacter,
                            byteOffset = null,
                            malformedLength = e.inputLength,
                        )
                    break
                } catch (_: CharacterCodingException) {
                    pendingDecodeError =
                        CursorStatus.DecodeError(
                            kind = DecodeErrorKind.MalformedInput,
                            byteOffset = null,
                            malformedLength = null,
                        )
                    break
                }
            if (read < 0) {
                eofSeen = true
                bufferExhausted = false
                break
            }
            if (read == 0) break
            bufferExhausted = false
            tail += read
        }
        current = if (head < tail) buf[head] else EOB
        return (tail - head) >= n
    }

    private fun earliestProtectedAbs(): Long {
        var min = lastCapAbs
        val it = activeMarks.values.iterator()
        while (it.hasNext()) {
            val v = it.next()
            if (v < min) min = v
        }
        return min
    }

    private fun compact() {
        val minProtected = earliestProtectedAbs()
        val drop = (minProtected - baseAbs).toInt().coerceIn(0, head)
        if (drop <= 0) return
        System.arraycopy(buf, drop, buf, 0, tail - drop)
        head -= drop
        tail -= drop
        baseAbs += drop.toLong()
    }

    override fun advance() {
        ensure(1)
        if (head >= tail) {
            current = EOB
            return
        }
        val c = buf[head++]
        when {
            c == '\r' -> {
                line += 1
                column = 1
                lastConsumedWasCr = true
            }
            c == '\n' && lastConsumedWasCr -> {
                lastConsumedWasCr = false
            }
            c == '\n' -> {
                line += 1
                column = 1
                lastConsumedWasCr = false
            }
            else -> {
                column += 1
                lastConsumedWasCr = false
            }
        }
        current =
            if (head < tail) {
                buf[head]
            } else if (ensure(1) && head < tail) {
                buf[head]
            } else {
                EOB
            }
    }

    override fun peek(index: Int): Char {
        if (index < 0) return EOB
        val requested = minOf(index.toLong() + 1L, capacity.toLong() + 1L).toInt()
        ensure(requested)
        return if (index.toLong() < (tail - head).toLong()) buf[head + index] else EOB
    }

    override fun peekOrNull(index: Int): Char? {
        if (index < 0) return null
        val requested = minOf(index.toLong() + 1L, capacity.toLong() + 1L).toInt()
        ensure(requested)
        return if (index.toLong() < (tail - head).toLong()) buf[head + index] else null
    }

    override fun peekStatus(index: Int): CursorStatus {
        if (index < 0) return CursorStatus.EndOfInput
        val requested = minOf(index.toLong() + 1L, capacity.toLong() + 1L).toInt()
        ensure(requested)
        return when {
            index.toLong() < (tail - head).toLong() -> CursorStatus.Available
            pendingDecodeError != null -> pendingDecodeError!!
            eofSeen -> CursorStatus.EndOfInput
            else -> CursorStatus.BufferExhausted(capacity, earliestProtectedAbs(), BufferKind.CharBuffer)
        }
    }

    override fun peekN(index: Int, len: Int): String? {
        if (index < 0 || len < 0) return null
        val neededLong = index.toLong() + len.toLong()
        if (neededLong > capacity.toLong()) return null
        if (!ensure(neededLong.toInt())) return null
        val start = head + index
        val end = start + len
        if (end > tail) return null
        return buf.concatToString(start, end)
    }

    override fun mark(): CharInput.Mark {
        val m = Mark(this.index, line, column, lastCapAbs, lastCapLine, lastCapCol, lastConsumedWasCr)
        activeMarks[m] = minOf(m.abs, m.capAbs)
        return m
    }

    override fun releaseMark(mark: CharInput.Mark) {
        if (mark is Mark) {
            activeMarks.remove(mark)
        }
    }

    override fun reset(mark: CharInput.Mark) {
        mark as Mark
        val relLong = mark.abs - baseAbs
        require(relLong in 0L..tail.toLong()) { "Mark expired" }
        if (spanFactory.hasRawText || spanFactory.hasTextMetrics) {
            require(mark.capAbs >= baseAbs) { "Mark capture boundary expired" }
        }
        head = relLong.toInt()
        line = mark.line
        column = mark.col
        lastCapAbs = mark.capAbs
        lastCapLine = mark.capLine
        lastCapCol = mark.capCol
        lastConsumedWasCr = mark.lastWasCr
        current =
            if (head < tail) {
                buf[head]
            } else if (ensure(1) && head < tail) {
                buf[head]
            } else {
                EOB
            }
    }

    private fun buildString(startAbs: Long, endAbs: Long): String {
        val len = (endAbs - startAbs).toInt().coerceAtLeast(0)
        if (len == 0) return ""
        val sb = StringBuilder(len.coerceAtMost(1 shl 20))
        var pos = startAbs
        while (pos < endAbs) {
            val rel = (pos - baseAbs).toInt()
            val chunk = minOf(endAbs - pos, (tail - rel).toLong()).toInt()
            sb.append(buf, rel, chunk)
            pos += chunk
        }
        return sb.toString()
    }

    override fun capture(mark: CharInput.Mark): Span {
        mark as Mark
        val startAbs = mark.abs
        val endAbs = index
        require(startAbs >= baseAbs) { "Mark expired (outside buffer)" }
        val startRel = (startAbs - baseAbs).toInt()
        val endRel = (endAbs - baseAbs).toInt()
        val raw = if (spanFactory.hasRawText) buildString(startAbs, endAbs) else null
        val metrics =
            if (spanFactory.hasTextMetrics) {
                (raw?.let { TextSpanMetrics.of(it) } ?: TextSpanMetrics.of(buf, startRel, endRel))
            } else {
                null
            }
        val range =
            if (spanFactory.hasAbsolutePositions) {
                PosRange(Pos(mark.line, mark.col, startAbs), Pos(line, column, endAbs))
            } else {
                null
            }
        activeMarks.remove(mark) // mark no longer needed
        return spanFactory.make(raw, range, metrics)
    }

    override fun capture(): Span {
        val startAbs = lastCapAbs
        val endAbs = index
        if (spanFactory.hasRawText || spanFactory.hasTextMetrics) {
            require(startAbs >= baseAbs) { "Capture boundary expired (outside buffer)" }
        }
        val raw = if (spanFactory.hasRawText) buildString(startAbs, endAbs) else null
        val metrics =
            if (spanFactory.hasTextMetrics) TextSpanMetrics.of(raw ?: buildString(startAbs, endAbs))
            else null
        val range =
            if (spanFactory.hasAbsolutePositions) {
                PosRange(Pos(lastCapLine, lastCapCol, startAbs), Pos(line, column, endAbs))
            } else {
                null
            }
        val s = spanFactory.make(raw, range, metrics)
        lastCapAbs = endAbs
        lastCapLine = line
        lastCapCol = column
        return s
    }

    /** Return a short diagnostic view around the current cursor. */
    override fun toString(): String {
        val idx = head
        var s = (idx - 1).coerceAtLeast(0)
        while (s > 0 && buf[s - 1] != '\n' && s > idx - 6) s--
        var e = (idx + 1).coerceAtMost(tail)
        while (e < tail && buf[e] != '\n' && e < idx + 6) e++
        val before = String(buf, s, idx - s)
        val cur = if (idx < tail) buf[idx] else '∅'
        val after = if (idx < tail) String(buf, idx + 1, e - (idx + 1)) else ""
        return "$line:$column:{$before[$cur]$after}"
    }
}
