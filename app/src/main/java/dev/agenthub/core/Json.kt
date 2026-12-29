package dev.agenthub.core

// Minimal JSON writer + tolerant recursive-descent parser.
// Writer only escapes per JSON spec. Parser ignores unknown fields and
// tolerates trailing commas / single-quoted strings in hand-sent bodies.

object Json {

    fun str(s: String?): String {
        if (s == null) return "null"
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code))
                    else sb.append(c)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    fun obj(vararg pairs: Pair<String, Any?>): String = buildString {
        append("{")
        var first = true
        for ((k, v) in pairs) {
            if (!first) append(",")
            first = false
            append(str(k)).append(":")
            when (v) {
                null -> append("null")
                is String -> append(str(v))
                is Number, is Boolean -> append(v.toString())
                else -> append(str(v.toString()))
            }
        }
        append("}")
    }

    fun arr(items: List<String>): String = items.joinToString(",", "[", "]")

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        // Trailing junk is tolerated: agents often append a newline or comment.
        return v
    }

    @Suppress("UNCHECKED_CAST")
    fun asObj(v: Any?): Map<String, Any?>? = v as? Map<String, Any?>

    fun asList(v: Any?): List<Any?>? = v as? List<Any?>

    fun asStr(v: Any?): String? = (v as? String) ?: (v?.toString())

    fun asInt(v: Any?, def: Int = 0): Int = when (v) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: def
        else -> def
    }

    fun asLong(v: Any?, def: Long = 0): Long = when (v) {
        is Number -> v.toLong()
        is String -> v.toLongOrNull() ?: def
        else -> def
    }

    fun asFloat(v: Any?, def: Float = 0f): Float = when (v) {
        is Number -> v.toFloat()
        is String -> v.toFloatOrNull() ?: def
        else -> def
    }

    fun asBool(v: Any?, def: Boolean = false): Boolean = when (v) {
        is Boolean -> v
        is String -> v.equals("true", true)
        else -> def
    }

    private class Parser(private val s: String) {
        private var i = 0

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            if (i >= s.length) return null
            return when (s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"', '\'' -> string()
                't', 'T' -> { expect("true"); true }
                'f', 'F' -> { expect("false"); false }
                'n', 'N' -> { expect("null"); null }
                else -> numberOrBare()
            }
        }

        private fun expect(w: String) {
            if (s.regionMatches(i, w, 0, w.length, true)) i += w.length else i++
        }

        private fun obj(): Map<String, Any?> {
            val m = LinkedHashMap<String, Any?>()
            i++ // {
            ws()
            if (peek('}')) { i++; return m }
            while (i < s.length) {
                ws()
                if (peek('}')) { i++; break }
                if (peek(',')) { i++; continue }
                val key = string()
                ws()
                if (peek(':')) i++
                ws()
                m[key] = value()
                ws()
                if (peek(',')) i++
                if (peek('}')) { i++; break }
            }
            return m
        }

        private fun arr(): List<Any?> {
            val l = ArrayList<Any?>()
            i++ // [
            ws()
            if (peek(']')) { i++; return l }
            while (i < s.length) {
                ws()
                if (peek(']')) { i++; break }
                if (peek(',')) { i++; continue }
                l.add(value())
                ws()
                if (peek(',')) i++
                if (peek(']')) { i++; break }
            }
            return l
        }

        private fun peek(c: Char): Boolean = i < s.length && s[i] == c

        private fun string(): String {
            if (i >= s.length) return ""
            val quote = s[i]
            if (quote != '"' && quote != '\'') return bareWord()
            i++
            val sb = StringBuilder()
            while (i < s.length) {
                val c = s[i++]
                when {
                    c == quote -> return sb.toString()
                    c == '\\' && i < s.length -> {
                        val e = s[i++]
                        when (e) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            '/' -> sb.append('/')
                            '\\' -> sb.append('\\')
                            '\'' -> sb.append('\'')
                            '"' -> sb.append('"')
                            'u' -> {
                                if (i + 4 <= s.length) {
                                    val hex = s.substring(i, i + 4)
                                    sb.append(hex.toIntOrNull(16)?.toChar() ?: '?')
                                    i += 4
                                }
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
            return sb.toString()
        }

        private fun bareWord(): String {
            val start = i
            while (i < s.length && !s[i].isWhitespace() && s[i] != ',' && s[i] != '}' && s[i] != ']') i++
            return s.substring(start, i)
        }

        private fun numberOrBare(): Any? {
            val start = i
            while (i < s.length && !s[i].isWhitespace() && s[i] != ',' && s[i] != '}' && s[i] != ']') i++
            val tok = s.substring(start, i)
            if (tok.isEmpty()) return null
            tok.toLongOrNull()?.let { return it }
            tok.toDoubleOrNull()?.let { return it }
            return tok
        }
    }
}
