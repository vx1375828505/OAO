package com.ai.assistance.quro.ui.chat

// [T-android-auto-grouping-injection] Strip the characters that would let
// user-authored text escape its slot in the prompt's group list, then bound
// the length.
//
// The list is rendered as `"name" — desc; "name2" — desc2`, so a quote,
// bracket or semicolon inside a value can terminate the list early and the
// remainder reads as instruction. Newlines do the same at the line level.
// Collapses whitespace so a name padded with tabs/newlines can't blow the
// budget either.
//
// Deliberately NOT escaping instead of stripping: the sanitized name has to
// survive a round trip (the model echoes it back and we match it against
// the real folder name), and an escape sequence would come back escaped.
// Stripping keeps the value matchable — findFolderByName's trim +
// case-fold absorbs the difference for every realistic group name.
internal object ChatPromptSafety {
    fun promptSafe(raw: String, max: Int): String =
        raw.replace(Regex("[\"'\\[\\]{};\\\\]"), " ")
            // Unicode quote lookalikes: a model reads curly and CJK
            // brackets as quoting just as readily as ASCII, so leaving
            // them in re-opens the break-out the ASCII strip closes.
            .replace(Regex("[\\u2018\\u2019\\u201C\\u201D\\u300C\\u300D\\u300E\\u300F]"), " ")
            // Format/bidi controls (RLO, LRO, ZWJ...) — invisible in code
            // review, and they can reorder how the rendered line reads.
            .replace(Regex("\\p{Cf}"), "")
            // WHITESPACE: Kotlin Regex is java.util.regex WITHOUT
            // UNICODE_CHARACTER_CLASS, so plain \\s is only
            // [ \\t\\n\\x0B\\f\\r] — U+2028 LINE SEPARATOR, U+2029
            // PARAGRAPH SEPARATOR and U+0085 NEL slip through as REAL line
            // breaks, which is exactly the multi-line break-out this
            // sanitizer exists to stop. \\p{Z} additionally covers NBSP
            // (U+00A0) and the ideographic space, neither of which
            // Kotlin's trim() removes either.
            .replace(Regex("[\\s\\p{Z}\\u0085\\u2028\\u2029]+"), " ")
            .trim()
            .take(max)
            // Trim AGAIN after the cut: take() can leave a trailing space,
            // and the round-trip matcher compares trimmed values.
            .trim()
}
