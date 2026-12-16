package io.github.kid141252010.lyric

// Match ECMAScript whitespace, including BOM and excluding NEL and U+0085-like controls.
fun Char.isLyricSpace(): Boolean = when (this) {
    in '\u0009'..'\u000d', ' ', '\u00a0', '\u1680', in '\u2000'..'\u200a',
    '\u2028', '\u2029', '\u202f', '\u205f', '\u3000', '\ufeff' -> true
    else -> false
}

fun String.trimLyricSpace(): String = trim(Char::isLyricSpace)

fun startsRtl(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        val point = text.codePointAt(index)
        if (Character.isLetter(point)) return point in 0x0590..0x06ff
        index += Character.charCount(point)
    }
    return false
}
