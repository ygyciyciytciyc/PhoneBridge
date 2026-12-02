package dev.localworkbench.phone

import java.text.Normalizer
import java.util.Locale

val keyLetters = listOf("", "", "ABC", "DEF", "GHI", "JKL", "MNO", "PQRS", "TUV", "WXYZ")

fun dialString(value: String): String = buildString {
    value.forEach { ch ->
        when {
            ch.isDigit() -> append(ch.digitToInt())
            ch == '+' && isEmpty() -> append(ch)
            ch in "*#,;" -> append(ch)
        }
    }
}.take(128)

fun t9(value: String): String = buildString {
    val latin = Normalizer.normalize(value.uppercase(Locale.ROOT), Normalizer.Form.NFKD)
    for (letter in latin) {
        val digit = keyLetters.indexOfFirst { letter in it }
        if (digit >= 0) append(digit)
    }
}
fun matchPerson(name: String, number: String, search: String): Boolean {
    if (search.isBlank() || name.contains(search, true)) return true
    val digits = search.filter(Char::isDigit)
    if (digits.isEmpty() || search.any { it.isLetter() }) return false
    return digits in number.filter(Char::isDigit) || digits in t9(name)
}
fun elapsedLabel(seconds: Long): String {
    val t = seconds.coerceAtLeast(0)
    return if (t >= 3600) "%d:%02d:%02d".format(Locale.ROOT,t/3600,t/60%60,t%60)
    else "%d:%02d".format(Locale.ROOT,t/60,t%60)
}
