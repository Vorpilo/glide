package io.github.vorpilo.glide

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val SOURCE = "[Source code](https://github.com/Vorpilo/glide)"

/** The licence of Glide and those of the code written by others. The build puts both files into the app. */
@Composable
fun LicencesScreen(goBack: () -> Unit) {
    BackHandler(onBack = goBack)
    val context = LocalContext.current
    var others by rememberSaveable { mutableStateOf(true) }
    val passages by produceState(emptyList<Passage>(), others) {
        value = withContext(Dispatchers.IO) {
            if (others) readMarkdown(context.read("THIRD-PARTY-LICENSES.md")) else readLegal(context.read("LICENSE"))
        }
    }
    Frame({
        TopBar("Licences", { Text("Glide ${context.version()}", color = Color.White, fontSize = 14.sp) }) {
            HeaderButton("Close", Icons.Cross, goBack)
        }
    }) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(18.dp)) {
            item { About(others) { others = it } }
            items(passages) { PassageText(it) }
        }
    }
}

private fun Context.read(name: String) = assets.open(name).bufferedReader().use { it.readText() }

private fun Context.version() = packageManager.getPackageInfo(packageName, 0).versionName.orEmpty()

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun About(others: Boolean, choose: (Boolean) -> Unit) = Column(
    verticalArrangement = Arrangement.spacedBy(10.dp),
) {
    Text("Copyright (C) 2026 Vorpilo", color = palette.ink, fontWeight = FontWeight.SemiBold)
    Text(
        "This program comes with ABSOLUTELY NO WARRANTY, to the extent permitted by law. This is free software. " +
            "You may redistribute it and/or modify it under the terms of the GNU General Public License, " +
            "version 3 only, as published by the Free Software Foundation.",
        color = palette.ink,
    )
    Linked(SOURCE, palette.ink)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice("Code by others", others) { choose(true) }
        Choice("Licence of Glide", !others) { choose(false) }
    }
}

@Composable
private fun Choice(label: String, chosen: Boolean, choose: () -> Unit) = Button(
    choose,
    Modifier.heightIn(min = 44.dp).semantics { selected = chosen },
    shape = Corner,
    colors = if (chosen) {
        ButtonDefaults.buttonColors(containerColor = Accent, contentColor = AccentInk)
    } else {
        ButtonDefaults.buttonColors(containerColor = keyFill(palette.ink), contentColor = palette.ink)
    },
    border = if (chosen) null else keyLine(palette.ink),
    contentPadding = PaddingValues(horizontal = 14.dp),
) { Text(label, fontWeight = FontWeight.SemiBold) }

@Composable
private fun PassageText(passage: Passage) = when (passage) {
    is Passage.Heading -> Text(
        passage.text,
        Modifier.padding(top = 22.dp).semantics { heading() },
        color = palette.ink,
        fontSize = if (passage.level < 3) 21.sp else 17.sp,
        fontWeight = FontWeight.Bold,
    )
    is Passage.Words -> Linked(passage.text, palette.ink, Modifier.padding(top = 10.dp))
    is Passage.Entry -> Column(Modifier.padding(top = 12.dp)) {
        Linked(passage.name, palette.ink)
        Text(passage.licence, color = palette.ink, fontSize = 14.sp)
        Text(passage.use, color = palette.soft, fontSize = 14.sp)
    }
    is Passage.Legal -> Text(
        passage.text,
        Modifier.padding(top = 10.dp),
        color = palette.soft,
        fontSize = 13.sp,
        lineHeight = 19.sp,
    )
}

private val link = Regex("""\[([^\]]+)]\(([^)]+)\)""")

/** Links to other files of the project have nowhere to go on a phone, so they stay plain words. */
@Composable
private fun Linked(text: String, ink: Color, modifier: Modifier = Modifier) {
    val color = palette.link
    val words = remember(text, color) {
        val look = TextLinkStyles(SpanStyle(color, textDecoration = TextDecoration.Underline))
        buildAnnotatedString {
            var end = 0
            for (match in link.findAll(text)) {
                val (label, address) = match.destructured
                append(text.substring(end, match.range.first))
                if (address.startsWith("https://")) {
                    withLink(LinkAnnotation.Url(address, look)) { append(label) }
                } else {
                    append(label)
                }
                end = match.range.last + 1
            }
            append(text.substring(end))
        }
    }
    Text(words, modifier, color = ink)
}
