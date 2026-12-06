package com.ikeyai.keyboard.update

/**
 * GitHub release notes (Markdown) -> readable plain text for a TextView.
 *
 * Headings and bold-only lines become their own paragraph, list items become "• " bullets,
 * emphasis / code / link syntax is removed (the text stays), soft-wrapped lines are joined like
 * Markdown renders them, and nothing from the body is ever interpreted beyond that.
 */
object ReleaseNotes {

    private enum class Kind { BLANK, HEADING, ITEM, TEXT, CODE }

    private val FENCE = Regex("^(```|~~~).*")
    private val HR = Regex("^([-*_])(\\s*\\1){2,}$")
    private val HEADING = Regex("^#{1,6}\\s+(.*?)\\s*#*$")
    private val BULLET = Regex("^[-*+]\\s+(.*)$")
    private val NUMBERED = Regex("^(\\d{1,3})[.)]\\s+(.*)$")
    private val TASK = Regex("^\\[[ xX]]\\s+")
    private val BOLD_LINE = Regex("^(\\*\\*|__)(.+)\\1:?$")

    private val CODE_SPAN = Regex("(`+)(.+?)\\1")
    private val IMAGE = Regex("!\\[([^\\]]*)]\\([^)]*\\)")
    private val LINK = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val REF_LINK = Regex("\\[([^\\]]+)]\\[[^\\]]*]")
    private val AUTOLINK = Regex("<((?:https?://|mailto:)[^>\\s]+)>")
    private val HTML_TAG = Regex("</?[A-Za-z][^>]*>")
    private val BOLD = Regex("(\\*\\*|__)(?=\\S)(.+?)(?<=\\S)\\1")
    private val STRIKE = Regex("~~(?=\\S)(.+?)(?<=\\S)~~")
    private val ITALIC_STAR = Regex("(?<![\\w*])\\*(?=\\S)(.+?)(?<=\\S)\\*(?![\\w*])")
    private val ITALIC_UNDERSCORE = Regex("(?<![\\w_])_(?=\\S)(.+?)(?<=\\S)_(?![\\w_])")
    private val ESCAPE = Regex("\\\\([\\\\`*_{}\\[\\]()#+\\-.!>~|])")
    private val SPACES = Regex("[ \\t]{2,}")

    /**
     * Drops a leading title line that only repeats the version shown in the card's own title
     * (e.g. "iKey AI 2.8.0" from a "## iKey AI 2.8.0" heading), plus the blank lines after it.
     */
    fun withoutVersionTitle(text: String, version: String): String {
        val v = version.trim().removePrefix("v").removePrefix("V")
        if (v.isEmpty()) return text
        val lines = text.lines()
        val first = lines.firstOrNull()?.trim().orEmpty()
        if (first.length > 60 || !first.contains(v) || first.startsWith("•")) return text
        return lines.drop(1).dropWhile { it.isBlank() }.joinToString("\n")
    }

    fun toPlainText(markdown: String, maxChars: Int = Int.MAX_VALUE): String {
        val out = ArrayList<String>()
        var last = Kind.BLANK
        var inFence = false

        fun paragraphBreak() {
            if (out.isNotEmpty() && out.last().isNotEmpty()) out += ""
        }

        val lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        for (raw in lines) {
            val line = raw.trimEnd()
            var trimmed = line.trimStart()
            if (FENCE.matches(trimmed)) {
                inFence = !inFence
                if (inFence) paragraphBreak()
                last = if (inFence) Kind.CODE else Kind.BLANK
                continue
            }
            if (inFence) {
                out += line
                continue
            }
            // Block quotes: drop the markers, keep the text.
            while (trimmed.startsWith(">")) trimmed = trimmed.substring(1).trimStart()
            if (trimmed.isEmpty()) {
                paragraphBreak()
                last = Kind.BLANK
                continue
            }
            if (HR.matches(trimmed)) {
                paragraphBreak()
                last = Kind.BLANK
                continue
            }
            val indent = (line.length - line.trimStart().length).coerceAtMost(8)
            val nest = "  ".repeat(indent / 2)

            val heading = HEADING.matchEntire(trimmed)
            if (heading != null) {
                paragraphBreak()
                out += inline(heading.groupValues[1])
                last = Kind.HEADING
                continue
            }
            val bullet = BULLET.matchEntire(trimmed)
            if (bullet != null) {
                out += nest + "• " + inline(bullet.groupValues[1].replace(TASK, ""))
                last = Kind.ITEM
                continue
            }
            val numbered = NUMBERED.matchEntire(trimmed)
            if (numbered != null) {
                out += nest + numbered.groupValues[1] + ". " + inline(numbered.groupValues[2])
                last = Kind.ITEM
                continue
            }
            val boldLine = BOLD_LINE.matchEntire(trimmed)
            if (boldLine != null && last != Kind.TEXT && last != Kind.ITEM) {
                paragraphBreak()
                out += inline(trimmed)
                last = Kind.HEADING
                continue
            }
            val text = inline(trimmed)
            if ((last == Kind.TEXT || last == Kind.ITEM) && out.isNotEmpty()) {
                // Soft line break inside a paragraph / list item: Markdown joins it with a space.
                out[out.size - 1] = out.last() + " " + text
            } else {
                out += text
            }
            last = Kind.TEXT
        }

        val text = out.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim('\n', ' ')
        if (text.length <= maxChars) return text
        val cut = text.take(maxChars)
        val space = cut.lastIndexOfAny(charArrayOf(' ', '\n'))
        return (if (space > maxChars * 3 / 4) cut.substring(0, space) else cut).trimEnd() + "…"
    }

    /** Inline syntax: code spans keep their content verbatim, everything else loses its markers. */
    private fun inline(s: String): String {
        val sb = StringBuilder()
        var pos = 0
        for (m in CODE_SPAN.findAll(s)) {
            sb.append(emphasis(s.substring(pos, m.range.first)))
            sb.append(m.groupValues[2].trim())
            pos = m.range.last + 1
        }
        sb.append(emphasis(s.substring(pos)))
        return sb.toString().replace(SPACES, " ").trim()
    }

    private fun emphasis(s: String): String {
        if (s.isEmpty()) return s
        var t = s
        t = IMAGE.replace(t) { it.groupValues[1] }
        t = LINK.replace(t) { it.groupValues[1] }
        t = REF_LINK.replace(t) { it.groupValues[1] }
        t = AUTOLINK.replace(t) { it.groupValues[1] }
        t = HTML_TAG.replace(t, "")
        t = BOLD.replace(t) { it.groupValues[2] }
        t = STRIKE.replace(t) { it.groupValues[1] }
        t = ITALIC_STAR.replace(t) { it.groupValues[1] }
        t = ITALIC_UNDERSCORE.replace(t) { it.groupValues[1] }
        t = ESCAPE.replace(t) { it.groupValues[1] }
        return t.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&")
    }
}
