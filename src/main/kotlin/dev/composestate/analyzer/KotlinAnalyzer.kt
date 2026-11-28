package dev.composestate.analyzer

import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.cli.jvm.compiler.EnvironmentConfigFiles
import org.jetbrains.kotlin.cli.jvm.compiler.KotlinCoreEnvironment
import org.jetbrains.kotlin.com.intellij.openapi.util.Disposer
import org.jetbrains.kotlin.com.intellij.psi.PsiElement
import org.jetbrains.kotlin.com.intellij.psi.PsiErrorElement
import org.jetbrains.kotlin.com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtPsiFactory

class KotlinAnalyzer {
    @OptIn(K1Deprecation::class)
    fun analyze(source: Path, entries: Set<String> = emptySet()): AnalysisReport {
        val root = source.toAbsolutePath().normalize()
        val paths = kotlinFiles(root)
        val base = if (Files.isDirectory(root)) root else root.parent
        val disposable = Disposer.newDisposable()
        try {
            val environment = KotlinCoreEnvironment.createForProduction(
                disposable,
                CompilerConfiguration(),
                EnvironmentConfigFiles.JVM_CONFIG_FILES,
            )
            val factory = KtPsiFactory(environment.project, markGenerated = false)
            val files = paths.map { path ->
                val text = Files.readString(path).replace("\r\n", "\n").replace('\r', '\n')
                SourceFile(base.relativize(path).joinToString("/"), factory.createFile(path.fileName.toString(), text))
            }
            val index = SourceIndex(files)
            val composables = index.composables.mapNotNull { function ->
                val qualifiedName = index.qualifiedName(function)
                val name = function.name ?: return@mapNotNull null
                if (entries.isNotEmpty() && name !in entries && qualifiedName !in entries) return@mapNotNull null
                val body = BodyAnalyzer(index).analyze(function)
                Composable(
                    name,
                    qualifiedName,
                    index.point(function),
                    index.isPreview(function),
                    function.valueParameters.map(index::parameter),
                    function.receiverTypeReference?.text,
                    index.modelTypes(function.receiverTypeReference),
                    body.bindings,
                    body.decisions,
                    body.renderCalls,
                )
            }
            return AnalysisReport(
                sourceFiles = files.size,
                composables = composables,
                models = index.modelsFor(composables.flatMap { composable ->
                    composable.receiverModelTypes + composable.parameters.flatMap { it.modelTypes } +
                        composable.bindings.flatMap { it.modelTypes }
                }),
                diagnostics = files.flatMap { file ->
                    PsiTreeUtil.collectElementsOfType(file.psi, PsiErrorElement::class.java).map {
                        Diagnostic(file.point(it), it.errorDescription)
                    }
                },
            )
        } finally {
            Disposer.dispose(disposable)
        }
    }

    private fun kotlinFiles(root: Path): List<Path> {
        require(Files.exists(root)) { "Source does not exist: $root" }
        if (Files.isRegularFile(root)) {
            require(root.fileName.toString().endsWith(".kt")) { "Expected a .kt file: $root" }
            return listOf(root)
        }
        require(Files.isDirectory(root)) { "Expected a .kt file or directory: $root" }
        val result = mutableListOf<Path>()
        Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                val name = dir.fileName?.toString()
                return if (dir != root && (name?.startsWith('.') == true || name in ignoredDirectories)) {
                    FileVisitResult.SKIP_SUBTREE
                } else {
                    FileVisitResult.CONTINUE
                }
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && file.fileName.toString().endsWith(".kt")) result.add(file)
                return FileVisitResult.CONTINUE
            }
        })
        return result.sorted()
    }

    private companion object {
        val ignoredDirectories = setOf("build", "out", "node_modules")
    }
}

internal class SourceFile(private val path: String, val psi: KtFile) {
    private val lineStarts = buildList {
        add(0)
        psi.text.forEachIndexed { index, character -> if (character == '\n') add(index + 1) }
    }

    fun point(element: PsiElement): SourcePoint {
        val offset = element.textOffset
        val match = lineStarts.binarySearch(offset)
        val line = if (match >= 0) match else -match - 2
        return SourcePoint(path, line + 1, offset - lineStarts[line] + 1)
    }
}
