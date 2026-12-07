// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.intellij.plugin.strings.textres

import com.android.resources.ResourceType
import com.android.tools.idea.res.psi.ResourceReferencePsiElement
import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.find.findUsages.FindUsagesOptions
import com.intellij.find.findUsages.PsiElement2UsageTargetAdapter
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.application.QueryExecutorBase
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.roots.GeneratedSourcesFilter
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiReference
import com.intellij.psi.PsiReferenceBase
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.search.PsiSearchHelper
import com.intellij.psi.search.SearchScope
import com.intellij.psi.search.UsageSearchContext
import com.intellij.psi.search.searches.ReferencesSearch
import com.intellij.psi.xml.XmlTag
import com.intellij.usageView.UsageInfo
import com.intellij.usages.UsageTarget
import com.intellij.usages.UsageTargetProvider
import com.intellij.util.Processor
import java.nio.file.Path
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNameReferenceExpression

/**
 * Find usages on `Strings.save` searches its strings.xml entry. The compiler plugin's members have
 * no declaration and K2 resolves the reference to the package, which is what Find Usages would
 * search otherwise.
 */
class TextResUsageTargetProvider : UsageTargetProvider {

    override fun getTargets(editor: Editor, file: PsiFile): Array<UsageTarget>? {
        if (file !is KtFile) return null
        val key = textResKeyAt(file, editor.caretModel.offset) ?: return null
        val tag = textResKeyTag(file, key) ?: return null
        return arrayOf(PsiElement2UsageTargetAdapter(tag, true))
    }
}

/** The `Strings.<key>` / `Plurals.<key>` references of a strings.xml entry, for ReferencesSearch */
class TextResKeyReferencesSearcher :
    QueryExecutorBase<PsiReference, ReferencesSearch.SearchParameters>(true) {

    override fun processQuery(
        parameters: ReferencesSearch.SearchParameters,
        consumer: Processor<in PsiReference>,
    ) {
        processTextResKeyUsages(parameters.elementToSearch, parameters.effectiveSearchScope) {
            consumer.process(it)
        }
    }
}

/**
 * Find usages on Android Studio's resource element (`@string/save`) lists `Strings.save` too and
 * leaves out generated sources such as the `R.string` binding. Studio's own handler narrows the
 * search to modules that depend on the module owning strings.xml, and table consumers get that
 * module only at runtime, so this searches the rest of the chosen scope for keys.
 */
class TextResResourceFindUsagesHandlerFactory : FindUsagesHandlerFactory() {

    override fun canFindUsages(element: PsiElement): Boolean =
        element is ResourceReferencePsiElement &&
            searchedKey(element) != null &&
            textResTableFiles(element.project).isNotEmpty() &&
            nextFactory(element) != null

    override fun createFindUsagesHandler(
        element: PsiElement,
        forHighlightUsages: Boolean,
    ): FindUsagesHandler? {
        val handler = nextFactory(element)?.createFindUsagesHandler(element, forHighlightUsages)
        return if (handler == null || forHighlightUsages) handler
        else TextResResourceFindUsagesHandler(element, handler)
    }

    private fun nextFactory(element: PsiElement): FindUsagesHandlerFactory? =
        EP_NAME.getExtensions(element.project).firstOrNull {
            it !is TextResResourceFindUsagesHandlerFactory && it.canFindUsages(element)
        }
}

private class TextResResourceFindUsagesHandler(
    element: PsiElement,
    private val delegate: FindUsagesHandler,
) : FindUsagesHandler(element) {

    override fun getPrimaryElements(): Array<PsiElement> = delegate.primaryElements

    override fun getSecondaryElements(): Array<PsiElement> = delegate.secondaryElements

    override fun getFindUsagesOptions(dataContext: DataContext?): FindUsagesOptions =
        delegate.getFindUsagesOptions(dataContext)

    override fun processElementUsages(
        element: PsiElement,
        processor: Processor<in UsageInfo>,
        options: FindUsagesOptions,
    ): Boolean {
        val chosenScope = options.searchScope
        val handwritten =
            Processor<UsageInfo> { usage ->
                val file = usage.virtualFile
                file != null &&
                    GeneratedSourcesFilter.isGeneratedSourceByAnyFilter(file, project) ||
                    processor.process(usage)
            }
        if (!delegate.processElementUsages(element, handwritten, options)) return false
        // The delegate replaces the options' scope with the narrowed one it searched
        val searched = options.searchScope as? GlobalSearchScope ?: return true
        options.searchScope = chosenScope
        val rest = chosenScope.intersectWith(GlobalSearchScope.notScope(searched))
        return processTextResKeyUsages(element, rest) { processor.process(UsageInfo(it)) }
    }
}

/**
 * The `Strings.<key>` / `Plurals.<key>` references in [scope] of a strings.xml entry: the
 * `<string>` or `<plurals>` tag of a table file, or Android Studio's resource element for it. Found
 * by word search, since nothing indexes references to members without a declaration.
 */
private fun processTextResKeyUsages(
    target: PsiElement,
    scope: SearchScope,
    consumer: (PsiReference) -> Boolean,
): Boolean {
    val searched = runReadAction { searchedKey(target) } ?: return true
    if (textResTableFiles(target.project).isEmpty()) return true
    return PsiSearchHelper.getInstance(target.project)
        .processElementsWithWord(
            { element, _ ->
                val ref = element as? KtNameReferenceExpression
                val key = ref?.let(::textResKeyReference)
                if (key == null || !searched.matches(key)) true
                else consumer(TextResKeyUsage(ref, target))
            },
            scope,
            searched.key,
            UsageSearchContext.IN_CODE,
            true,
        )
}

private fun searchedKey(target: PsiElement): SearchedKey? =
    when (target) {
        is XmlTag -> {
            val file = target.containingFile?.virtualFile?.toNioPath()
            val key = target.getAttributeValue("name")
            when {
                file == null || key == null || file !in textResTableFiles(target.project) -> null
                target.name == "string" -> SearchedKey(key, isPlural = false, file)
                target.name == "plurals" -> SearchedKey(key, isPlural = true, file)
                else -> null
            }
        }
        is ResourceReferencePsiElement ->
            when (target.resourceReference.resourceType) {
                ResourceType.STRING -> SearchedKey(target.resourceReference.name, false, null)
                ResourceType.PLURALS -> SearchedKey(target.resourceReference.name, true, null)
                else -> null
            }
        else -> null
    }

/** [file] is null for Android Studio's resource element, which spans every strings.xml. */
private data class SearchedKey(val key: String, val isPlural: Boolean, val file: Path?) {
    fun matches(reference: TextResKeyReference): Boolean =
        reference.key == key &&
            reference.isPlural == isPlural &&
            (file == null || reference.table.file == file)
}

private class TextResKeyUsage(ref: KtNameReferenceExpression, private val target: PsiElement) :
    PsiReferenceBase<KtNameReferenceExpression>(ref, TextRange(0, ref.textLength), true) {

    override fun resolve(): PsiElement = target
}
