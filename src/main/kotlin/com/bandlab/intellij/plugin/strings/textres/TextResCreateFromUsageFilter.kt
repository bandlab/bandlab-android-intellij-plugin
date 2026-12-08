// Copyright 2026 BandLab Singapore Pte Ltd
// SPDX-License-Identifier: Apache-2.0
package com.bandlab.intellij.plugin.strings.textres

import com.intellij.codeInsight.daemon.impl.IntentionActionFilter
import com.intellij.codeInsight.intention.IntentionAction
import com.intellij.codeInsight.intention.IntentionActionDelegate
import com.intellij.psi.PsiFile

/**
 * Hides Kotlin actions that are wrong on a key of a table object:
 * - "Create extension property 'Strings.x'" and the other create-from-usage fixes on an unknown
 *   key, which belongs in strings.xml ("Add string" handles it);
 * - "Add import for 'com.example.Strings.x'": the compiler plugin only declares keys referenced as
 *   `Strings.<key>`, so a bare imported `x` doesn't compile.
 *
 * Matched by class name because the actions are internal to the Kotlin plugin, and their family
 * names are generic and localized. The import intention's package differs between IDE builds.
 */
class TextResCreateFromUsageFilter : IntentionActionFilter {

    override fun accept(intentionAction: IntentionAction, file: PsiFile?, offset: Int): Boolean {
        val action =
            intentionAction.asModCommandAction() ?: IntentionActionDelegate.unwrap(intentionAction)
        val name = action.javaClass.name
        val isKeyAction =
            name.startsWith(KOTLIN_CREATE_FROM_USAGE_PACKAGE) ||
                name.startsWith("org.jetbrains.kotlin.idea.") &&
                    name.endsWith(".ImportMemberIntention")
        return !isKeyAction || file == null || textResKeyAt(file, offset) == null
    }
}

private const val KOTLIN_CREATE_FROM_USAGE_PACKAGE =
    "org.jetbrains.kotlin.idea.k2.codeinsight.quickFixes.createFromUsage."
