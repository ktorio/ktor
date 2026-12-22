/*
 * Copyright 2014-2026 JetBrains s.r.o and contributors. Use of this source code is governed by the Apache 2.0 license.
 */

package io.ktor.server.netty.http1

import io.ktor.http.*
import io.ktor.server.netty.*
import io.ktor.utils.io.*
import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.socket.SocketChannel
import io.netty.util.ByteProcessor
import io.netty.util.ReferenceCountUtil
import java.util.concurrent.TimeUnit

/**
 * Validates HTTP/1.1 request framing on the raw byte stream, before it reaches Netty's HTTP codec.
 *
 * Netty's decoder is lenient about several framing details that RFC 9112 requires a server to reject, and
 * leniency there is a request smuggling vector when a proxy and the server disagree on where a request ends:
 * obsolete line folding (§5.1), unsupported `Transfer-Encoding` values (§6.1), and malformed chunk sizes,
 * chunk extensions and chunk terminators (§7.1, §7.1.1).
 *
 * It also rejects chunked bodies whose framing costs far more to decode than the data they carry: many tiny chunks,
 * or chunk lines padded with extensions. Such a connection stops being read, so the flood is never decoded.
 *
 * The handler passes bytes through untouched. On a violation it drops the offending data, answers `400` and
 * closes the connection. Validation stops after a request that switches protocols (`Upgrade`, `CONNECT`), and,
 * when [isHttp2PrefaceAllowed] is set, after the HTTP/2 connection preface (RFC 9113 §3.4).
 */
internal class NettyHttp1FramingValidator(
    private val isHttp2PrefaceAllowed: Boolean = false
) : ChannelDuplexHandler() {
    private enum class State(val isChunkLine: Boolean = false) {
        HEAD_START,
        REQUEST_METHOD,
        REQUEST_REST,
        HEADER_START,
        HEADER_NAME,
        HEADER_VALUE_START,
        HEADER_VALUE,
        CONTENT_LENGTH_BODY,
        CHUNK_SIZE(isChunkLine = true),
        CHUNK_SIZE_LF,
        EXT_NAME_START(isChunkLine = true),
        EXT_NAME(isChunkLine = true),
        EXT_VALUE_START(isChunkLine = true),
        EXT_VALUE_TOKEN(isChunkLine = true),
        EXT_QUOTED(isChunkLine = true),
        EXT_QUOTED_ESCAPE(isChunkLine = true),
        EXT_AFTER_QUOTED(isChunkLine = true),
        CHUNK_DATA,
        CHUNK_DATA_CR,
        CHUNK_DATA_LF,
        TRAILERS,
        PASS_THROUGH,
        REJECTED
    }

    private var state = State.HEAD_START

    // head parsing
    private var lineLength = 0
    private var pendingCr = false
    private var methodMatch = 0
    private var isConnect = false
    private var nameLength = 0
    private var nameCandidates = 0
    private var valueHeader = 0
    private var contentLength = -1L
    private var invalidContentLength = false
    private var hasUpgrade = false
    private var clDigits = 0
    private var clTrailing = false
    private var clInvalid = false
    private var clValue = 0L
    private var hasTransferEncoding = false
    private var transferEncodingInvalid = false
    private var chunkedCount = 0
    private var lastCodingChunked = false
    private var transferEncodingValue: StringBuilder? = null

    private val knownCodings: Array<String> = KnownTransferEncodings

    // body parsing
    private var remaining = 0L
    private var chunkSize = 0L
    private var chunkSizeDigits = 0
    private var chunkLineLength = 0
    private var requestChunkCount = 0
    private var requestChunkBytes = 0L
    private var chunkOverheadBytes = 0L
    private var isChunkFloodDetected = false
    private var isReadSuspended = false
    private var rejectedBytes = 0L
    private var prefaceIndex = if (isHttp2PrefaceAllowed) 0 else PREFACE_MISMATCH

    // trailer parsing
    private var trailerLineLength = 0
    private var trailerAfterCr = false

    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
        when {
            msg !is ByteBuf || state == State.PASS_THROUGH -> ctx.fireChannelRead(msg)

            state == State.REJECTED -> {
                // keep draining so that closing the socket does not reset the connection and lose the 400
                rejectedBytes += msg.readableBytes()
                ReferenceCountUtil.release(msg)
                when {
                    rejectedBytes > MAX_REJECTED_DRAIN_BYTES -> ctx.close()
                    !isReadSuspended -> ctx.read()
                }
            }

            validate(msg) -> ctx.fireChannelRead(msg)

            else -> {
                state = State.REJECTED
                ReferenceCountUtil.release(msg)
                if (isChunkFloodDetected) {
                    isReadSuspended = true
                    ctx.channel().config().isAutoRead = false
                }
                // This handler sits before the HTTP codec, so the response has to be written as raw bytes.
                val response = ctx.alloc().buffer(BAD_REQUEST_RESPONSE.size).writeBytes(BAD_REQUEST_RESPONSE)
                // Half-close and let the client read the response before the connection is closed. Closing right away
                // with unread request bytes would make the OS reset the connection and drop the response.
                val channel = ctx.channel()
                ctx.writeAndFlush(response).addListener {
                    (channel as? SocketChannel)?.shutdownOutput()
                }
                ctx.executor().schedule({ ctx.close() }, REJECT_CLOSE_DELAY_SECONDS, TimeUnit.SECONDS)
                if (!isReadSuspended) ctx.read()
            }
        }
    }

    override fun read(ctx: ChannelHandlerContext) {
        if (isReadSuspended) return
        ctx.read()
    }

    /** Returns `false` if the bytes in [buf] violate the framing rules. Does not change the reader index. */
    private fun validate(buf: ByteBuf): Boolean {
        var index = buf.readerIndex()
        val end = buf.writerIndex()
        while (index < end) {
            if (state == State.PASS_THROUGH) return true
            if (state == State.CONTENT_LENGTH_BODY || state == State.CHUNK_DATA) {
                val skipped = minOf(remaining, (end - index).toLong())
                remaining -= skipped
                index += skipped.toInt()
                if (remaining == 0L) {
                    state = if (state == State.CHUNK_DATA) State.CHUNK_DATA_CR else State.HEAD_START
                }
                continue
            }
            val skipProcessor = headSkipProcessor()
            if (skipProcessor != null) {
                val stopIndex = buf.forEachByte(index, end - index, skipProcessor)
                val skipEnd = if (stopIndex < 0) end else stopIndex
                lineLength += skipEnd - index
                if (lineLength > MAX_HEAD_LINE_LENGTH) return false
                index = skipEnd
                if (index == end) break
            }
            val b = buf.getByte(index++).toInt() and 0xFF
            if (prefaceIndex != PREFACE_MISMATCH && matchesPreface(b)) {
                state = State.PASS_THROUGH
                return true
            }
            if (state.isChunkLine) chunkLineLength++
            if (!consume(b)) return false
        }
        return true
    }

    /**
     * Returns a processor that skips head bytes whose content does not matter for framing, or `null` if every byte
     * of the current state has to be inspected.
     */
    private fun headSkipProcessor(): ByteProcessor? {
        if (pendingCr || prefaceIndex != PREFACE_MISMATCH) return null
        return when (state) {
            State.REQUEST_REST -> ByteProcessor.FIND_CRLF
            State.HEADER_VALUE -> if (valueHeader == 0) ByteProcessor.FIND_CRLF else null
            State.HEADER_NAME -> if (nameCandidates == 0) FIND_COLON_OR_CRLF else null
            else -> null
        }
    }

    private fun matchesPreface(b: Int): Boolean {
        if (HTTP2_PREFACE[prefaceIndex].toInt() != b) {
            prefaceIndex = PREFACE_MISMATCH
            return false
        }
        prefaceIndex++
        return prefaceIndex == HTTP2_PREFACE.size
    }

    private fun isChunkFlood(): Boolean {
        requestChunkCount++
        requestChunkBytes += chunkSize
        val overhead = chunkOverheadBytes + chunkLineLength + CRLF_LENGTH - CHUNK_OVERHEAD_ALLOWANCE - 2 * chunkSize
        chunkOverheadBytes = maxOf(0L, overhead)
        chunkLineLength = 0

        val minimumBytes = requestChunkCount.toLong() * MIN_AVERAGE_CHUNK_BYTES
        val isTinyChunkFlood = requestChunkCount > TINY_CHUNK_ALLOWANCE && requestChunkBytes < minimumBytes
        isChunkFloodDetected = isTinyChunkFlood || chunkOverheadBytes > MAX_CHUNK_OVERHEAD_BYTES
        return isChunkFloodDetected
    }

    private fun consume(b: Int): Boolean = when (state) {
        State.HEAD_START, State.REQUEST_METHOD, State.REQUEST_REST, State.HEADER_START,
        State.HEADER_NAME, State.HEADER_VALUE_START, State.HEADER_VALUE -> consumeHead(b)

        State.CHUNK_SIZE -> when (b) {
            in ZERO..NINE -> addChunkSizeDigit(b - ZERO)
            in LOWER_A..LOWER_F -> addChunkSizeDigit(b - LOWER_A + 10)
            in UPPER_A..UPPER_F -> addChunkSizeDigit(b - UPPER_A + 10)
            SEMICOLON -> chunkSizeDigits > 0 && next(State.EXT_NAME_START)
            CR -> chunkSizeDigits > 0 && next(State.CHUNK_SIZE_LF)
            else -> false
        }

        State.CHUNK_SIZE_LF -> b == LF && run {
            if (chunkSize == 0L) {
                trailerLineLength = 0
                trailerAfterCr = false
                state = State.TRAILERS
            } else {
                if (isChunkFlood()) return false
                remaining = chunkSize
                state = State.CHUNK_DATA
            }
            true
        }

        State.EXT_NAME_START -> b.isTokenChar() && next(State.EXT_NAME)

        State.EXT_NAME -> when (b) {
            EQUALS -> next(State.EXT_VALUE_START)
            SEMICOLON -> next(State.EXT_NAME_START)
            CR -> next(State.CHUNK_SIZE_LF)
            else -> b.isTokenChar()
        }

        State.EXT_VALUE_START -> when {
            b == QUOTE -> next(State.EXT_QUOTED)
            b.isTokenChar() -> next(State.EXT_VALUE_TOKEN)
            else -> false
        }

        State.EXT_VALUE_TOKEN -> when (b) {
            SEMICOLON -> next(State.EXT_NAME_START)
            CR -> next(State.CHUNK_SIZE_LF)
            else -> b.isTokenChar()
        }

        State.EXT_QUOTED -> when (b) {
            BACKSLASH -> next(State.EXT_QUOTED_ESCAPE)
            QUOTE -> next(State.EXT_AFTER_QUOTED)
            else -> b.isQuotedTextChar()
        }

        State.EXT_QUOTED_ESCAPE -> b.isQuotedTextChar() && next(State.EXT_QUOTED)

        State.EXT_AFTER_QUOTED -> when (b) {
            SEMICOLON -> next(State.EXT_NAME_START)
            CR -> next(State.CHUNK_SIZE_LF)
            else -> false
        }

        State.CHUNK_DATA_CR -> b == CR && next(State.CHUNK_DATA_LF)

        State.CHUNK_DATA_LF -> b == LF && run {
            chunkSize = 0
            chunkSizeDigits = 0
            chunkLineLength = 0
            state = State.CHUNK_SIZE
            true
        }

        State.TRAILERS -> consumeTrailer(b)

        State.CONTENT_LENGTH_BODY, State.CHUNK_DATA, State.PASS_THROUGH, State.REJECTED -> true
    }

    private fun next(newState: State): Boolean {
        state = newState
        return true
    }

    private fun addChunkSizeDigit(digit: Int): Boolean {
        chunkSize = chunkSize * 16 + digit
        return ++chunkSizeDigits <= MAX_CHUNK_SIZE_DIGITS
    }

    /**
     * Parses the request line and headers byte by byte without buffering lines, so nothing is allocated
     * unless the request carries a `Transfer-Encoding` header.
     */
    private fun consumeHead(b: Int): Boolean {
        if (pendingCr && b != LF) return false // bare CR
        if (b == LF) {
            pendingCr = false
            return endLine()
        }
        if (++lineLength > MAX_HEAD_LINE_LENGTH) return false
        if (b == CR) {
            pendingCr = true
            return true
        }

        when (state) {
            State.HEAD_START -> {
                state = State.REQUEST_METHOD
                methodMatch = 0
                return consumeMethod(b)
            }

            State.REQUEST_METHOD -> return consumeMethod(b)

            State.REQUEST_REST -> return true

            State.HEADER_START -> {
                if (b == SPACE || b == TAB) return false // obs-fold
                state = State.HEADER_NAME
                nameLength = 0
                nameCandidates = CONTENT_LENGTH_BIT or TRANSFER_ENCODING_BIT or UPGRADE_BIT
                return consumeHeaderName(b)
            }

            State.HEADER_NAME -> return consumeHeaderName(b)

            State.HEADER_VALUE_START -> {
                if (b == SPACE || b == TAB) return true
                state = State.HEADER_VALUE
            }

            else -> {}
        }
        return consumeHeaderValue(b)
    }

    private fun consumeMethod(b: Int): Boolean {
        if (b == SPACE) {
            isConnect = methodMatch == CONNECT.length
            state = State.REQUEST_REST
        } else if (methodMatch in 0 until CONNECT.length && (b or CASE_BIT) == CONNECT[methodMatch].code) {
            methodMatch++
        } else {
            methodMatch = -1
        }
        return true
    }

    private fun consumeHeaderName(b: Int): Boolean {
        if (b == COLON) {
            val header = nameCandidates.takeIf { matchesFullName(it, nameLength) } ?: 0
            if (header == 0) return true // not interesting, or empty name that Netty reports itself
            nameCandidates = 0
            valueHeader = header
            state = State.HEADER_VALUE_START
            when (header) {
                CONTENT_LENGTH_BIT -> {
                    clDigits = 0
                    clValue = 0
                    clTrailing = false
                    clInvalid = false
                }

                TRANSFER_ENCODING_BIT -> transferEncodingValue?.setLength(0)

                else -> hasUpgrade = true
            }
            return true
        }
        if (nameCandidates != 0) {
            val lower = if (b in UPPER_A..UPPER_Z) b or CASE_BIT else b
            var candidates = nameCandidates
            val index = nameLength
            if (index >= CONTENT_LENGTH.length || lower != CONTENT_LENGTH[index].code) {
                candidates = candidates and CONTENT_LENGTH_BIT.inv()
            }
            if (index >= TRANSFER_ENCODING.length || lower != TRANSFER_ENCODING[index].code) {
                candidates = candidates and TRANSFER_ENCODING_BIT.inv()
            }
            if (index >= UPGRADE.length || lower != UPGRADE[index].code) {
                candidates = candidates and UPGRADE_BIT.inv()
            }
            nameCandidates = candidates
            nameLength = index + 1
        }
        return true
    }

    /** A candidate is only a real match if the whole header name was consumed, not just a prefix of it. */
    private fun matchesFullName(candidate: Int, length: Int): Boolean = when (candidate) {
        CONTENT_LENGTH_BIT -> length == CONTENT_LENGTH.length
        TRANSFER_ENCODING_BIT -> length == TRANSFER_ENCODING.length
        UPGRADE_BIT -> length == UPGRADE.length
        else -> false
    }

    private fun consumeHeaderValue(b: Int): Boolean {
        when (valueHeader) {
            CONTENT_LENGTH_BIT -> when (b) {
                in ZERO..NINE -> {
                    val digit = b - ZERO
                    if (clTrailing || clValue > (Long.MAX_VALUE - digit) / 10) clInvalid = true
                    clValue = clValue * 10 + digit
                    clDigits++
                }

                SPACE, TAB -> clTrailing = true

                else -> clInvalid = true
            }

            TRANSFER_ENCODING_BIT -> (transferEncodingValue ?: StringBuilder().also { transferEncodingValue = it })
                .append(b.toChar())
        }
        return true
    }

    private fun endLine(): Boolean {
        lineLength = 0
        when (state) {
            State.HEAD_START -> {}

            State.REQUEST_METHOD -> {
                isConnect = methodMatch == CONNECT.length
                state = State.HEADER_START
            }

            State.REQUEST_REST, State.HEADER_NAME -> state = State.HEADER_START

            State.HEADER_START -> return endOfHead()

            else -> {
                finishHeaderValue()
                state = State.HEADER_START
            }
        }
        return true
    }

    private fun finishHeaderValue() {
        when (valueHeader) {
            CONTENT_LENGTH_BIT -> {
                if (clDigits == 0 || clInvalid) invalidContentLength = true else contentLength = clValue
            }

            TRANSFER_ENCODING_BIT -> {
                hasTransferEncoding = true
                transferEncodingValue?.let { checkTransferCodings(it) } ?: run { transferEncodingInvalid = true }
            }
        }
        valueHeader = 0
    }

    /**
     * Validates the comma-separated transfer codings in [value] against [KnownTransferEncodings]
     * without allocating: tokens are compared in place.
     */
    private fun checkTransferCodings(value: CharSequence) {
        var start = 0
        while (start <= value.length) {
            var end = value.indexOf(',', start).let { if (it < 0) value.length else it }
            val next = end + 1
            val semicolon = value.indexOf(';', start)
            if (semicolon in start until end) end = semicolon
            while (start < end && (value[start] == ' ' || value[start] == '\t')) start++
            while (end > start && (value[end - 1] == ' ' || value[end - 1] == '\t')) end--

            val coding = knownCodings.firstOrNull { it.length == end - start && value.matches(start, it) }
            if (coding == null) transferEncodingInvalid = true
            lastCodingChunked = coding == "chunked"
            if (lastCodingChunked) chunkedCount++
            start = next
        }
    }

    private fun CharSequence.matches(start: Int, coding: String): Boolean {
        for (i in coding.indices) {
            if (this[start + i].lowercaseChar() != coding[i]) return false
        }
        return true
    }

    private fun endOfHead(): Boolean {
        val upgrade = hasUpgrade || isConnect
        val chunked = hasTransferEncoding
        val supported = !chunked || (!transferEncodingInvalid && lastCodingChunked && chunkedCount == 1)
        val length = contentLength
        val invalidLength = invalidContentLength

        isConnect = false
        contentLength = -1
        invalidContentLength = false
        hasUpgrade = false
        hasTransferEncoding = false
        transferEncodingInvalid = false
        chunkedCount = 0
        lastCodingChunked = false

        if (upgrade) {
            state = State.PASS_THROUGH
            return true
        }
        if (!supported || invalidLength) return false

        when {
            chunked -> {
                chunkSize = 0
                chunkSizeDigits = 0
                chunkLineLength = 0
                requestChunkCount = 0
                requestChunkBytes = 0
                chunkOverheadBytes = 0
                state = State.CHUNK_SIZE
            }

            length > 0 -> {
                remaining = length
                state = State.CONTENT_LENGTH_BODY
            }

            else -> state = State.HEAD_START
        }
        return true
    }

    private fun consumeTrailer(b: Int): Boolean {
        when {
            b == CR -> {
                if (trailerAfterCr) return false
                trailerAfterCr = true
            }

            b == LF -> {
                if (!trailerAfterCr) return false
                trailerAfterCr = false
                if (trailerLineLength == 0) {
                    state = State.HEAD_START
                } else {
                    trailerLineLength = 0
                }
            }

            trailerAfterCr -> return false

            else -> {
                if (trailerLineLength == 0 && (b == SPACE || b == TAB)) return false
                trailerLineLength++
            }
        }
        return true
    }

    private fun Int.isTokenChar() = this < TOKEN_CHARS.size && TOKEN_CHARS[this]

    private fun Int.isQuotedTextChar() = this == TAB || (this >= SPACE && this != DEL)

    private companion object {
        const val MAX_HEAD_LINE_LENGTH = 64 * 1024
        const val MAX_CHUNK_SIZE_DIGITS = 15
        const val REJECT_CLOSE_DELAY_SECONDS = 1L
        const val MAX_REJECTED_DRAIN_BYTES = 64 * 1024L
        const val TINY_CHUNK_ALLOWANCE = 1024
        const val MIN_AVERAGE_CHUNK_BYTES = 16L
        const val CRLF_LENGTH = 2
        const val CHUNK_OVERHEAD_ALLOWANCE = 16
        const val MAX_CHUNK_OVERHEAD_BYTES = 16 * 1024L
        const val PREFACE_MISMATCH = -1
        val HTTP2_PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".toByteArray(Charsets.US_ASCII)
        val FIND_COLON_OR_CRLF = ByteProcessor { it != COLON_BYTE && it != CR_BYTE && it != LF_BYTE }
        val BAD_REQUEST_RESPONSE =
            "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)
        const val CONTENT_LENGTH = "content-length"
        const val TRANSFER_ENCODING = "transfer-encoding"
        const val UPGRADE = "upgrade"
        const val CONNECT = "connect"
        const val CONTENT_LENGTH_BIT = 1
        const val TRANSFER_ENCODING_BIT = 2
        const val UPGRADE_BIT = 4
        const val CASE_BIT = 0x20
        const val ZERO = '0'.code
        const val NINE = '9'.code
        const val LOWER_A = 'a'.code
        const val LOWER_F = 'f'.code
        const val UPPER_A = 'A'.code
        const val UPPER_F = 'F'.code
        const val UPPER_Z = 'Z'.code
        const val COLON = ':'.code
        const val COLON_BYTE = ':'.code.toByte()
        const val CR_BYTE = '\r'.code.toByte()
        const val LF_BYTE = '\n'.code.toByte()
        const val CR = '\r'.code
        const val LF = '\n'.code
        const val SPACE = ' '.code
        const val TAB = '\t'.code
        const val DEL = 0x7F
        const val SEMICOLON = ';'.code
        const val EQUALS = '='.code
        const val QUOTE = '"'.code
        const val BACKSLASH = '\\'.code

        // RFC 9110 §5.6.2 tchar
        val TOKEN_CHARS = BooleanArray(128).also { chars ->
            for (c in 0 until 128) {
                val ch = c.toChar()
                chars[c] = ch.isLetterOrDigit() || ch in "!#$%&'*+-.^_`|~"
            }
        }
    }
}
