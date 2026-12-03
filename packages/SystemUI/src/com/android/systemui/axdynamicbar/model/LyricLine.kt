package com.android.systemui.axdynamicbar.model

data class LyricWord(val beginMs: Long, val endMs: Long, val text: String)

/** One line; [words] cover [text] in order when the source times each word. */
data class LyricLine(
    val timeMs: Long,
    val text: String,
    val words: List<LyricWord> = emptyList(),
    val translation: String? = null,
)
