package dev.composestate.analyzer

import java.nio.file.Files
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KotlinAnalyzerTest {
    @get:Rule
    val workspace = TemporaryFolder()

    @Test
    fun indexesComposeImportsAndSourceModelsAcrossModules() {
        write("shared/src/commonMain/kotlin/State.kt", """
            package example.state

            sealed interface CatalogState {
                data object Loading : CatalogState
                data class Content(val items: List<Item> = emptyList()) : CatalogState
            }

            data class Item(val mode: DisplayMode)
            enum class DisplayMode { GRID, LIST }
            typealias StateAlias = CatalogState
            typealias Render = androidx.compose.runtime.Composable
            annotation class Composable
        """)
        write("shared/src/commonMain/kotlin/Failure.kt", """
            package example.state
            data class Failure(val message: String?) : CatalogState
        """)
        write("app/src/commonMain/kotlin/Screen.kt", """
            package example.ui
            import androidx.compose.runtime.Composable as Compose
            import androidx.compose.ui.tooling.preview.Preview
            import example.state.StateAlias as State
            import example.state.Composable
            import example.state.Render

            @Compose fun Catalog(state: State, pageSize: Int = 20, actions: List<() -> Unit>, onRetry: () -> Unit = {}) {}
            @Render @Preview fun CatalogPreview() {}
            @Composable fun NotAComposeFunction() {}
        """)
        write("app/build/generated/Ignored.kt", """
            import androidx.compose.runtime.Composable
            @Composable fun Ignored() {}
        """)

        val report = analyze()

        assertEquals(3, report.sourceFiles)
        assertEquals(listOf("Catalog", "CatalogPreview"), report.composables.map { it.name })
        assertTrue(report.composables.last().preview)
        val catalog = report.composables.first()
        assertEquals("example.ui.Catalog", catalog.qualifiedName)
        assertEquals("app/src/commonMain/kotlin/Screen.kt", catalog.source.file)
        assertEquals(listOf("example.state.CatalogState"), catalog.parameters.first().modelTypes)
        assertEquals("20", catalog.parameters[1].defaultValue)
        assertFalse(catalog.parameters[2].function)
        assertTrue(catalog.parameters.last().function)
        assertTrue(report.diagnostics.isEmpty())
        val models = report.models.associateBy { it.qualifiedName }
        val state = models.getValue("example.state.CatalogState")
        assertEquals(ModelKind.SEALED_INTERFACE, state.kind)
        assertEquals(
            listOf("example.state.CatalogState.Content", "example.state.CatalogState.Loading", "example.state.Failure"),
            state.variants,
        )
        assertEquals(ModelKind.DATA_OBJECT, models.getValue("example.state.CatalogState.Loading").kind)
        assertEquals(listOf("GRID", "LIST"), models.getValue("example.state.DisplayMode").enumEntries)
        assertEquals("emptyList()", models.getValue("example.state.CatalogState.Content").members.single().value)
        assertEquals(listOf("Catalog"), analyze("example.ui.Catalog").composables.map { it.name })
    }

    @Test
    fun modelsNullEmptyAndOrderedNestedBranches() {
        write("Screen.kt", """
            import androidx.compose.runtime.*
            import androidx.compose.material3.Text
            @Composable fun Search(loading: Boolean, error: String?, items: List<String>) {
                if (loading) Text("Loading")
                else if (error != null && items.isEmpty()) Text("Error")
                else if (items.size >= 2) Text("Many")
                else Text("Ready")
            }
        """)

        val screen = analyze().composables.single()
        val first = Condition.Predicate(Operator.BOOLEAN, "loading")
        val error = Condition.Predicate(Operator.IS_NULL, "error")
        val empty = Condition.Predicate(Operator.IS_EMPTY, "items")
        val threshold = Condition.Predicate(Operator.GTE, "items.size", "2")
        assertEquals(listOf(DecisionKind.IF, DecisionKind.IF, DecisionKind.IF), screen.decisions.map { it.kind })
        assertEquals(all(not(first), not(error), empty), screen.decisions[1].branches.first().path)
        assertEquals(all(not(first), not(all(not(error), empty)), threshold), screen.decisions[2].branches.first().path)
        assertEquals(4, screen.renderCalls.size)
        val errorCall = screen.renderCalls[1]
        assertEquals(screen.decisions[1].branches.first().path, errorCall.path)
        assertEquals(listOf(screen.decisions[0].branches.last().id, screen.decisions[1].branches.first().id), errorCall.branches)
    }

    @Test
    fun modelsSubjectWhenWithRangesMultipleLabelsAndGuard() {
        write("Screen.kt", """
            import androidx.compose.runtime.Composable
            import androidx.compose.material3.Text
            @Composable fun Screen(state: Any?, open: Boolean) {
                when (val current = state) {
                    null -> Text("none")
                    1, 2 -> Text("one or two")
                    in 3..5 -> Text("range")
                    is String if open -> Text("word")
                    else -> Text("other")
                }
            }
        """)

        val screen = analyze().composables.single()
        val decision = screen.decisions.single()
        val nullMatch = Condition.Predicate(Operator.IS_NULL, "current")
        val alternatives = any(listOf(
            Condition.Predicate(Operator.EQ, "current", "1"),
            Condition.Predicate(Operator.EQ, "current", "2"),
        ))
        val range = Condition.Predicate(Operator.IN, "current", "3..5")
        val guardedType = all(Condition.Predicate(Operator.IS_TYPE, "current", "String"), Condition.Predicate(Operator.BOOLEAN, "open"))
        assertEquals("state", screen.bindings.single().expression)
        assertEquals("current", decision.subject)
        assertEquals(listOf(nullMatch, alternatives, range, guardedType, always), decision.branches.map { it.condition })
        assertEquals(
            all(not(nullMatch), not(alternatives), not(range), not(guardedType)),
            decision.branches.last().path,
        )
    }

    @Test
    fun separatesRenderArgumentsCallbacksAndEffects() {
        write("Screen.kt", """
            import androidx.compose.runtime.Composable
            import androidx.compose.runtime.LaunchedEffect
            import androidx.compose.material3.Button
            import androidx.compose.material3.Text

            @Composable fun Shell(content: @Composable () -> Unit, onAction: () -> Unit) { content() }
            @Composable fun Screen(ready: Boolean, message: String?) {
                Shell(
                    content = { Text(if (ready) "ready" else "wait") },
                    onAction = { if (ready) println(message) },
                )
                Button(onClick = { if (ready) println(message) }) { Text(message?.trim() ?: "unknown") }
                LaunchedEffect(ready) { if (!ready) println("effect") }
            }
        """)

        val screen = analyze("Screen").composables.single()
        assertEquals(
            listOf(Context.COMPOSITION, Context.CALLBACK, Context.CALLBACK, Context.COMPOSITION, Context.COMPOSITION, Context.EFFECT),
            screen.decisions.map { it.context },
        )
        assertEquals("androidx.compose.material3.Text", screen.decisions.first().renderArgumentOf)
        assertEquals(setOf(DecisionKind.ELVIS, DecisionKind.SAFE_CALL), screen.decisions.drop(3).take(2).map { it.kind }.toSet())
        assertEquals(2, screen.renderCalls.count { it.target.endsWith(".Text") })
        assertFalse(screen.renderCalls.any { it.target.endsWith("println") })
    }

    @Test
    fun keepsUnknownPredicatesAndTracksReturnDominance() {
        write("Screen.kt", """
            import androidx.compose.runtime.Composable
            import androidx.compose.material3.Text
            data class LocalState(val items: List<String>) {
                val first: String? get() = items.firstOrNull()
            }

            @Composable fun Screen(blocked: Boolean) {
                val state: LocalState = LocalState(emptyList())
                if (blocked) return
                if (customRule(state)) Text("Allowed")
            }
        """)

        val report = analyze()
        val screen = report.composables.single()
        val pass = not(Condition.Predicate(Operator.BOOLEAN, "blocked"))
        val statement = screen.decisions[1]
        val condition = assertIs<Condition.Opaque>(statement.branches.first().condition)
        assertEquals("customRule(state)", condition.expression)
        assertNull(statement.branches.last().source)
        assertEquals(all(pass, condition), screen.renderCalls.single().path)
        val state = report.models.single()
        assertEquals(ModelKind.DATA_CLASS, state.kind)
        assertEquals("items.firstOrNull()", state.members.single { it.name == "first" }.getter)
    }

    @Test
    fun reportsParseErrorsAndLeavesAnExplicitWhenFallthrough() {
        write("Render.kt", """
            @androidx.compose.runtime.Composable
            fun Notice(message: String?) {
                when {
                    message.isNullOrBlank() -> Unit
                }
            }
        """)
        write("Broken.kt", "fun incomplete(")
        val report = analyze()
        val branch = report.composables.single().decisions.single().branches.last()
        assertEquals("unmatched", branch.label)
        assertEquals(not(Condition.Predicate(Operator.IS_NULL_OR_BLANK, "message")), branch.path)
        assertTrue(report.diagnostics.any { it.source.file == "Broken.kt" })
    }

    private fun write(relative: String, code: String) {
        val file = workspace.root.toPath().resolve(relative)
        Files.createDirectories(file.parent)
        Files.writeString(file, code.trimIndent())
    }

    private fun analyze(vararg entries: String): AnalysisReport =
        KotlinAnalyzer().analyze(workspace.root.toPath(), entries.toSet())
}
