package org.goldenport.cncf.rule

import org.goldenport.record.Record

/*
 * Production rules return advice only. A plan is an immutable value; it never
 * starts an Operation, Event, or Job. The consuming Operation or StateMachine
 * transition owns that decision and its execution.
 *
 * @since   Jul. 16, 2026
 *  version Jul. 23, 2026
 * @version Dec. 24, 2026
 * @author  ASAMI, Tomoharu
 */
final case class RuleActionPlanId(value: String) {
  def print: String = value
}

sealed abstract class RuleActionPlan {
  def id: RuleActionPlanId
  def ruleId: RuleId
}

object RuleActionPlan {
  final case class Recommendation(
    id: RuleActionPlanId,
    ruleId: RuleId,
    summary: String,
    details: Record = Record.empty
  ) extends RuleActionPlan
}

final case class RuleProduction(
  ruleId: RuleId,
  predicate: RuleExpression,
  plans: Vector[RuleActionPlan],
  explanation: RuleExplanationTemplate = RuleExplanationTemplate()
) {
  def normalized: RuleProduction =
    copy(plans = plans.sortBy(_.id.value))
}
