package com.openai.alarmcompanion.reconcile

internal sealed interface ProtocolJsonValue
internal data class ProtocolJsonObject(val fields: Map<String, ProtocolJsonValue>) : ProtocolJsonValue
internal data class ProtocolJsonArray(val values: List<ProtocolJsonValue>) : ProtocolJsonValue
internal data class ProtocolJsonString(val value: String) : ProtocolJsonValue
internal data class ProtocolJsonNumber(val raw: String) : ProtocolJsonValue
internal data class ProtocolJsonBoolean(val value: Boolean) : ProtocolJsonValue
internal data object ProtocolJsonNull : ProtocolJsonValue

internal class ProtocolJsonException(message: String) : IllegalArgumentException(message)

internal object StrictProtocolJson {
    fun parse(text: String): ProtocolJsonValue = Parser(text).parse()

    fun stringify(value: ProtocolJsonValue): String = when (value) {
        is ProtocolJsonObject -> value.fields.entries.joinToString(prefix = "{", postfix = "}") {
            quote(it.key) + ":" + stringify(it.value)
        }
        is ProtocolJsonArray -> value.values.joinToString(prefix = "[", postfix = "]") { stringify(it) }
        is ProtocolJsonString -> quote(value.value)
        is ProtocolJsonNumber -> value.raw
        is ProtocolJsonBoolean -> if (value.value) "true" else "false"
        ProtocolJsonNull -> "null"
    }

    private fun quote(value: String): String = buildString {
        append('"')
        value.forEach { ch ->
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
        append('"')
    }

    private class Parser(private val text: String) {
        private var index = 0

        fun parse(): ProtocolJsonValue {
            skipWhitespace()
            val result = parseValue()
            skipWhitespace()
            if (index != text.length) fail("Trailing content")
            return result
        }

        private fun parseValue(): ProtocolJsonValue {
            if (index >= text.length) fail("Unexpected end of JSON")
            return when (val ch = text[index]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> ProtocolJsonString(parseString())
                't' -> { expectLiteral("true"); ProtocolJsonBoolean(true) }
                'f' -> { expectLiteral("false"); ProtocolJsonBoolean(false) }
                'n' -> { expectLiteral("null"); ProtocolJsonNull }
                '-', in '0'..'9' -> ProtocolJsonNumber(parseNumber())
                else -> fail("Unexpected character '$ch'")
            }
        }

        private fun parseObject(): ProtocolJsonObject {
            expect('{')
            skipWhitespace()
            if (consume('}')) return ProtocolJsonObject(emptyMap())
            val fields = linkedMapOf<String, ProtocolJsonValue>()
            while (true) {
                skipWhitespace()
                if (peek() != '"') fail("Object key must be a string")
                val key = parseString()
                if (fields.containsKey(key)) fail("Duplicate object key '$key'")
                skipWhitespace()
                expect(':')
                skipWhitespace()
                fields[key] = parseValue()
                skipWhitespace()
                if (consume('}')) break
                expect(',')
            }
            return ProtocolJsonObject(fields)
        }

        private fun parseArray(): ProtocolJsonArray {
            expect('[')
            skipWhitespace()
            if (consume(']')) return ProtocolJsonArray(emptyList())
            val values = mutableListOf<ProtocolJsonValue>()
            while (true) {
                values += parseValue()
                skipWhitespace()
                if (consume(']')) break
                expect(',')
                skipWhitespace()
            }
            return ProtocolJsonArray(values)
        }

        private fun parseString(): String {
            expect('"')
            val out = StringBuilder()
            while (index < text.length) {
                val ch = text[index++]
                when (ch) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (index >= text.length) fail("Incomplete escape")
                        when (val escaped = text[index++]) {
                            '"', '\\', '/' -> out.append(escaped)
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (index + 4 > text.length) fail("Incomplete unicode escape")
                                val code = text.substring(index, index + 4).toIntOrNull(16)
                                    ?: fail("Invalid unicode escape")
                                out.append(code.toChar())
                                index += 4
                            }
                            else -> fail("Invalid escape '$escaped'")
                        }
                    }
                    else -> {
                        if (ch.code < 0x20) fail("Control character in string")
                        out.append(ch)
                    }
                }
            }
            fail("Unterminated string")
        }

        private fun parseNumber(): String {
            val start = index
            if (consume('-')) Unit
            if (consume('0')) {
                if (peek() in '0'..'9') fail("Leading zero in number")
            } else requireDigits()
            if (consume('.')) requireDigits()
            val p = peek()
            if (p == 'e' || p == 'E') {
                index++
                val sign = peek()
                if (sign == '+' || sign == '-') index++
                requireDigits()
            }
            return text.substring(start, index)
        }

        private fun requireDigits() {
            val start = index
            while (peek() in '0'..'9') index++
            if (index == start) fail("Expected digit")
        }

        private fun expectLiteral(value: String) {
            if (!text.startsWith(value, index)) fail("Expected '$value'")
            index += value.length
        }

        private fun expect(ch: Char) { if (!consume(ch)) fail("Expected '$ch'") }
        private fun consume(ch: Char): Boolean = if (peek() == ch) { index++; true } else false
        private fun peek(): Char? = if (index < text.length) text[index] else null
        private fun skipWhitespace() { while (peek() == ' ' || peek() == '\n' || peek() == '\r' || peek() == '\t') index++ }
        private fun fail(message: String): Nothing = throw ProtocolJsonException("$message at offset $index")
    }
}

internal fun ProtocolJsonObject.requireOnly(allowed: Set<String>) {
    val unknown = fields.keys - allowed
    if (unknown.isNotEmpty()) throw ProtocolJsonException("Unknown field(s): ${unknown.sorted().joinToString()}")
}

internal fun ProtocolJsonObject.requireString(name: String): String = when (val value = fields[name]) {
    is ProtocolJsonString -> value.value
    null -> throw ProtocolJsonException("Missing field: $name")
    else -> throw ProtocolJsonException("$name must be a string")
}

internal fun ProtocolJsonObject.requireLong(name: String): Long = when (val value = fields[name]) {
    is ProtocolJsonNumber -> value.raw.toLongOrNull() ?: throw ProtocolJsonException("$name must be an integer")
    null -> throw ProtocolJsonException("Missing field: $name")
    else -> throw ProtocolJsonException("$name must be an integer")
}

internal fun ProtocolJsonObject.requireBoolean(name: String): Boolean = when (val value = fields[name]) {
    is ProtocolJsonBoolean -> value.value
    null -> throw ProtocolJsonException("Missing field: $name")
    else -> throw ProtocolJsonException("$name must be a boolean")
}

internal fun ProtocolJsonObject.requireObject(name: String): ProtocolJsonObject = when (val value = fields[name]) {
    is ProtocolJsonObject -> value
    null -> throw ProtocolJsonException("Missing field: $name")
    else -> throw ProtocolJsonException("$name must be an object")
}

internal fun ProtocolJsonObject.requireArray(name: String): ProtocolJsonArray = when (val value = fields[name]) {
    is ProtocolJsonArray -> value
    null -> throw ProtocolJsonException("Missing field: $name")
    else -> throw ProtocolJsonException("$name must be an array")
}

internal fun ProtocolJsonObject.optionalString(name: String): String? = when (val value = fields[name]) {
    is ProtocolJsonString -> value.value
    ProtocolJsonNull, null -> null
    else -> throw ProtocolJsonException("$name must be a string or null")
}
