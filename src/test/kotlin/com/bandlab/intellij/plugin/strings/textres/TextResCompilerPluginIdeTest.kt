// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.intellij.plugin.strings.textres

import com.android.ide.common.rendering.api.ResourceNamespace
import com.android.ide.common.rendering.api.ResourceReference
import com.android.resources.ResourceType
import com.android.tools.idea.res.psi.ResourceReferencePsiElement
import com.google.common.truth.Truth.assertThat
import com.intellij.find.findUsages.FindUsagesHandler
import com.intellij.find.findUsages.FindUsagesHandlerFactory
import com.intellij.find.findUsages.FindUsagesOptions
import com.intellij.find.findUsages.PsiElement2UsageTargetAdapter
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.lang.documentation.ide.IdeDocumentationTargetProvider
import com.intellij.lang.documentation.psi.psiDocumentationTargets
import com.intellij.lang.folding.LanguageFolding
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.application.runReadAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.GeneratedSourcesFilter
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.psi.xml.XmlFile
import com.intellij.psi.xml.XmlTag
import com.intellij.testFramework.ExtensionTestUtil
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.usageView.UsageInfo
import com.intellij.util.Processor
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.jetbrains.kotlin.idea.compiler.configuration.KotlinCommonCompilerArgumentsHolder

/**
 * The IDE side of bandlab-localizer's compiler plugin against the real IDE: the module's compiler
 * arguments name the plugin the way Gradle sync does, and `Strings.<key>` must resolve from
 * strings.xml.
 */
class TextResCompilerPluginIdeTest : BasePlatformTestCase() {

    private lateinit var stringsXml: File

    override fun setUp() {
        super.setUp()
        // The light project's basePath is shared across methods
        val root = File(requireNotNull(project.basePath), "textres").apply { deleteRecursively() }
        stringsXml = File(root, "strings/res/values/strings.xml")
        writeStrings(
            """<string name="save">Save</string><string name="welcome">Welcome, %s!</string>""",
        )
        // What Gradle sync exports: the user's compiler plugin jar and the table options. The jar
        // only declares the registrar, so the members resolve only if the bundled build replaced
        // it.
        val userJar = File(root, "gradle-cache/compiler-plugin-0.0.1-2.4.21.jar")
        userJar.parentFile.mkdirs()
        JarOutputStream(userJar.outputStream()).use {
            it.putNextEntry(
                JarEntry(
                    "META-INF/services/org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar",
                ),
            )
            it.write(
                "com.bandlab.localizer.text.compiler.TextResCompilerPluginRegistrar\n"
                    .toByteArray(),
            )
        }
        KotlinCommonCompilerArgumentsHolder.getInstance(project).update {
            pluginClasspaths = arrayOf(userJar.path)
            pluginOptions =
                arrayOf(
                    "plugin:$TEXT_RES_PLUGIN_ID:table=com.example.strings;Strings;Plurals",
                    "plugin:$TEXT_RES_PLUGIN_ID:tableFile=com.example.strings;${stringsXml.path}",
                )
        }
        myFixture.addFileToProject(
            "com/bandlab/localizer/text/TextRes.kt",
            "package com.bandlab.localizer.text\n\ninterface TextRes",
        )
        // The table module's runtime object. K2 resolves a reference to a generated member to its
        // package, which is an invalid PSI element when no class declares that package.
        myFixture.addFileToProject(
            "com/example/strings/StringsTable.kt",
            "package com.example.strings\n\nobject StringsTable",
        )
    }

    override fun tearDown() {
        try {
            KotlinCommonCompilerArgumentsHolder.getInstance(project).update {
                pluginClasspaths = emptyArray()
                pluginOptions = emptyArray()
            }
        } finally {
            super.tearDown()
        }
    }

    fun testKeysResolveThroughTheBundledCompilerPlugin() {
        myFixture.configureByText(
            "Usage.kt",
            """
            import com.example.strings.Strings

            val a = Strings.save
            val b = Strings.welcome(Strings.save)
            val c = Strings.nope
            """
                .trimIndent(),
        )
        assertThat(errors()).containsExactly("nope")
    }

    fun testCompletionOffersEveryKeyOfTheTable() {
        myFixture.configureByText(
            "Usage.kt",
            "import com.example.strings.Strings\n\nval a = Strings.<caret>",
        )
        myFixture.completeBasic()
        assertThat(myFixture.lookupElementStrings).containsAtLeast("save", "welcome")
    }

    fun testGoToDeclarationOpensTheStringsXmlEntry() {
        myFixture.configureByText(
            "Usage.kt",
            "import com.example.strings.Strings\n\nval a = Strings.sa<caret>ve",
        )
        val tag = gotoDeclarationTargets()?.single() as XmlTag
        assertThat(tag.containingFile.virtualFile.path).isEqualTo(stringsXml.path)
        assertThat(tag.getAttributeValue("name")).isEqualTo("save")
    }

    fun testGoToDeclarationOnTheTableOpensItsStringsXml() {
        myFixture.configureByText(
            "Usage.kt",
            "import com.example.strings.Strings\n\nval a = Str<caret>ings.save",
        )
        val file = gotoDeclarationTargets()?.single() as XmlFile
        assertThat(file.virtualFile.path).isEqualTo(stringsXml.path)
    }

    fun testGoToDeclarationOnAnUnresolvedTableOffersEveryFileOfThatName() {
        val otherXml = File(stringsXml.parentFile, "other.xml")
        otherXml.writeText("<resources><string name=\"other\">Other</string></resources>\n")
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(otherXml)
        KotlinCommonCompilerArgumentsHolder.getInstance(project).update {
            pluginOptions =
                arrayOf(
                    "plugin:$TEXT_RES_PLUGIN_ID:table=com.example.strings;Strings;Plurals",
                    "plugin:$TEXT_RES_PLUGIN_ID:tableFile=com.example.strings;${stringsXml.path}",
                    "plugin:$TEXT_RES_PLUGIN_ID:table=com.example.other;Strings;Plurals",
                    "plugin:$TEXT_RES_PLUGIN_ID:tableFile=com.example.other;${otherXml.path}",
                )
        }
        myFixture.configureByText("Usage.kt", "val a = Str<caret>ings.save")

        val paths = gotoDeclarationTargets()?.map { (it as XmlFile).virtualFile.path }

        assertThat(paths).containsExactly(stringsXml.path, otherXml.path)
    }

    fun testQuickDocumentationListsTheBaseValueThenTranslations() {
        writeStrings(
            """<string name="save">Save</string>""" +
                """<plurals name="n_saves"><item quantity="one">%s save</item>""" +
                """<item quantity="other">%s saves</item></plurals>""",
        )
        val ru = File(stringsXml.parentFile.parentFile, "values-ru/strings.xml")
        ru.parentFile.mkdirs()
        ru.writeText(
            """<resources><string name="save">Сохранить</string><plurals name="n_saves">""" +
                """<item quantity="one">%s сохранение</item></plurals></resources>""",
        )
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(ru)
        myFixture.configureByText(
            "Usage.kt",
            """
            import com.example.strings.Plurals
            import com.example.strings.Strings

            val a = Strings.sa<caret>ve
            val b = Plurals.n_saves(1)
            """
                .trimIndent(),
        )

        val save = documentationHtml()
        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("n_saves"))
        val plural = documentationHtml()

        assertThat(save).contains("Save")
        assertThat(save.indexOf("Save")).isLessThan(save.indexOf("Сохранить"))
        assertThat(plural).contains("%s saves")
        assertThat(plural.indexOf("%s saves")).isLessThan(plural.indexOf("%s сохранение"))
        assertThat(plural)
            .contains(
                "Plurals.n_saves(count: Int, formattedCount: TextRes)</code>: count picks the " +
                    "quantity; <code>formattedCount</code> is shown as <code>%s</code>",
            )
    }

    fun testCmdHoverHintShowsTheBaseEntryAsXml() {
        myFixture.configureByText(
            "Usage.kt",
            "import com.example.strings.Strings\n\nval a = Strings.sa<caret>ve",
        )
        val tag = gotoDeclarationTargets()?.single() as XmlTag

        val hint = runReadAction {
            psiDocumentationTargets(tag, null).first().computeDocumentationHint()
        }

        assertThat(hint).contains(">Save<")
        assertThat(hint).contains("save")
    }

    fun testKeysFoldToTheirBaseValue() {
        writeStrings(
            """<string name="save">Save</string><string name="welcome">Welcome, %s!</string>""" +
                """<plurals name="n_saves"><item quantity="one">%s save</item>""" +
                """<item quantity="other">%s saves</item></plurals>""",
        )
        myFixture.configureByText(
            "Usage.kt",
            """
            import com.example.strings.Plurals
            import com.example.strings.Strings

            val a = Strings.save
            val b = Strings.welcome(name)
            val c = Plurals.n_saves(count, formatted)
            """
                .trimIndent(),
        )

        assertThat(foldings())
            .containsExactly(
                "Strings.save" to "\"Save\"",
                "Strings.welcome(name)" to "\"Welcome, {name}!\"",
                "Plurals.n_saves(count, formatted)" to "\"{formatted} saves\"",
            )

        writeStrings("""<string name="save">Store</string>""")
        PsiDocumentManager.getInstance(project).commitAllDocuments()

        assertThat(foldings()).containsExactly("Strings.save" to "\"Store\"")
    }

    fun testFindUsagesOfAKeyListsItsReferences() {
        myFixture.configureByText(
            "Usage.kt",
            """
            import com.example.strings.Strings

            val a = Strings.sa<caret>ve
            val b = Strings.welcome(Strings.save)
            val save = "save"
            """
                .trimIndent(),
        )
        val target =
            TextResUsageTargetProvider()
                .getTargets(myFixture.editor, myFixture.file)
                ?.single()
                .let { it as PsiElement2UsageTargetAdapter }
                .element
        assertThat((target as XmlTag).getAttributeValue("name")).isEqualTo("save")

        val usages = myFixture.findUsages(target).map { it.element?.text }

        assertThat(usages).containsExactly("save", "save")
    }

    fun testFindUsagesOfTheAndroidResourceListsKeysOutsideStudiosNarrowedScope() {
        val binding =
            myFixture.addFileToProject(
                "binding/StringsAndroidBinding.kt",
                "package binding\n\nval save = 1",
            )
        // Android Studio's resource handler: searches only modules depending on the one owning
        // strings.xml, and also reports the generated R.string binding
        val studioHandler =
            object : FindUsagesHandlerFactory() {
                override fun canFindUsages(element: PsiElement) =
                    element is ResourceReferencePsiElement

                override fun createFindUsagesHandler(element: PsiElement, forHighlight: Boolean) =
                    object : FindUsagesHandler(element) {
                        override fun processElementUsages(
                            element: PsiElement,
                            processor: Processor<in UsageInfo>,
                            options: FindUsagesOptions,
                        ): Boolean {
                            options.searchScope = GlobalSearchScope.fileScope(binding)
                            return processor.process(UsageInfo(binding)) &&
                                super.processElementUsages(element, processor, options)
                        }
                    }
            }
        ExtensionTestUtil.maskExtensions(
            FindUsagesHandlerFactory.EP_NAME,
            listOf(TextResResourceFindUsagesHandlerFactory(), studioHandler),
            testRootDisposable,
            false,
            project,
        )
        ExtensionTestUtil.maskExtensions(
            GeneratedSourcesFilter.EP_NAME,
            listOf(
                object : GeneratedSourcesFilter() {
                    override fun isGeneratedSource(file: VirtualFile, project: Project) =
                        file == binding.virtualFile
                },
            ),
            testRootDisposable,
        )
        myFixture.configureByText(
            "Usage.kt",
            "import com.example.strings.Strings\n\nval a = Strings.sa<caret>ve",
        )
        val tag =
            TextResUsageTargetProvider()
                .getTargets(myFixture.editor, myFixture.file)
                ?.single()
                .let { it as PsiElement2UsageTargetAdapter }
                .element
        val resource =
            ResourceReferencePsiElement(
                tag,
                ResourceReference(ResourceNamespace.RES_AUTO, ResourceType.STRING, "save"),
                false,
            )

        val usages = myFixture.findUsages(resource).map { it.file?.name }

        assertThat(usages).containsExactly("Usage.kt")
    }

    fun testKotlinImportMemberIsNotOfferedForAKey() {
        myFixture.configureByText(
            "Usage.kt",
            """
            import com.example.strings.Strings

            object Other {
                val foo = 1
            }

            val a = Strings.sa<caret>ve
            val b = Other.foo
            """
                .trimIndent(),
        )
        val onKey = myFixture.availableIntentions.map { it.text }
        assertThat(onKey.filter { it.startsWith("Add import") }).isEmpty()

        myFixture.editor.caretModel.moveToOffset(myFixture.file.text.lastIndexOf("foo"))

        assertThat(myFixture.availableIntentions.map { it.text })
            .contains("Add import for 'Other.foo'")
    }

    fun testAddStringFixReplacesKotlinCreateFixesOnAKeyMissingFromTheTable() {
        val manifest =
            File(requireNotNull(project.basePath), "localizer/bandlab-localizer-config.toml")
        manifest.parentFile.mkdirs()
        manifest.writeText(
            "api-key = \"k\"\nproject-id = \"1\"\n\n[[file]]\nlocale = \"en\"\npath = \"textres/strings/res/values/strings.xml\"\n",
        )
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(manifest)
        try {
            myFixture.configureByText(
                "Usage.kt",
                """
                import com.example.strings.Strings

                object Other

                val a = Strings.no<caret>pe
                val b = Other.nope
                val c = Strings.call(1)
                """
                    .trimIndent(),
            )
            myFixture.doHighlighting()
            val onKey = myFixture.availableIntentions.map { it.text }
            assertThat(onKey).contains("Localizer: Add string \"nope\"")
            assertThat(onKey.filter { it.startsWith("Create ") }).containsExactly("Create test")

            myFixture.editor.caretModel.moveToOffset(myFixture.file.text.indexOf("call"))

            val onCall = myFixture.availableIntentions.map { it.text }
            assertThat(onCall.filter { it.startsWith("Create ") }).containsExactly("Create test")

            myFixture.editor.caretModel.moveToOffset(myFixture.file.text.lastIndexOf("nope"))

            assertThat(myFixture.availableIntentions.map { it.text })
                .contains("Create property 'nope'")
        } finally {
            manifest.parentFile.deleteRecursively()
        }
    }

    fun testKeyAddedToStringsXmlResolvesWithoutSync() {
        myFixture.configureByText(
            "Usage.kt",
            "import com.example.strings.Strings\n\nval a = Strings.later",
        )
        assertThat(errors()).containsExactly("later")

        writeStrings("""<string name="save">Save</string><string name="later">Later</string>""")

        assertThat(errors()).isEmpty()
    }

    /** Off the EDT, like the platform's navigation, so references go through the Analysis API */
    private fun gotoDeclarationTargets(): Array<PsiElement>? {
        val offset = myFixture.caretOffset
        val targets =
            ApplicationManager.getApplication().executeOnPooledThread<Array<PsiElement>?> {
                runReadAction {
                    TextResGotoDeclarationHandler()
                        .getGotoDeclarationTargets(
                            myFixture.file.findElementAt(offset),
                            offset,
                            myFixture.editor,
                        )
                }
            }
        return PlatformTestUtil.waitForFuture(targets, 30_000)
    }

    private fun documentationHtml(): String {
        val targets =
            IdeDocumentationTargetProvider.getInstance(project)
                .documentationTargets(myFixture.editor, myFixture.file, myFixture.caretOffset)
        return (targets.single() as TextResDocumentationTarget).documentationHtml()
    }

    private fun foldings(): List<Pair<String, String?>> {
        val file = myFixture.file
        val document = myFixture.editor.document
        return LanguageFolding.buildFoldingDescriptors(
                LanguageFolding.INSTANCE.forLanguage(file.language),
                file,
                document,
                false,
            )
            .filter { it.placeholderText?.startsWith("\"") == true }
            .map { document.getText(it.range) to it.placeholderText }
    }

    private fun errors(): List<String> =
        myFixture.doHighlighting(HighlightSeverity.ERROR).map { it.text }

    private fun writeStrings(entries: String) {
        stringsXml.parentFile.mkdirs()
        stringsXml.writeText("<resources>$entries</resources>\n")
        val file = LocalFileSystem.getInstance().refreshAndFindFileByIoFile(stringsXml)!!
        WriteAction.runAndWait<Throwable> { file.refresh(false, false) }
    }
}
