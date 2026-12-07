// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.intellij.plugin.strings.textres

import com.android.tools.idea.folding.AndroidFoldingSettings
import com.intellij.lang.ASTNode
import com.intellij.lang.folding.FoldingBuilderEx
import com.intellij.lang.folding.FoldingDescriptor
import com.intellij.openapi.editor.Document
import com.intellij.openapi.util.text.StringUtil
import com.intellij.psi.PsiElement
import com.intellij.psi.util.CachedValueProvider
import com.intellij.psi.util.CachedValuesManager
import com.intellij.psi.xml.XmlFile
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid

/**
 * Folds `Strings.save` to `"Save"`, like Android Studio folds `getString(R.string.save)`: the base
 * value quoted and shortened to the same 58 characters, placeholders replaced by the argument that
 * fills them as `{name}`, a plural by its first quantity, and collapsed by default under the same
 * "Android String References" option.
 *
 * Keys are named by the imports, without the Analysis API: folding runs often and on the EDT.
 */
class TextResFoldingBuilder : FoldingBuilderEx() {

    override fun buildFoldRegions(
        root: PsiElement,
        document: Document,
        quick: Boolean,
    ): Array<FoldingDescriptor> {
        if (root !is KtFile || textResTables(root).isEmpty()) return FoldingDescriptor.EMPTY_ARRAY
        val descriptors = mutableListOf<FoldingDescriptor>()
        root.accept(
            object : KtTreeVisitorVoid() {
                override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                    super.visitDotQualifiedExpression(expression)
                    descriptor(expression)?.let(descriptors::add)
                }
            },
        )
        return descriptors.toTypedArray()
    }

    private fun descriptor(expression: KtDotQualifiedExpression): FoldingDescriptor? {
        val selector = expression.selectorExpression
        val call = selector as? KtCallExpression
        val ref = (call?.calleeExpression ?: selector) as? KtNameReferenceExpression ?: return null
        val key = textResKeyReference(ref, resolve = false) ?: return null
        val xml = textResTableXml(expression, key.table.file) ?: return null
        val value = baseValues(xml)[key.isPlural to key.key] ?: return null
        val args = call?.valueArguments.orEmpty().map { it.text }
        // A plural's count picks the quantity; it fills the placeholder only in `x(count)`
        val fillers = if (key.isPlural && args.size > 1) args.drop(1) else args
        val text = StringUtil.shortenTextWithEllipsis(fillIn(value, fillers), 58, 0)
        return FoldingDescriptor(
            expression.node,
            expression.textRange,
            null,
            setOf(xml),
            false,
            "\"$text\"",
            null,
        )
    }

    override fun getPlaceholderText(node: ASTNode): String? = null

    override fun isCollapsedByDefault(node: ASTNode): Boolean =
        AndroidFoldingSettings.getInstance().isCollapseAndroidStrings
}

/**
 * `<string>` values and the `other` item of `<plurals>` (it reads as the general case), by plural
 * flag and key
 */
private fun baseValues(xml: XmlFile): Map<Pair<Boolean, String>, String> =
    CachedValuesManager.getCachedValue(xml) {
        val root = xml.rootTag
        val strings =
            root?.findSubTags("string").orEmpty().mapNotNull { tag ->
                val name = tag.getAttributeValue("name") ?: return@mapNotNull null
                (false to name) to unescape(tag.value.trimmedText)
            }
        val plurals =
            root?.findSubTags("plurals").orEmpty().mapNotNull { tag ->
                val items = tag.findSubTags("item")
                val item =
                    items.firstOrNull { it.getAttributeValue("quantity") == "other" }
                        ?: items.firstOrNull()
                        ?: return@mapNotNull null
                tag.getAttributeValue("name")?.let {
                    (true to it) to unescape(item.value.trimmedText)
                }
            }
        CachedValueProvider.Result.create((strings + plurals).toMap(), xml)
    }

private fun unescape(value: String): String = value.replace("\\'", "'").replace("\\\"", "\"")

private val formatSpec = Regex("""%%|%(?:(\d+)\$)?(?:\.\d+)?([sdif])""")

/** Placeholder N becomes `{argument N}` by `text-keys`' numbering; others stay as written */
private fun fillIn(value: String, args: List<String>): String {
    var next = 0
    return formatSpec.replace(value) { match ->
        if (match.value == "%%") return@replace match.value
        val position = match.groupValues[1].toIntOrNull() ?: ++next
        args.getOrNull(position - 1)?.let { "{$it}" } ?: match.value
    }
}
