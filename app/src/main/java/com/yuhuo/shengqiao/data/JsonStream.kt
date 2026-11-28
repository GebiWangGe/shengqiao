package com.yuhuo.shengqiao.data

import java.io.Closeable
import java.io.Reader

/** Minimal RFC 8259 streaming JSON reader with constant memory footprint. */
internal class JsonStream(private val reader: Reader) : Closeable {
    private val buffer = CharArray(16 * 1024)
    private var pos = 0
    private var limit = 0
    private var eof = false
    private val scratch = StringBuilder(256)

    init {
        // Strip optional UTF-8 BOM if present at the start of a file.
        if (peekChar() == '\uFEFF') pos++
    }

    private fun fill(): Boolean {
        if (eof) return false
        pos = 0
        limit = reader.read(buffer)
        if (limit < 0) {
            limit = 0
            eof = true
            return false
        }
        return true
    }

    private fun peekChar(): Char {
        if (pos >= limit && !fill()) return '\u0000'
        return buffer[pos]
    }

    private fun nextChar(): Char {
        if (pos >= limit && !fill()) throw IllegalArgumentException("JSON 意外结束")
        return buffer[pos++]
    }

    fun peek(): Char {
        while (true) {
            val ch = peekChar()
            if (ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') pos++ else return ch
        }
    }

    private fun expect(expected: Char) {
        val actual = peek()
        if (actual != expected) throw IllegalArgumentException("JSON 语法异常：期望 '$expected'")
        pos++
    }

    fun beginObject() = expect('{')
    fun endObject() = expect('}')
    fun beginArray() = expect('[')
    fun endArray() = expect(']')

    fun hasNextInObject(): Boolean {
        val ch = peek()
        if (ch == '}') return false
        if (ch == ',') { pos++; return peek() != '}' }
        return ch != '\u0000'
    }

    fun hasNextInArray(): Boolean {
        val ch = peek()
        if (ch == ']') return false
        if (ch == ',') { pos++; return peek() != ']' }
        return ch != '\u0000'
    }

    fun nextName(): String {
        val name = readString()
        expect(':')
        return name
    }

    fun nextStringOrEmpty(): String = when (peek()) {
        '"' -> readString()
        'n' -> { consumeLiteral("null"); "" }
        't' -> { consumeLiteral("true"); "true" }
        'f' -> { consumeLiteral("false"); "false" }
        '{', '[' -> { skipValue(); "" }
        else -> readRawScalar()
    }

    fun nextLongOrZero(): Long = when (peek()) {
        'n' -> { consumeLiteral("null"); 0L }
        '"' -> parseLong(readString())
        '{', '[' -> { skipValue(); 0L }
        else -> parseLong(readRawScalar())
    }

    fun nextIntOrZero(): Int = nextLongOrZero().toInt()

    private fun parseLong(raw: String): Long =
        raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong() ?: 0L

    private fun readString(): String {
        expect('"')
        scratch.setLength(0)
        while (true) {
            // Fast scan inside the current buffer chunk until quote or escape.
            val start = pos
            while (pos < limit) {
                val c = buffer[pos]
                if (c == '"' || c == '\\') break
                pos++
            }
            if (pos > start) scratch.append(buffer, start, pos - start)
            if (pos >= limit) {
                if (!fill()) throw IllegalArgumentException("JSON 字符串未闭合")
                continue
            }
            val c = buffer[pos++]
            if (c == '"') return scratch.toString()
            when (val esc = nextChar()) {
                '"', '\\', '/' -> scratch.append(esc)
                'b' -> scratch.append('\b')
                'f' -> scratch.append('\u000C')
                'n' -> scratch.append('\n')
                'r' -> scratch.append('\r')
                't' -> scratch.append('\t')
                'u' -> {
                    var code = 0
                    repeat(4) {
                        val hex = nextChar()
                        val digit = when (hex) {
                            in '0'..'9' -> hex - '0'
                            in 'a'..'f' -> hex - 'a' + 10
                            in 'A'..'F' -> hex - 'A' + 10
                            else -> throw IllegalArgumentException("JSON Unicode 转义无效")
                        }
                        code = (code shl 4) or digit
                    }
                    scratch.append(code.toChar())
                }
                else -> throw IllegalArgumentException("JSON 转义字符无效")
            }
        }
    }

    private fun skipString() {
        expect('"')
        while (true) {
            while (pos < limit) {
                val c = buffer[pos++]
                if (c == '"') return
                if (c == '\\') {
                    val esc = nextChar()
                    if (esc == 'u') repeat(4) { nextChar() }
                }
            }
            if (!fill()) throw IllegalArgumentException("JSON 字符串未闭合")
        }
    }

    private fun consumeLiteral(expected: String) {
        for (c in expected) {
            if (nextChar() != c) throw IllegalArgumentException("JSON 字面量无效")
        }
    }

    private fun readRawScalar(): String {
        scratch.setLength(0)
        while (true) {
            val ch = peekChar()
            if (ch == '\u0000' || ch == ',' || ch == '}' || ch == ']' ||
                ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') break
            scratch.append(ch)
            pos++
        }
        if (scratch.isEmpty()) throw IllegalArgumentException("JSON 值缺失")
        return scratch.toString()
    }

    private fun skipRawScalar() {
        var count = 0
        while (true) {
            val ch = peekChar()
            if (ch == '\u0000' || ch == ',' || ch == '}' || ch == ']' ||
                ch == ' ' || ch == '\n' || ch == '\r' || ch == '\t') break
            pos++
            count++
        }
        if (count == 0) throw IllegalArgumentException("JSON 值缺失")
    }

    fun skipValue() {
        var depth = 0
        val containers = CharArray(64)
        var stack = containers
        fun push(close: Char) {
            if (depth == stack.size) stack = stack.copyOf(stack.size * 2)
            stack[depth++] = close
        }
        while (true) {
            when (val ch = peek()) {
                '{' -> { pos++; push('}') }
                '[' -> { pos++; push(']') }
                '"' -> skipString()
                't' -> consumeLiteral("true")
                'f' -> consumeLiteral("false")
                'n' -> consumeLiteral("null")
                '}', ']' -> {
                    if (depth == 0 || stack[depth - 1] != ch) throw IllegalArgumentException("JSON 括号不匹配")
                    pos++; depth--
                }
                else -> skipRawScalar()
            }
            while (depth > 0) {
                val next = peek()
                if (next == stack[depth - 1]) {
                    pos++; depth--
                } else if (next == ',') {
                    pos++
                    if (stack[depth - 1] == '}') {
                        skipString()
                        expect(':')
                    }
                    break
                } else if (stack[depth - 1] == '}' && next == '"') {
                    skipString()
                    expect(':')
                    break
                } else if (stack[depth - 1] == ']') {
                    break
                } else {
                    throw IllegalArgumentException("JSON 容器分隔符无效")
                }
            }
            if (depth == 0) return
        }
    }

    override fun close() = reader.close()
}
