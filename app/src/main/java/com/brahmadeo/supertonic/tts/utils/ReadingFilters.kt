package com.brahmadeo.supertonic.tts.utils

object ReadingFilters {
    // Keep unmatched delimiters: the other half may belong to a different speech chunk.
    fun withoutBrackets(text: String): String {
        val stack = ArrayList<Char>()
        val out = StringBuilder()
        var from = 0
        for ((i, ch) in text.withIndex()) {
            when (ch) {
                '(', '[', '{' -> {
                    if (stack.isEmpty()) from = i
                    stack.add(ch)
                }
                ')', ']', '}' -> if (stack.lastOrNull() == when (ch) { ')' -> '('; ']' -> '['; else -> '{' }) {
                    stack.removeAt(stack.lastIndex)
                    if (stack.isEmpty()) out.append(' ')
                } else if (stack.isEmpty()) out.append(ch)
                else -> if (stack.isEmpty()) out.append(ch)
            }
        }
        if (stack.isNotEmpty()) out.append(text.substring(from))
        return out.toString()
    }

    private val number = Regex("""^\d+\s+|\s+\d+$""")
    fun pages(pages: List<String>): String {
        fun key(line: String) = line.trim().replace(number, "").trim()
        val headers = pages.map { key(it.trim().substringBefore('\n')) }
        val repeated = headers.groupingBy { it }.eachCount().filter { (line, n) ->
            n >= 3 && line.length in 3..100 && line.any { it.isLetter() }
        }
        return pages.mapIndexed { i, page ->
            val t = page.trim()
            if (headers[i] in repeated && '\n' in t) t.substringAfter('\n') else t
        }.joinToString("\n\n")
    }
}
