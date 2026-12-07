package io.pushee.core

/**
 * The small JSON codec the SDK needs for its own requests, responses and stored queue, so the core
 * has no dependencies. Objects decode to `Map<String, Any?>` (insertion order kept), arrays to
 * `List<Any?>`, integers to `Long`, other numbers to `Double`.
 */
public object Json {
    public class JsonException(message: String) : Exception(message)

    /** Encodes maps, iterables, arrays, strings, numbers, booleans and null. Non-finite numbers throw. */
    public fun encode(value: Any?): String = StringBuilder().also { write(it, value) }.toString()

    /** Two-space indented, like JavaScript's `JSON.stringify(value, null, 2)` (fixture files). */
    public fun encodePretty(value: Any?): String = StringBuilder().also { writePretty(it, value, "") }.toString()

    /** Parses one JSON value; trailing content is an error. */
    public fun parse(text: String): Any? {
        val parser = Parser(text)
        val value = parser.value()
        parser.skipWhitespace()
        if (!parser.atEnd()) throw JsonException("Trailing content at ${parser.position}")
        return value
    }

    /** [parse] that answers `null` instead of throwing (empty or invalid bodies). */
    public fun parseOrNull(text: String?): Any? =
        if (text.isNullOrBlank()) null else try {
            parse(text)
        } catch (e: JsonException) {
            null
        }

    private fun write(out: StringBuilder, value: Any?) {
        when (value) {
            null -> out.append("null")
            is String -> writeString(out, value)
            is Boolean -> out.append(value)
            is Int, is Long, is Short, is Byte -> out.append(value)
            is Double -> writeDouble(out, value)
            is Float -> writeDouble(out, value.toDouble())
            is Number -> writeDouble(out, value.toDouble())
            is Map<*, *> -> {
                out.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) out.append(',')
                    first = false
                    writeString(out, k.toString())
                    out.append(':')
                    write(out, v)
                }
                out.append('}')
            }
            is Iterable<*> -> {
                out.append('[')
                var first = true
                for (v in value) {
                    if (!first) out.append(',')
                    first = false
                    write(out, v)
                }
                out.append(']')
            }
            is Array<*> -> write(out, value.asList())
            else -> throw IllegalArgumentException("Cannot encode ${value::class.java.simpleName} as JSON")
        }
    }

    private fun writePretty(out: StringBuilder, value: Any?, indent: String) {
        val inner = "$indent  "
        when (value) {
            is Map<*, *> -> {
                if (value.isEmpty()) {
                    out.append("{}")
                    return
                }
                out.append("{\n")
                value.entries.forEachIndexed { i, (k, v) ->
                    out.append(inner)
                    writeString(out, k.toString())
                    out.append(": ")
                    writePretty(out, v, inner)
                    out.append(if (i < value.size - 1) ",\n" else "\n")
                }
                out.append(indent).append('}')
            }
            is Iterable<*> -> {
                val list = value.toList()
                if (list.isEmpty()) {
                    out.append("[]")
                    return
                }
                out.append("[\n")
                list.forEachIndexed { i, v ->
                    out.append(inner)
                    writePretty(out, v, inner)
                    out.append(if (i < list.size - 1) ",\n" else "\n")
                }
                out.append(indent).append(']')
            }
            else -> write(out, value)
        }
    }

    private fun writeDouble(out: StringBuilder, value: Double) {
        require(value.isFinite()) { "JSON numbers must be finite" }
        if (value == Math.rint(value) && kotlin.math.abs(value) < 1e15) {
            out.append(value.toLong())
        } else {
            out.append(value.toString())
        }
    }

    private fun writeString(out: StringBuilder, value: String) {
        out.append('"')
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else -> if (c < ' ' || c == ' ' || c == ' ') {
                    out.append("\\u").append(String.format("%04x", c.code))
                } else {
                    out.append(c)
                }
            }
        }
        out.append('"')
    }

    private class Parser(private val s: String) {
        var position = 0
            private set

        fun atEnd() = position >= s.length

        fun skipWhitespace() {
            while (position < s.length && s[position] in " \t\r\n") position++
        }

        fun value(): Any? {
            skipWhitespace()
            if (atEnd()) throw JsonException("Unexpected end of input")
            return when (val c = s[position]) {
                '{' -> obj()
                '[' -> array()
                '"' -> string()
                't' -> literal("true", true)
                'f' -> literal("false", false)
                'n' -> literal("null", null)
                else -> if (c == '-' || c in '0'..'9') number() else throw JsonException("Unexpected '$c' at $position")
            }
        }

        private fun literal(word: String, result: Any?): Any? {
            if (!s.startsWith(word, position)) throw JsonException("Invalid literal at $position")
            position += word.length
            return result
        }

        private fun obj(): Map<String, Any?> {
            position++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                position++
                return map
            }
            while (true) {
                skipWhitespace()
                if (peek() != '"') throw JsonException("Expected a key at $position")
                val key = string()
                skipWhitespace()
                expect(':')
                map[key] = value()
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    '}' -> return map
                    else -> throw JsonException("Expected , or } at ${position - 1}")
                }
            }
        }

        private fun array(): List<Any?> {
            position++ // [
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                position++
                return list
            }
            while (true) {
                list.add(value())
                skipWhitespace()
                when (next()) {
                    ',' -> continue
                    ']' -> return list
                    else -> throw JsonException("Expected , or ] at ${position - 1}")
                }
            }
        }

        private fun string(): String {
            position++ // opening quote
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw JsonException("Unterminated string")
                val c = s[position++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (atEnd()) throw JsonException("Unterminated escape")
                        when (val e = s[position++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (position + 4 > s.length) throw JsonException("Invalid unicode escape")
                                val hex = s.substring(position, position + 4)
                                out.append(hex.toIntOrNull(16)?.toChar() ?: throw JsonException("Invalid unicode escape"))
                                position += 4
                            }
                            else -> throw JsonException("Invalid escape \\$e")
                        }
                    }
                    c < ' ' -> throw JsonException("Control character in string")
                    else -> out.append(c)
                }
            }
        }

        private fun number(): Any {
            val start = position
            if (peek() == '-') position++
            while (position < s.length && (s[position].isDigit() || s[position] in ".eE+-")) position++
            val text = s.substring(start, position)
            val integral = text.none { it == '.' || it == 'e' || it == 'E' }
            if (integral) text.toLongOrNull()?.let { return it }
            return text.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw JsonException("Invalid number '$text'")
        }

        private fun peek(): Char? = if (atEnd()) null else s[position]

        private fun next(): Char? = if (atEnd()) null else s[position++]

        private fun expect(c: Char) {
            if (next() != c) throw JsonException("Expected '$c' at ${position - 1}")
        }
    }
}
