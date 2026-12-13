package de.cmdjulian.kirc.detekt

import dev.detekt.api.RuleSet
import dev.detekt.api.RuleSetId
import dev.detekt.api.RuleSetProvider

/** Registers custom Detekt rules for the kirc repository. */
class KircRuleSetProvider : RuleSetProvider {
    override val ruleSetId: RuleSetId = RuleSetId("kirc")

    override fun instance(): RuleSet = RuleSet(ruleSetId, listOf(::TestFunctionReturnUnit))
}
