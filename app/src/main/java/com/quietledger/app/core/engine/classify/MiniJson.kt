package com.quietledger.app.core.engine.classify

private const val PARSE_FAILED = "categories_v1.json 解析失败"

/** 坏 JSON / 坏 schema 统一异常；消息恒带前缀，日志与单测可直接断言。 */
internal class RuleParseException(msg: String) : IllegalArgumentException(
    if (msg.startsWith(PARSE_FAILED)) msg else "$PARSE_FAILED：$msg"
)

/** 极简 JSON 读取器，只服务 categories_v1.json（对象/数组/字符串/整数）；不引第三方库，也不用 JVM 单测会抛 "Stub!" 的 org.json。 */
internal object MiniJson {
    fun parse(text: String): Any? {
        val r = R(text); val v = r.value(); r.ws()
        if (r.i != text.length) r.fail("位置 ${r.i} 之后存在多余字符")
        return v
    }

    private class R(val s: String) {
        var i = 0
        fun fail(m: String): Nothing = throw RuleParseException(m)
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        private fun cur() = if (i < s.length) s[i] else '\u0000'
        /** 消费分隔符：遇到 `a` 继续循环，遇到 `b` 收口，其余报错。 */
        private fun more(a: Char, b: Char) = when (cur()) {
            a -> { i++; true }
            b -> { i++; false }
            else -> fail("缺少 '$a' 或 '$b'")
        }
        private fun need(c: Char) { if (cur() != c) fail("期望 '$c'"); i++ }
        fun value(): Any? {
            ws()
            return when (val c = cur()) {
                '{' -> map(); '[' -> list(); '"' -> text()
                '-', in '0'..'9' -> int()
                else -> fail("位置 $i 出现非法字符 '$c'")
            }
        }
        private fun map(): Map<String, Any?> {
            i++; val out = LinkedHashMap<String, Any?>(); ws()
            if (cur() == '}') { i++; return out }
            do { ws(); val k = text(); ws(); need(':'); out[k] = value(); ws() } while (more(',', '}'))
            return out
        }
        private fun list(): List<Any?> {
            i++; val out = mutableListOf<Any?>(); ws()
            if (cur() == ']') { i++; return out }
            do { out += value(); ws() } while (more(',', ']'))
            return out
        }
        private fun text(): String {
            need('"'); val sb = StringBuilder()
            while (true) {
                if (i >= s.length) fail("字符串未闭合")
                when (val c = s[i++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (i >= s.length) fail("转义符未完成")
                        val e = s[i++]
                        if (e != 'u') sb.append(if (e == 'n') '\n' else if (e == 't') '\t' else e) else {
                            if (i + 4 > s.length) fail("\\u 转义长度不足")
                            sb.append((s.substring(i, i + 4).toIntOrNull(16) ?: fail("非法 \\u 转义")).toChar()); i += 4
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }
        private fun int(): Int {
            val start = i; if (cur() == '-') i++
            while (cur().isDigit()) i++
            return s.substring(start, i).toIntOrNull() ?: fail("非法整数 '" + s.substring(start, i) + "'")
        }
    }
}
