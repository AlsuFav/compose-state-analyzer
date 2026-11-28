package dev.composestate.analyzer

import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtBinaryExpression
import org.jetbrains.kotlin.psi.KtBlockExpression
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtIfExpression
import org.jetbrains.kotlin.psi.KtLambdaArgument
import org.jetbrains.kotlin.psi.KtLambdaExpression
import org.jetbrains.kotlin.psi.KtLoopExpression
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtReturnExpression
import org.jetbrains.kotlin.psi.KtSafeQualifiedExpression
import org.jetbrains.kotlin.psi.KtThrowExpression
import org.jetbrains.kotlin.psi.KtTryExpression
import org.jetbrains.kotlin.psi.KtValueArgument
import org.jetbrains.kotlin.psi.KtWhenConditionInRange
import org.jetbrains.kotlin.psi.KtWhenConditionWithExpression
import org.jetbrains.kotlin.psi.KtWhenExpression

internal data class BodyReport(
    val bindings: List<Binding>,
    val decisions: List<Decision>,
    val renderCalls: List<RenderCall>,
)

internal class BodyAnalyzer(private val index: SourceIndex) {
    private data class Scope(
        val path: Condition = always,
        val branches: List<String> = emptyList(),
        val context: Context = Context.COMPOSITION,
        val renderArgumentOf: String? = null,
    ) {
        fun within(branch: Branch): Scope = copy(path = branch.path, branches = branches + branch.id)
    }

    private val bindings = mutableListOf<Binding>()
    private val decisions = mutableListOf<Decision>()
    private val renderCalls = mutableListOf<RenderCall>()
    private var nextDecision = 0
    private var slots = emptySet<String>()

    fun analyze(function: KtNamedFunction): BodyReport {
        slots = function.valueParameters.filter(index::composableParameter).mapNotNull { it.name }.toSet()
        walk(function.bodyExpression, Scope())
        return BodyReport(bindings, decisions, renderCalls)
    }

    private fun walk(expression: KtExpression?, scope: Scope): Condition = when (val value = Conditions.unparenthesize(expression)) {
        null -> scope.path
        is KtBlockExpression -> value.statements.fold(scope.path) { path, statement ->
            walk(statement, scope.copy(path = path))
        }
        is KtIfExpression -> walkIf(value, scope)
        is KtWhenExpression -> walkWhen(value, scope)
        is KtSafeQualifiedExpression -> walkSafeCall(value, scope)
        is KtBinaryExpression -> walkBinary(value, scope)
        is KtDotQualifiedExpression -> {
            val path = walk(value.receiverExpression, scope)
            walkSelector(value.receiverExpression, value.selectorExpression, scope.copy(path = path))
        }
        is KtCallExpression -> walkCall(value, scope)
        is KtProperty -> {
            val initializer = value.initializer ?: value.delegateExpression
            if (initializer != null) addBinding(value, initializer, scope)
            walk(initializer, scope)
        }
        is KtReturnExpression -> {
            walk(value.returnedExpression, scope)
            never
        }
        is KtThrowExpression -> {
            walk(value.thrownExpression, scope)
            never
        }
        is KtLambdaExpression -> {
            walk(value.bodyExpression, scope.copy(context = nestedContext(scope, Context.UNKNOWN_LAMBDA)))
            scope.path
        }
        is KtLoopExpression, is KtTryExpression -> {
            scanChildren(value, scope.copy(path = all(scope.path, Condition.Opaque(value.text, "Unmodeled control flow"))))
            scope.path
        }
        is KtNamedFunction, is KtClassOrObject -> scope.path
        else -> {
            scanChildren(value, scope)
            scope.path
        }
    }

    private fun walkIf(expression: KtIfExpression, scope: Scope): Condition {
        val id = nextId()
        val incoming = scope.copy(path = walk(expression.condition, scope))
        val condition = Conditions.read(expression.condition)
        val positive = branch(id, 0, "then", condition, incoming, expression.then)
        val negative = branch(id, 1, "else", not(condition), incoming, expression.`else`)
        addDecision(id, DecisionKind.IF, expression, scope, listOf(positive, negative))
        val thenFlow = walk(expression.then, incoming.within(positive))
        val elseFlow = walk(expression.`else`, incoming.within(negative))
        return join(incoming.path, listOf(positive.path to thenFlow, negative.path to elseFlow))
    }

    private fun walkWhen(expression: KtWhenExpression, scope: Scope): Condition {
        val id = nextId()
        val variable = expression.subjectVariable
        val value = variable?.initializer ?: expression.subjectExpression
        if (variable != null && value != null) addBinding(variable, value, scope)
        val incoming = scope.copy(path = walk(value, scope))
        val subject = variable?.name ?: value?.text
        var unmatched: Condition = always
        val branches = expression.entries.mapIndexed { index, entry ->
            val testScope = incoming.copy(path = all(incoming.path, unmatched))
            var unmatchedLabels: Condition = always
            val matches = entry.conditions.map { condition ->
                val operand = when (condition) {
                    is KtWhenConditionWithExpression -> condition.expression
                    is KtWhenConditionInRange -> condition.rangeExpression
                    else -> null
                }
                walk(operand, testScope.copy(path = all(testScope.path, unmatchedLabels)))
                val match = Conditions.match(condition, subject)
                unmatchedLabels = all(unmatchedLabels, not(match))
                match
            }
            val match = if (entry.isElse) always else any(matches)
            val guard = entry.guard?.getExpression()
            if (guard != null) walk(guard, testScope.copy(path = all(testScope.path, match)))
            val criterion = if (guard == null) match else all(match, Conditions.read(guard))
            val label = if (entry.isElse) "else" else buildString {
                append(entry.conditions.joinToString(", ") { it.text })
                if (guard != null) append(" if ${guard.text}")
            }
            val branch = branch(id, index, label, criterion, testScope, entry.expression)
            unmatched = all(unmatched, not(criterion))
            branch
        }
        val hasElse = expression.entries.any { it.isElse }
        val fallback = if (hasElse) emptyList() else listOf(
            branch(id, branches.size, "unmatched", unmatched, incoming, null),
        )
        addDecision(id, DecisionKind.WHEN, expression, scope, branches + fallback, subject)
        val exits = branches.zip(expression.entries).map { (branch, entry) ->
            branch.path to walk(entry.expression, incoming.within(branch))
        }
        return join(incoming.path, exits + fallback.map { it.path to it.path })
    }

    private fun walkSafeCall(expression: KtSafeQualifiedExpression, scope: Scope): Condition {
        val id = nextId()
        val receiver = expression.receiverExpression
        val incoming = scope.copy(path = walk(receiver, scope))
        val isNull = nullCheck(receiver.text)
        val present = branch(id, 0, "receiver is non-null", not(isNull), incoming, expression.selectorExpression)
        val absent = branch(id, 1, "receiver is null", isNull, incoming, null)
        addDecision(id, DecisionKind.SAFE_CALL, expression, scope, listOf(present, absent), receiver.text)
        val result = walkSelector(receiver, expression.selectorExpression, incoming.within(present))
        return join(incoming.path, listOf(present.path to result, absent.path to absent.path))
    }

    private fun walkBinary(expression: KtBinaryExpression, scope: Scope): Condition {
        val left = expression.left
        val right = expression.right
        val token = expression.operationToken
        val elvisId = if (token == KtTokens.ELVIS && left != null) nextId() else null
        val incoming = scope.copy(path = walk(left, scope))
        if (elvisId != null && left != null) {
            val isNull = nullCheck(left.text)
            val present = branch(elvisId, 0, "left is non-null", not(isNull), incoming, left)
            val fallback = branch(elvisId, 1, "left is null", isNull, incoming, right)
            addDecision(elvisId, DecisionKind.ELVIS, expression, scope, listOf(present, fallback), left.text)
            val result = walk(right, incoming.within(fallback))
            return join(incoming.path, listOf(present.path to present.path, fallback.path to result))
        }
        val rightGuard = when (token) {
            KtTokens.ANDAND -> Conditions.read(left)
            KtTokens.OROR -> not(Conditions.read(left))
            else -> return walk(right, incoming)
        }
        val evaluated = all(incoming.path, rightGuard)
        val skipped = all(incoming.path, not(rightGuard))
        return join(incoming.path, listOf(evaluated to walk(right, incoming.copy(path = evaluated)), skipped to skipped))
    }

    private fun walkSelector(receiver: KtExpression, selector: KtExpression?, scope: Scope): Condition =
        if (selector is KtCallExpression) walkCall(selector, scope, receiver.text) else walk(selector, scope)

    private fun walkCall(call: KtCallExpression, scope: Scope, qualifier: String? = null): Condition {
        val name = call.calleeExpression?.text.orEmpty()
        val target = if (scope.context == Context.COMPOSITION) {
            if (qualifier == null && name in slots) RenderTarget("parameter:$name", emptyList())
            else index.renderTarget(call, if (qualifier == null) name else "$qualifier.$name")
        } else null
        var path = scope.path
        for ((position, argument) in call.valueArguments.withIndex()) {
            val value = Conditions.unparenthesize(argument.getArgumentExpression())
            val argumentScope = scope.copy(path = path, renderArgumentOf = target?.name ?: scope.renderArgumentOf)
            if (value is KtLambdaExpression) {
                val context = lambdaContext(name, target, argument, position)
                walk(value.bodyExpression, argumentScope.copy(context = nestedContext(scope, context), renderArgumentOf = null))
            } else {
                path = walk(value, argumentScope)
            }
        }
        if (target != null) renderCalls += RenderCall(target.name, index.point(call), path, scope.branches)
        return path
    }

    private fun lambdaContext(name: String, target: RenderTarget?, argument: KtValueArgument, position: Int): Context {
        if (name in effects) return Context.EFFECT
        if (name in stateCalculations) return Context.DEFERRED
        val argumentName = argument.getArgumentName()?.asName?.asString()
        val candidates = target?.functions.orEmpty().mapNotNull { function ->
            when {
                argumentName != null -> function.valueParameters.firstOrNull { it.name == argumentName }
                argument is KtLambdaArgument -> function.valueParameters.lastOrNull()
                else -> function.valueParameters.getOrNull(position)
            }
        }
        if (candidates.isNotEmpty()) {
            val contexts = candidates.map { if (index.composableParameter(it)) Context.COMPOSITION else Context.CALLBACK }.distinct()
            return contexts.singleOrNull() ?: Context.UNKNOWN_LAMBDA
        }
        if (argumentName != null && argumentName.startsWith("on") && argumentName.getOrNull(2)?.isUpperCase() == true) {
            return Context.CALLBACK
        }
        if (target != null && (argument is KtLambdaArgument || argumentName in knownSlots)) return Context.COMPOSITION
        return Context.UNKNOWN_LAMBDA
    }

    private fun nestedContext(scope: Scope, candidate: Context): Context =
        if (scope.context == Context.COMPOSITION) candidate else scope.context

    private fun scanChildren(parent: PsiElement, scope: Scope) {
        for (child in parent.children) {
            if (child is KtExpression) walk(child, scope) else scanChildren(child, scope)
        }
    }

    private fun nextId() = "d${++nextDecision}"

    private fun branch(id: String, ordinal: Int, label: String, condition: Condition, scope: Scope, body: KtExpression?) =
        Branch("$id.b${ordinal + 1}", label, condition, all(scope.path, condition), body?.let(index::point))

    private fun addDecision(
        id: String,
        kind: DecisionKind,
        expression: KtExpression,
        scope: Scope,
        branches: List<Branch>,
        subject: String? = null,
    ) {
        decisions += Decision(
            id, kind, index.point(expression), expression.text, scope.context, subject, scope.renderArgumentOf, branches,
        )
    }

    private fun addBinding(property: KtProperty, initializer: KtExpression, scope: Scope) {
        val name = property.name ?: return
        val type = property.typeReference
        bindings += Binding(name, initializer.text, type?.text, index.modelTypes(type), index.point(property), scope.context)
    }

    private fun join(incoming: Condition, exits: List<Pair<Condition, Condition>>): Condition =
        if (exits.all { (branch, continuation) -> branch == continuation }) incoming else any(exits.map { it.second })

    private companion object {
        val effects = setOf("LaunchedEffect", "DisposableEffect", "SideEffect", "produceState")
        val stateCalculations = setOf("remember", "rememberSaveable", "derivedStateOf")
        val knownSlots = setOf("content", "label", "icon", "title", "text", "confirmButton", "dismissButton")
    }
}
