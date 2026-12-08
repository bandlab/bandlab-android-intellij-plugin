// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.intellij.plugin.strings.textres

import com.intellij.lang.documentation.DocumentationMarkup.CONTENT_END
import com.intellij.lang.documentation.DocumentationMarkup.CONTENT_START
import com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_END
import com.intellij.lang.documentation.DocumentationMarkup.DEFINITION_START
import com.intellij.lang.documentation.DocumentationMarkup.GRAYED_END
import com.intellij.lang.documentation.DocumentationMarkup.GRAYED_START
import com.intellij.lang.documentation.DocumentationMarkup.SECTIONS_END
import com.intellij.lang.documentation.DocumentationMarkup.SECTIONS_START
import com.intellij.lang.documentation.DocumentationMarkup.SECTION_END
import com.intellij.lang.documentation.DocumentationMarkup.SECTION_HEADER_START
import com.intellij.lang.documentation.DocumentationMarkup.SECTION_SEPARATOR
import com.intellij.lang.xml.XMLLanguage
import com.intellij.model.Pointer
import com.intellij.openapi.editor.richcopy.HtmlSyntaxInfoUtil
import com.intellij.openapi.project.guessProjectDir
import com.intellij.openapi.util.text.StringUtil
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.platform.backend.documentation.DocumentationResult
import com.intellij.platform.backend.documentation.DocumentationTarget
import com.intellij.platform.backend.documentation.DocumentationTargetProvider
import com.intellij.platform.backend.documentation.PsiDocumentationTargetProvider
import com.intellij.platform.backend.presentation.TargetPresentation
import com.intellij.pom.Navigatable
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.SmartPointerManager
import com.intellij.psi.xml.XmlFile
import com.intellij.psi.xml.XmlTag
import org.jetbrains.kotlin.psi.KtFile

/** Quick documentation (F1) on `Strings.save`: the table's entry in every locale */
class TextResKeyDocumentationTargetProvider : DocumentationTargetProvider {

    override fun documentationTargets(file: PsiFile, offset: Int): List<DocumentationTarget> {
        if (file !is KtFile) return emptyList()
        val key = textResKeyAt(file, offset) ?: return emptyList()
        val tag = textResKeyTag(file, key) ?: return emptyList()
        return listOf(TextResDocumentationTarget(tag, key.table))
    }
}

/**
 * The same documentation for the strings.xml entry go to declaration opens, which is what the
 * Cmd+hover hint on `Strings.save` describes.
 */
class TextResEntryDocumentationTargetProvider : PsiDocumentationTargetProvider {

    override fun documentationTarget(
        element: PsiElement,
        originalElement: PsiElement?,
    ): DocumentationTarget? {
        val tag = element as? XmlTag ?: return null
        if (tag.name != "string" && tag.name != "plurals") return null
        val path = tag.containingFile?.virtualFile?.toNioPath() ?: return null
        val table = textResTableOf(tag.project, path) ?: return null
        return TextResDocumentationTarget(tag, table)
    }
}

internal class TextResDocumentationTarget(
    private val tag: XmlTag,
    private val table: TextResTable,
) : DocumentationTarget {

    private val isPlural = tag.name == "plurals"
    private val key = tag.getAttributeValue("name").orEmpty()
    private val member = "${if (isPlural) table.pluralsObject else table.stringsObject}.$key"

    override fun createPointer(): Pointer<out DocumentationTarget> {
        val table = table
        return Pointer.delegatingPointer(SmartPointerManager.createPointer(tag)) {
            TextResDocumentationTarget(it, table)
        }
    }

    override fun computePresentation(): TargetPresentation =
        TargetPresentation.builder(member).locationText(tag.containingFile.name).presentation()

    override val navigatable: Navigatable?
        get() = tag as? Navigatable

    /** The base entry as highlighted XML */
    override fun computeDocumentationHint(): String {
        val document = PsiDocumentManager.getInstance(tag.project).getDocument(tag.containingFile)
        val indent = document?.let {
            val start = tag.textOffset
            val lineStart = it.getLineStartOffset(it.getLineNumber(start))
            it.charsSequence.subSequence(lineStart, start).takeWhile(Char::isWhitespace)
        }
        val xml = StringUtil.shortenTextWithEllipsis("${indent ?: ""}${tag.text}", HINT_LIMIT, 0)
        return buildString {
            append(DEFINITION_START)
            HtmlSyntaxInfoUtil.appendHighlightedByLexerAndEncodedAsHtmlCodeSnippet(
                this,
                tag.project,
                XMLLanguage.INSTANCE,
                xml,
                true,
                1f,
            )
            append(DEFINITION_END)
        }
    }

    override fun computeDocumentation(): DocumentationResult =
        DocumentationResult.documentation(documentationHtml())

    /** Base value first, then one row per `values-*` translation of the same file */
    fun documentationHtml(): String = buildString {
        append(DEFINITION_START)
        append(escape("${table.packageName}.")).append("<b>").append(escape(member)).append("</b>")
        append(DEFINITION_END)
        append(CONTENT_START).append("<table>")
        for ((locale, entry) in localizedEntries()) {
            append("<tr><td valign='top'>").append(GRAYED_START).append(escape(locale))
            append(GRAYED_END).append("</td><td valign='top'>")
            if (isPlural) {
                for ((quantity, value) in pluralForms(entry)) {
                    append(GRAYED_START).append(escape(quantity)).append(':').append(GRAYED_END)
                    append(' ').append(escape(value)).append("<br>")
                }
            } else {
                append(escape(entry.value.text))
            }
            append("</td></tr>")
        }
        append("</table>").append(CONTENT_END)
        append(SECTIONS_START)
        if (isPlural) appendCallForms()
        val file = tag.containingFile.virtualFile
        val projectDir = tag.project.guessProjectDir()
        val path =
            file?.let { projectDir?.let { dir -> VfsUtilCore.getRelativePath(it, dir) } }
                ?: file?.path
        append(SECTION_HEADER_START).append("File:").append(SECTION_SEPARATOR)
        append(escape(path.orEmpty())).append(SECTION_END)
        append(SECTIONS_END)
    }

    /**
     * How `Plurals.x(...)` maps to the entry, by the compiler plugin's rules: `count` picks the
     * quantity; `x(count)` exists for at most one placeholder, which then shows the count;
     * `x(count, args...)` exists when there are placeholders, argument N filling placeholder N.
     * Parameter names follow `text-keys`, which isn't on this plugin's classpath.
     */
    private fun StringBuilder.appendCallForms() {
        val placeholders = placeholdersByArgument(pluralForms(tag).values) ?: return
        append(SECTION_HEADER_START).append("Call forms:").append(SECTION_SEPARATOR)
        if (placeholders.size <= 1) {
            append("<code>").append(escape(member)).append("(count: Int)</code>: ")
            append("count picks the quantity")
            placeholders[1]?.let { append(" and is shown as ").append(codes(it)) }
            append("<br>")
        }
        if (placeholders.isNotEmpty()) {
            val isNumber = placeholders.mapValues { (_, texts) -> texts.first().last() in "di" }
            // text-keys' argNames: a plural's single text argument is `formattedCount`
            val formattedCount = isNumber == mapOf(1 to false)
            val names = isNumber.mapValues { (position, _) ->
                if (formattedCount) "formattedCount" else "arg$position"
            }
            val args =
                isNumber.entries.joinToString(", ") { (position, number) ->
                    "${names.getValue(position)}: ${if (number) "Int" else "TextRes"}"
                }
            append("<code>").append(escape(member)).append("(count: Int, ").append(args)
            append(")</code>: count picks the quantity")
            for ((position, texts) in placeholders) {
                append("; <code>").append(names.getValue(position)).append("</code> is shown as ")
                append(codes(texts))
            }
            if (formattedCount) append(", e.g. a count formatted like \"1.2K\"")
        }
        append(SECTION_END)
    }

    private fun localizedEntries(): List<Pair<String, XmlTag>> {
        val baseFile = tag.containingFile.virtualFile ?: return listOf("default" to tag)
        val resDir = baseFile.parent?.parent ?: return listOf("default" to tag)
        val psiManager = PsiManager.getInstance(tag.project)
        val translations =
            resDir.children
                .filter { it.isDirectory && it.name.startsWith("values-") }
                .sortedBy { it.name }
                .mapNotNull { dir ->
                    val xml = dir.findChild(baseFile.name)?.let(psiManager::findFile) as? XmlFile
                    val entry =
                        xml?.rootTag?.findSubTags(tag.name)?.firstOrNull {
                            it.getAttributeValue("name") == key
                        }
                    entry?.let { dir.name.removePrefix("values-") to it }
                }
        return listOf("default" to tag) + translations
    }

    private fun pluralForms(entry: XmlTag): Map<String, String> =
        entry.findSubTags("item").associate {
            it.getAttributeValue("quantity").orEmpty() to it.value.text
        }

    private fun codes(texts: Collection<String>): String =
        texts.joinToString(" / ") { "<code>${escape(it)}</code>" }

    private fun escape(text: String): String = StringUtil.escapeXmlEntities(text)
}

/** Same as bandlab-localizer's `text-keys`, which isn't on this plugin's classpath */
private val placeholder = Regex("""%(?:(\d+)\$)?(?:\.\d+)?([sdif])""")

/**
 * The placeholders each format argument fills across [forms], by `text-keys`' rules: `%1$s`
 * placeholders by their position, otherwise in order of appearance; `%%` is a literal percent. Null
 * when a form mixes both, which the compiler plugin rejects.
 */
internal fun placeholdersByArgument(forms: Collection<String>): Map<Int, Set<String>>? {
    val byPosition = sortedMapOf<Int, MutableSet<String>>()
    for (form in forms) {
        val matches = placeholder.findAll(form.replace("%%", "")).toList()
        val positions = matches.mapNotNull { it.groupValues[1].toIntOrNull() }
        if (positions.isNotEmpty() && positions.size != matches.size) return null
        matches.forEachIndexed { i, match ->
            val position = match.groupValues[1].toIntOrNull() ?: (i + 1)
            byPosition.getOrPut(position, ::linkedSetOf) += match.value
        }
    }
    return byPosition
}

private const val HINT_LIMIT = 600
