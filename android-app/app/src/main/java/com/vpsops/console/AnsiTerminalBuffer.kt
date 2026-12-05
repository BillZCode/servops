package com.vpsops.console

import android.graphics.Typeface
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan

/**
 * Lightweight ANSI/VT100 stream renderer for mobile native monospace terminal.
 * Handles SGR colors (16 + bright), bold, CR/LF, backspace, clear screen, and erase-to-EOL.
 */
class AnsiTerminalBuffer(private val maxChars: Int = 24_000) {
    private val sb = SpannableStringBuilder()
    private var lineStart = 0
    private var cursor = 0
    private var fgColor: Int? = null
    private var bold = false
    private val escBuf = StringBuilder()
    private var inEsc = false
    private var inCsi = false
    private var inOsc = false

    private val palette = intArrayOf(
        0xFF191919.toInt(), // black
        0xFFEC4647.toInt(), // red
        0xFF0AAC23.toInt(), // green
        0xFFFBB315.toInt(), // yellow
        0xFF338CED.toInt(), // blue
        0xFFE24D8B.toInt(), // magenta
        0xFF00A888.toInt(), // cyan
        0xFFEFEFEF.toInt(), // white
    )

    private val brightPalette = intArrayOf(
        0xFF666666.toInt(),
        0xFFFF6B6C.toInt(),
        0xFF53C556.toInt(),
        0xFFFFD166.toInt(),
        0xFF6AABF1.toInt(),
        0xFFEE7FAC.toInt(),
        0xFF3FD9BA.toInt(),
        0xFFFFFFFF.toInt(),
    )

    @Synchronized
    fun clear() {
        sb.clear()
        lineStart = 0
        cursor = 0
        fgColor = null
        bold = false
        inEsc = false
        inCsi = false
        inOsc = false
        escBuf.clear()
    }

    @Synchronized
    fun append(text: String) {
        for (ch in text) {
            if (inOsc) {
                if (ch == '\u0007' || ch == '\\') {
                    inOsc = false
                    inEsc = false
                    escBuf.clear()
                }
                continue
            }
            if (inEsc) {
                if (!inCsi) {
                    when (ch) {
                        '[' -> {
                            inCsi = true
                            escBuf.clear()
                        }
                        ']' -> {
                            inOsc = true
                        }
                        else -> {
                            inEsc = false
                        }
                    }
                    continue
                }
                if (ch in '@'..'~') {
                    handleCsi(escBuf.toString(), ch)
                    inEsc = false
                    inCsi = false
                    escBuf.clear()
                } else {
                    escBuf.append(ch)
                    if (escBuf.length > 64) {
                        inEsc = false
                        inCsi = false
                        escBuf.clear()
                    }
                }
                continue
            }

            when (ch) {
                '\u001b' -> {
                    inEsc = true
                    inCsi = false
                }
                '\r' -> cursor = lineStart
                '\n' -> {
                    cursor = sb.length
                    sb.append('\n')
                    cursor = sb.length
                    lineStart = cursor
                }
                '\b', '\u007f' -> {
                    if (cursor > lineStart) {
                        cursor--
                        if (cursor == sb.length - 1) {
                            sb.delete(cursor, sb.length)
                        }
                    }
                }
                '\u0007' -> Unit // ignore bell
                else -> writeChar(ch)
            }
        }
        trimBuffer()
    }

    private fun writeChar(ch: Char) {
        val start = cursor
        if (cursor < sb.length) {
            sb.replace(cursor, cursor + 1, ch.toString())
        } else {
            sb.append(ch)
        }
        cursor++
        val color = fgColor
        if (color != null) {
            sb.setSpan(ForegroundColorSpan(color), start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        if (bold) {
            sb.setSpan(StyleSpan(Typeface.BOLD), start, start + 1, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun handleCsi(params: String, cmd: Char) {
        val clean = params.removePrefix("?")
        when (cmd) {
            'm' -> {
                if (clean.isEmpty()) {
                    fgColor = null
                    bold = false
                    return
                }
                val parts = clean.split(';')
                var i = 0
                while (i < parts.size) {
                    val code = parts[i].toIntOrNull() ?: 0
                    when {
                        code == 0 -> { fgColor = null; bold = false }
                        code == 1 -> bold = true
                        code == 22 -> bold = false
                        code == 39 -> fgColor = null
                        code in 30..37 -> fgColor = palette[code - 30]
                        code in 90..97 -> fgColor = brightPalette[code - 90]
                        code == 38 && i + 2 < parts.size && parts[i + 1] == "5" -> {
                            val idx = parts[i + 2].toIntOrNull() ?: 7
                            fgColor = when {
                                idx in 0..7 -> palette[idx]
                                idx in 8..15 -> brightPalette[idx - 8]
                                else -> fgColor
                            }
                            i += 2
                        }
                    }
                    i++
                }
            }
            'J' -> {
                if (clean == "2" || clean == "3") {
                    sb.clear()
                    lineStart = 0
                    cursor = 0
                }
            }
            'K' -> {
                if (cursor < sb.length) {
                    val nl = sb.indexOf("\n", cursor)
                    val end = if (nl == -1) sb.length else nl
                    if (end > cursor) sb.delete(cursor, end)
                }
            }
            'G' -> {
                val col = (clean.toIntOrNull() ?: 1).coerceAtLeast(1) - 1
                val nl = sb.indexOf("\n", lineStart)
                val lineEnd = if (nl == -1) sb.length else nl
                cursor = minOf(lineEnd, lineStart + col)
            }
        }
    }

    private fun trimBuffer() {
        if (sb.length <= maxChars) return
        val excess = sb.length - maxChars
        val nl = sb.indexOf("\n", excess)
        val cut = if (nl in 1 until sb.length) nl + 1 else excess
        sb.delete(0, cut)
        lineStart = (lineStart - cut).coerceAtLeast(0)
        cursor = (cursor - cut).coerceAtLeast(0)
    }

    @Synchronized
    fun snapshot(): CharSequence = SpannableStringBuilder(sb)
}
