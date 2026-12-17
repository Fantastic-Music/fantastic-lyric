package io.github.kid141252010.lyric

// ECMAScript whitespace and line terminators include BOM but exclude NEL (U+0085).
fun Char.isLyricSpace(): Boolean = when (this) {
    in '\u0009'..'\u000d', ' ', '\u00a0', '\u1680', in '\u2000'..'\u200a',
    '\u2028', '\u2029', '\u202f', '\u205f', '\u3000', '\ufeff' -> true
    else -> false
}

fun String.trimLyricSpace(): String = trim(Char::isLyricSpace)

/** Alignment hint: the first letter is in U+0590..U+06FF. This is not a bidirectional text analysis. */
fun startsWithHebrewOrArabicLetter(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        if (Character.isLetter(point)) return point in 0x0590..0x06ff
        index += Character.charCount(point)
    }
    return false
}
