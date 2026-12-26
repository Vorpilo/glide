package io.github.vorpilo.glide

/** A piece of a licence file, ready to be shown. */
sealed interface Passage {
    class Heading(val level: Int, val text: String) : Passage
    class Words(val text: String) : Passage

    /** A row of a table: what it is, its version and licence, and what it is for. */
    class Entry(val name: String, val licence: String, val use: String) : Passage
    class Legal(val text: String) : Passage
}

private const val FENCE = "```"
private val bullet = Regex("""([*-]|\(?\w{1,3}[.)]) .*""")

/** Reads the few kinds of Markdown that THIRD-PARTY-LICENSES.md uses. */
fun readMarkdown(text: String): List<Passage> = buildList {
    val lines = text.lines().iterator()
    var inTable = false
    while (lines.hasNext()) {
        val line = lines.next()
        val isRow = line.startsWith("|")
        when {
            line.startsWith(FENCE) -> {
                val legal = generateSequence { if (lines.hasNext()) lines.next() else null }.takeWhile { it != FENCE }
                addAll(readLegal(legal.joinToString("\n")))
            }
            line.startsWith("#") -> add(Passage.Heading(line.takeWhile { it == '#' }.length, line.trimStart('#').trim()))
            isRow && inTable -> if (!line.startsWith("| ---")) add(entry(line))
            !isRow && line.isNotBlank() -> add(Passage.Words(line))
        }
        inTable = isRow // the first row only names the columns
    }
}

private fun entry(row: String): Passage.Entry {
    val cells = row.trim('|').split('|').map(String::trim)
    val middle = cells.subList(1, cells.size - 1).filter(String::isNotEmpty)
    return Passage.Entry(cells.first(), middle.joinToString(" · "), cells.last())
}

/**
 * Licence texts are broken into lines for wide screens. This joins the lines of a paragraph again, so
 * that they fit a phone. Only spaces and line ends change.
 */
fun readLegal(text: String): List<Passage.Legal> =
    text.split(Regex("""\n\s*\n""")).filter(String::isNotBlank).map { Passage.Legal(joinLines(it)) }

private fun joinLines(paragraph: String): String {
    val lines = paragraph.lines().map(String::trim).filter(String::isNotEmpty)
    return lines.drop(1).foldIndexed(lines.first()) { above, joined, line ->
        val goesOn = lines[above].length >= 50 && !line.startsWith("Copyright") && !bullet.matches(line)
        joined + (if (goesOn) " " else "\n") + line
    }
}
