package dev.composestate.analyzer

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class AnalysisReport(
    val sourceFiles: Int,
    val composables: List<Composable>,
    val models: List<StateModel>,
    val diagnostics: List<Diagnostic>,
    val schemaVersion: Int = 1,
)

@Serializable
data class SourcePoint(val file: String, val line: Int, val column: Int)

@Serializable
data class Diagnostic(val source: SourcePoint, val message: String)

@Serializable
data class Composable(
    val name: String,
    val qualifiedName: String,
    val source: SourcePoint,
    val preview: Boolean,
    val parameters: List<Parameter>,
    val receiverType: String?,
    val receiverModelTypes: List<String>,
    val bindings: List<Binding>,
    val decisions: List<Decision>,
    val renderCalls: List<RenderCall>,
)

@Serializable
data class Parameter(
    val name: String,
    val type: String?,
    val defaultValue: String?,
    val function: Boolean,
    val modelTypes: List<String>,
)

@Serializable
data class Binding(
    val name: String,
    val expression: String,
    val type: String?,
    val modelTypes: List<String>,
    val source: SourcePoint,
    val context: Context,
)

@Serializable
enum class ModelKind { DATA_CLASS, SEALED_CLASS, SEALED_INTERFACE, ENUM, DATA_OBJECT, OBJECT, CLASS, INTERFACE }

@Serializable
data class StateModel(
    val qualifiedName: String,
    val kind: ModelKind,
    val source: SourcePoint,
    val members: List<StateMember>,
    val variants: List<String>,
    val enumEntries: List<String>,
)

@Serializable
data class StateMember(
    val name: String,
    val type: String?,
    val value: String?,
    val getter: String?,
    val modelTypes: List<String>,
)

@Serializable
enum class DecisionKind { IF, WHEN, SAFE_CALL, ELVIS }

@Serializable
enum class Context { COMPOSITION, CALLBACK, EFFECT, UNKNOWN_LAMBDA, DEFERRED }

@Serializable
data class Decision(
    val id: String,
    val kind: DecisionKind,
    val source: SourcePoint,
    val expression: String,
    val context: Context,
    val subject: String? = null,
    val renderArgumentOf: String? = null,
    val branches: List<Branch>,
)

@Serializable
data class Branch(
    val id: String,
    val label: String,
    val condition: Condition,
    val path: Condition,
    val source: SourcePoint?,
)

@Serializable
data class RenderCall(
    val target: String,
    val source: SourcePoint,
    val path: Condition,
    val branches: List<String>,
)

@Serializable
sealed interface Condition {
    @Serializable @SerialName("constant")
    data class Constant(val value: Boolean) : Condition

    @Serializable @SerialName("all")
    data class All(val terms: List<Condition>) : Condition

    @Serializable @SerialName("any")
    data class AnyOf(val terms: List<Condition>) : Condition

    @Serializable @SerialName("not")
    data class Not(val term: Condition) : Condition

    @Serializable @SerialName("predicate")
    data class Predicate(val operator: Operator, val left: String, val right: String? = null) : Condition

    @Serializable @SerialName("opaque")
    data class Opaque(val expression: String, val reason: String) : Condition
}

@Serializable
enum class Operator {
    BOOLEAN, EQ, IDENTITY, LT, LTE, GT, GTE, IS_NULL, IS_TYPE, IN,
    IS_EMPTY, IS_BLANK, IS_NULL_OR_EMPTY, IS_NULL_OR_BLANK,
}
