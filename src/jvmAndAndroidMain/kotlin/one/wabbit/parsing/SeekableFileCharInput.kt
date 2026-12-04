// SPDX-License-Identifier: AGPL-3.0-or-later

package one.wabbit.parsing

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.FileChannel
import java.nio.charset.Charset
import java.nio.charset.CharsetDecoder
import java.util.WeakHashMap

/**
 * [CharInput] backed by a seekable [FileChannel].
 *
 * The input records byte-position checkpoints while decoding so [reset] can reconstruct old marks
 * by seeking backward and decoding forward again. Capturing from a mark still requires the marked
 * text to remain in the current character buffer.
 *
 * @param Span span type produced by captures.
 * @param channel source file channel; closed by [close].
 * @param charset charset used to decode file bytes.
 * @param spanFactory factory used to build captured spans.
 * @param charCapacity maximum number of decoded characters retained in memory.
 * @param byteBufferSize byte-buffer size used while decoding.
 * @param checkpointChars maximum decoded-character distance between checkpoints.
 * @param checkpointBytes maximum byte distance between checkpoints.
 */
class SeekableFileCharInput<out Span>(
    private val channel: FileChannel,
    charset: Charset,
    private val spanFactory: SpanFactory<Span>,
    private val charCapacity: Int = 64 * 1024,
    private val byteBufferSize: Int = 64 * 1024,
    private val checkpointChars: Long = 1_000_000L,
    private val checkpointBytes: Long = 1_000_000L,
) : CharInput<Span>(), AutoCloseable {
    private val initialCharset: Charset = charset
    private val initialFileStartPos: Long = channel.position()
    private val replayCharset: Charset = detectReplayCharset(channel, initialFileStartPos, charset)
    private var decoder: CharsetDecoder = newDecoder(charset)
    private val byteBuf: ByteBuffer
    private val buf: CharArray

    // absolute char window
    private var baseAbs: Long = 0L
    private var head: Int = 0
    private var tail: Int = 0
    private var tailLine: Long = 1L
    private var tailCol: Long = 1L
    private var tailLastWasCr: Boolean = false

    // file position accounting for decoding
    private var fileStartPos: Long = channel.position()
    private var bytesReadTotal: Long = 0
    private var eofBytes: Boolean = false
    private var eofChars: Boolean = false
    private var bufferExhausted: Boolean = false
    private var exhaustedBufferKind: BufferKind = BufferKind.CharBuffer
    private var pendingDecodeError: CursorStatus.DecodeError? = null
    private var lastConsumedWasCr: Boolean = false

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
                eofChars -> CursorStatus.EndOfInput
                exhaustedBufferKind == BufferKind.ByteBuffer ->
                    CursorStatus.BufferExhausted(byteBufferSize, consumedBytePos(), BufferKind.ByteBuffer)
                else -> CursorStatus.BufferExhausted(charCapacity, earliestProtectedAbs(), BufferKind.CharBuffer)
            }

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

    // Weak mark registry to protect compaction
    private val activeMarks: WeakHashMap<Mark, Long> = WeakHashMap()

    private data class Checkpoint(
        val bytePos: Long,
        val charAbs: Long,
        val line: Long,
        val col: Long,
        val lastWasCr: Boolean,
    )

    private val checkpoints = ArrayList<Checkpoint>()
    private var lastCheckpointCharAbs: Long = 0L
    private var lastCheckpointBytePos: Long = 0L

    private var lastCapAbs: Long = 0L
    private var lastCapLine: Long = 1L
    private var lastCapCol: Long = 1L

    init {
        require(charCapacity > 0) { "charCapacity must be positive: $charCapacity" }
        require(byteBufferSize > 0) { "byteBufferSize must be positive: $byteBufferSize" }
        byteBuf = ByteBuffer.allocate(byteBufferSize)
        buf = CharArray(charCapacity)
        byteBuf.limit(0) // empty buffer to begin with
        // first checkpoint at current file pos
        checkpoints.add(Checkpoint(fileStartPos, 0L, line, column, false))
        lastCheckpointCharAbs = 0L
        lastCheckpointBytePos = fileStartPos
        ensure(1)
        current = if (head < tail) buf[head] else EOB
    }

    override fun close() {
        channel.close()
    }

    override fun releaseUnmarkedPrefix() {
        lastCapAbs = index
        lastCapLine = line
        lastCapCol = column
        if (bufferExhausted) {
            compact()
            if (tail < charCapacity) {
                bufferExhausted = false
                ensure(1)
            }
        }
    }

    override fun ensure(n: Int): Boolean {
        if (n <= 0) return true
        while ((tail - head) < n && !eofChars && pendingDecodeError == null) {
            if (tail >= charCapacity) compact()
            val spaceBefore = charCapacity - tail
            if (spaceBefore <= 0) {
                bufferExhausted = true
                exhaustedBufferKind = BufferKind.CharBuffer
                break
            }

            // Refill if the decoder needs more bytes to complete a char
            if (!byteBuf.hasRemaining() && !eofBytes) {
                byteBuf.compact()
                val read = channel.read(byteBuf)
                if (read < 0) eofBytes = true else bytesReadTotal += read.toLong()
                byteBuf.flip()
            }

            val out = CharBuffer.wrap(buf, tail, charCapacity - tail)
            val outStart = out.position()
            val res = decoder.decode(byteBuf, out, eofBytes)
            val produced = out.position() - outStart

            if (produced > 0) {
                bufferExhausted = false
                updateTailLineCol(tail, tail + produced)
                tail += produced
                maybeCheckpoint()
            }

            if (res.isError) {
                val kind =
                    if (res.isUnmappable) DecodeErrorKind.UnmappableCharacter
                    else DecodeErrorKind.MalformedInput
                pendingDecodeError =
                    CursorStatus.DecodeError(
                        kind = kind,
                        byteOffset = consumedBytePos(),
                        malformedLength = res.length(),
                    )
                break
            }

            if (res.isOverflow) {
                if (produced == 0) {
                    val prevTail = tail
                    compact()
                    if (tail >= prevTail) {
                        bufferExhausted = true
                        exhaustedBufferKind = BufferKind.CharBuffer
                        break
                    }
                }
                continue
            }

            if (produced == 0 && res.isUnderflow && !eofBytes) {
                // Not enough bytes to produce a char; read more
                byteBuf.compact()
                if (!byteBuf.hasRemaining()) {
                    // Byte buffer is completely full yet decoder still needs more bytes for a single character!
                    byteBuf.flip()
                    bufferExhausted = true
                    exhaustedBufferKind = BufferKind.ByteBuffer
                    break
                }
                val read = channel.read(byteBuf)
                if (read < 0) eofBytes = true else bytesReadTotal += read.toLong()
                byteBuf.flip()
                continue
            }

            if (eofBytes && !byteBuf.hasRemaining()) {
                val out2 = CharBuffer.wrap(buf, tail, charCapacity - tail)
                val start2 = out2.position()
                val flushRes = decoder.flush(out2)
                val flushed = out2.position() - start2
                if (flushed > 0) {
                    bufferExhausted = false
                    updateTailLineCol(tail, tail + flushed)
                    tail += flushed
                    maybeCheckpoint()
                }
                if (flushRes.isError) {
                    val kind =
                        if (flushRes.isUnmappable) DecodeErrorKind.UnmappableCharacter
                        else DecodeErrorKind.MalformedInput
                    pendingDecodeError =
                        CursorStatus.DecodeError(
                            kind = kind,
                            byteOffset = consumedBytePos(),
                            malformedLength = flushRes.length(),
                        )
                    break
                }
                if (flushRes.isOverflow) {
                    val prevTail = tail
                    compact()
                    if (tail >= prevTail) {
                        bufferExhausted = true
                        exhaustedBufferKind = BufferKind.CharBuffer
                        break
                    }
                    continue
                }
                eofChars = true
            }
        }
        current = if (head < tail) buf[head] else EOB
        return (tail - head) >= n
    }

    private fun consumedBytePos(): Long {
        // Next byte to decode = fileStartPos + bytesReadTotal - byteBuf.remaining()
        return fileStartPos + bytesReadTotal - byteBuf.remaining()
    }

    private fun updateTailLineCol(from: Int, to: Int) {
        for (i in from until to) {
            when (val c = buf[i]) {
                '\r' -> {
                    tailLine += 1
                    tailCol = 1
                    tailLastWasCr = true
                }
                '\n' -> {
                    if (!tailLastWasCr) {
                        tailLine += 1
                        tailCol = 1
                    }
                    tailLastWasCr = false
                }
                else -> {
                    tailCol += 1
                    tailLastWasCr = false
                }
            }
        }
    }

    private fun maybeCheckpoint() {
        val charAbsNow = baseAbs + tail
        val bytePosNow = consumedBytePos()
        if (
            charAbsNow - lastCheckpointCharAbs >= checkpointChars ||
                bytePosNow - lastCheckpointBytePos >= checkpointBytes
        ) {
            checkpoints.add(Checkpoint(bytePosNow, charAbsNow, tailLine, tailCol, tailLastWasCr))
            lastCheckpointCharAbs = charAbsNow
            lastCheckpointBytePos = bytePosNow
        }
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
        val requested = minOf(index.toLong() + 1L, charCapacity.toLong() + 1L).toInt()
        ensure(requested)
        return if (index.toLong() < (tail - head).toLong()) buf[head + index] else EOB
    }

    override fun peekOrNull(index: Int): Char? {
        if (index < 0) return null
        val requested = minOf(index.toLong() + 1L, charCapacity.toLong() + 1L).toInt()
        ensure(requested)
        return if (index.toLong() < (tail - head).toLong()) buf[head + index] else null
    }

    override fun peekStatus(index: Int): CursorStatus {
        if (index < 0) return CursorStatus.EndOfInput
        val requested = minOf(index.toLong() + 1L, charCapacity.toLong() + 1L).toInt()
        ensure(requested)
        return when {
            index.toLong() < (tail - head).toLong() -> CursorStatus.Available
            pendingDecodeError != null -> pendingDecodeError!!
            eofChars -> CursorStatus.EndOfInput
            exhaustedBufferKind == BufferKind.ByteBuffer ->
                CursorStatus.BufferExhausted(byteBufferSize, consumedBytePos(), BufferKind.ByteBuffer)
            else -> CursorStatus.BufferExhausted(charCapacity, earliestProtectedAbs(), BufferKind.CharBuffer)
        }
    }

    override fun peekN(index: Int, len: Int): String? {
        if (index < 0 || len < 0) return null
        val neededLong = index.toLong() + len.toLong()
        if (neededLong > charCapacity.toLong()) return null
        if (!ensure(neededLong.toInt())) return null
        val start = head + index
        val end = start + len
        if (end > tail) return null
        // Prefer multiplatform CharArray -> String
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
        val needsCaptureData = spanFactory.hasRawText || spanFactory.hasTextMetrics
        val captureSpanFits = mark.abs - mark.capAbs < charCapacity.toLong()
        val captureInBuffer = !needsCaptureData || !captureSpanFits || mark.capAbs >= baseAbs
        if (relLong in 0L..tail.toLong() && captureInBuffer) {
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
            return
        }
        // Outside current window (or capture boundary evicted even though [capAbs..abs] fits):
        // rebuild from nearest checkpoint <= minOf(mark.abs, mark.capAbs) when captureSpanFits.
        val checkpointTargetAbs = if (needsCaptureData && captureSpanFits) minOf(mark.abs, mark.capAbs) else mark.abs
        val idx =
            checkpoints
                .binarySearchBy(checkpointTargetAbs) { it.charAbs }
                .let { if (it >= 0) it else (-it - 2).coerceAtLeast(0) }
        val cp = checkpoints[idx]
        // Reset decoder and byte buffer (preserving BOM-detected byte order for checkpoints past start)
        decoder = newDecoder(if (cp.bytePos == initialFileStartPos) initialCharset else replayCharset)
        byteBuf.clear()
        byteBuf.limit(0)
        channel.position(cp.bytePos)
        fileStartPos = cp.bytePos
        bytesReadTotal = 0
        eofBytes = false
        eofChars = false
        bufferExhausted = false
        exhaustedBufferKind = BufferKind.CharBuffer
        pendingDecodeError = null
        lastConsumedWasCr = cp.lastWasCr
        tailLastWasCr = cp.lastWasCr

        // Reset char window and cursor
        baseAbs = cp.charAbs
        head = 0
        tail = 0
        line = cp.line
        column = cp.col
        tailLine = cp.line
        tailCol = cp.col
        // Decode forward incrementally so replay works even across > charCapacity from checkpoint,
        // preserving mark.capAbs whenever [mark.capAbs .. mark.abs] fits in charCapacity.
        var remain = mark.abs - cp.charAbs
        lastCapAbs = cp.charAbs
        while (remain > 0L) {
            if (head >= tail) {
                lastCapAbs = minOf(baseAbs + head, mark.capAbs)
                if (!ensure(1) || head >= tail) {
                    lastCapAbs = baseAbs + head
                    require(ensure(1) && head < tail) {
                        "Cannot reconstruct to requested mark; file truncated or decoder underflow."
                    }
                }
            }
            when (val c = buf[head++]) {
                '\r' -> {
                    line += 1
                    column = 1
                    lastConsumedWasCr = true
                }
                '\n' -> {
                    if (!lastConsumedWasCr) {
                        line += 1
                        column = 1
                    }
                    lastConsumedWasCr = false
                }
                else -> {
                    column += 1
                    lastConsumedWasCr = false
                }
            }
            remain--
        }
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
        // If start outside window, we must reconstruct from disk: for simplicity, forbid capturing
        // expired mark
        require(startAbs >= baseAbs) {
            "Mark expired (outside buffer); for huge captures, use capture() streaming mode or increase capacity/checkpoints."
        }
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
        activeMarks.remove(mark)
        return spanFactory.make(raw, range, metrics)
    }

    override fun capture(): Span {
        val startAbs = lastCapAbs
        val endAbs = index
        if (spanFactory.hasRawText || spanFactory.hasTextMetrics) {
            require(startAbs >= baseAbs) {
                "Capture boundary expired (outside buffer); increase charCapacity or release prefix earlier."
            }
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

    companion object {
        private fun newDecoder(charset: Charset): CharsetDecoder =
            charset
                .newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)

        private fun detectReplayCharset(channel: FileChannel, startPos: Long, charset: Charset): Charset {
            if (charset == java.nio.charset.StandardCharsets.UTF_16) {
                val bom = ByteBuffer.allocate(2)
                var read = 0
                while (bom.hasRemaining()) {
                    val r = channel.read(bom, startPos + read.toLong())
                    if (r <= 0) break
                    read += r
                }
                return if (read == 2 && bom.get(0) == 0xFF.toByte() && bom.get(1) == 0xFE.toByte()) {
                    java.nio.charset.StandardCharsets.UTF_16LE
                } else {
                    java.nio.charset.StandardCharsets.UTF_16BE
                }
            }
            return charset
        }
    }
}
