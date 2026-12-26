package io.github.vorpilo.glide

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenceTextTest {
    private val others = File("../../THIRD-PARTY-LICENSES.md").readText()

    @Test
    fun readsEveryKindOfPart() {
        val passages = readMarkdown(
            "# Title\n\nSome words.\n\n| Name | Version | Licence | Used for |\n| --- | --- | --- | --- |\n" +
                "| Kotlin | 2.5.0 | Apache-2.0 | The base |\n| libyuv | | BSD | Pictures |\n\n```text\n# Not a title\n```\n",
        )
        val seen = passages.map {
            when (it) {
                is Passage.Heading -> "${it.level} ${it.text}"
                is Passage.Words -> it.text
                is Passage.Entry -> "${it.name}, ${it.licence}, ${it.use}"
                is Passage.Legal -> "legal ${it.text}"
            }
        }
        val expected = listOf(
            "1 Title", "Some words.", "Kotlin, 2.5.0 · Apache-2.0, The base", "libyuv, BSD, Pictures", "legal # Not a title",
        )
        assertEquals(expected, seen)
    }

    @Test
    fun joinsOnlyTheLinesOfOneSentence() {
        val text = "Copyright (c) 2020 Somebody with quite a long name indeed\nCopyright (c) 2021 Somebody else\n\n" +
            "  Permission is hereby granted, free of charge, to any person\n  obtaining a copy."
        val expected = listOf(
            "Copyright (c) 2020 Somebody with quite a long name indeed\nCopyright (c) 2021 Somebody else",
            "Permission is hereby granted, free of charge, to any person obtaining a copy.",
        )
        assertEquals(expected, readLegal(text).map { it.text })
    }

    @Test
    fun losesNoWordOfTheLicences() {
        val gpl = File("../../LICENSE").readText()
        assertEquals(letters(gpl), letters(readLegal(gpl).joinToString("") { it.text }))
        val fenced = Regex("```text\n(.*?)\n```", RegexOption.DOT_MATCHES_ALL).findAll(others).map { it.groupValues[1] }
        val shown = readMarkdown(others).filterIsInstance<Passage.Legal>().joinToString("") { it.text }
        assertEquals(letters(fenced.joinToString("")), letters(shown))
    }

    @Test
    fun listsTheLibrariesOfTheApp() {
        val names = readMarkdown(others).filterIsInstance<Passage.Entry>().map { it.name }
        for (name in listOf("Kotlin standard library", "CameraX", "Bouncy Castle", "ZXing")) {
            assertTrue(name, names.any { it.startsWith("[$name]") })
        }
    }

    private fun letters(text: String) = text.filterNot(Char::isWhitespace)
}
