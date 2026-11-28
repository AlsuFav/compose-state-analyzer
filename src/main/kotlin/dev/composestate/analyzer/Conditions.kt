package dev.composestate.analyzer

import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtConstantExpression
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIsExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtParenthesizedExpression
import org.jetbrains.kotlin.psi.KtPrefixExpression
import org.jetbrains.kotlin.psi.KtWhenCondition
import org.jetbrains.kotlin.psi.KtWhenConditionInRange
import org.jetbrains.kotlin.psi.KtWhenConditionIsPattern
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression

internal val always = Condition.Constant(true)
internal val never = Condition.Constant(false)

internal fun not(condition: Condition): Condition = when (condition) {
    is Condition.Constant -> Condition.Constant(!condition.value)
    is Condition.Not -> condition.term
    else -> Condition.Not(condition)
}

internal fun all(vararg conditions: Condition): Condition {
    val terms = conditions.flatMap { if (it is Condition.All) it.terms else listOf(it) }.filter { it != always }
    return when {
        never in terms -> never
        terms.size == 1 -> terms.single()
        terms.isEmpty() -> always
        else -> Condition.All(terms)
    }
}

internal fun any(conditions: List<Condition>): Condition {
    val terms = conditions.flatMap { if (it is Condition.AnyOf) it.terms else listOf(it) }.filter { it != never }
    return when {
        always in terms -> always
        terms.size == 1 -> terms.single()
        terms.isEmpty() -> never
        else -> Condition.AnyOf(terms)
    }
}

internal fun nullCheck(operand: String) = Condition.Predicate(Operator.IS_NULL, operand)

internal object Conditions {
    fun read(expression: KtExpression?): Condition = when (val value = unparenthesize(expression)) {
        is KtConstantExpression -> when (value.text) {
            "true" -> always
            "false" -> never
            else -> opaque(value)
        }
        is KtPrefixExpression -> if (value.operationToken == KtTokens.EXCL) not(read(value.baseExpression)) else opaque(value)
        is KtBinaryExpression -> binary(value)
        is KtIsExpression -> Condition.Predicate(Operator.IS_TYPE, value.leftHandSide.text, value.typeReference?.text)
            .let { if (value.isNegated) not(it) else it }
        is KtNameReferenceExpression -> Condition.Predicate(Operator.BOOLEAN, value.text)
        is KtDotQualifiedExpression -> qualified(value)
        else -> opaque(value)
    }

    fun match(condition: KtWhenCondition, subject: String?): Condition = when (condition) {
        is KtWhenConditionWithExpression -> {
            val expression = condition.expression
            if (subject == null) read(expression)
            else if (expression == null) opaque(condition.text)
            else if (unparenthesize(expression)?.text == "null") nullCheck(subject)
            else Condition.Predicate(Operator.EQ, subject, expression.text)
        }
        is KtWhenConditionIsPattern -> if (subject == null) opaque(condition.text) else {
            val match = Condition.Predicate(Operator.IS_TYPE, subject, condition.typeReference?.text)
            if (condition.isNegated) not(match) else match
        }
        is KtWhenConditionInRange -> if (subject == null) opaque(condition.text) else {
            val match = Condition.Predicate(Operator.IN, subject, condition.rangeExpression?.text)
            if (condition.isNegated) not(match) else match
        }
        else -> opaque(condition.text)
    }

    private fun binary(expression: KtBinaryExpression): Condition {
        val left = unparenthesize(expression.left) ?: return opaque(expression)
        val right = unparenthesize(expression.right) ?: return opaque(expression)
        val token = expression.operationToken
        return when (token) {
            KtTokens.ANDAND -> all(read(left), read(right))
            KtTokens.OROR -> any(listOf(read(left), read(right)))
            else -> {
                val comparison = comparisons[token] ?: return opaque(expression)
                val match =
                    if (comparison in equality && left.text == "null") nullCheck(right.text)
                    else if (comparison in equality && right.text == "null") nullCheck(left.text)
                    else Condition.Predicate(comparison, left.text, right.text)
                if (token in negatedComparisons) not(match) else match
            }
        }
    }

    private fun qualified(expression: KtDotQualifiedExpression): Condition {
        val selector = expression.selectorExpression
        if (selector is KtNameReferenceExpression) return Condition.Predicate(Operator.BOOLEAN, expression.text)
        if (selector is KtCallExpression && selector.valueArguments.isEmpty()) {
            val name = selector.calleeExpression?.text
            val operator = checks[name]
            if (operator != null) {
                val check = Condition.Predicate(operator, expression.receiverExpression.text)
                return if (name == "isNotEmpty" || name == "isNotBlank") not(check) else check
            }
        }
        return opaque(expression)
    }

    tailrec fun unparenthesize(expression: KtExpression?): KtExpression? =
        if (expression is KtParenthesizedExpression) unparenthesize(expression.expression) else expression

    private fun opaque(expression: KtExpression?): Condition = opaque(expression?.text.orEmpty())

    private fun opaque(expression: String) = Condition.Opaque(expression, "Unsupported predicate syntax")

    private val checks = mapOf(
        "isEmpty" to Operator.IS_EMPTY,
        "isNotEmpty" to Operator.IS_EMPTY,
        "isBlank" to Operator.IS_BLANK,
        "isNotBlank" to Operator.IS_BLANK,
        "isNullOrEmpty" to Operator.IS_NULL_OR_EMPTY,
        "isNullOrBlank" to Operator.IS_NULL_OR_BLANK,
    )
    private val comparisons = mapOf(
        KtTokens.EQEQ to Operator.EQ,
        KtTokens.EXCLEQ to Operator.EQ,
        KtTokens.EQEQEQ to Operator.IDENTITY,
        KtTokens.EXCLEQEQEQ to Operator.IDENTITY,
        KtTokens.LT to Operator.LT,
        KtTokens.LTEQ to Operator.LTE,
        KtTokens.GT to Operator.GT,
        KtTokens.GTEQ to Operator.GTE,
        KtTokens.IN_KEYWORD to Operator.IN,
        KtTokens.NOT_IN to Operator.IN,
    )
    private val negatedComparisons = setOf(KtTokens.EXCLEQ, KtTokens.EXCLEQEQEQ, KtTokens.NOT_IN)
    private val equality = setOf(Operator.EQ, Operator.IDENTITY)
}
