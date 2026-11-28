package dev.composestate.analyzer

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json

private val json = Json {
    prettyPrint = true
    encodeDefaults = true
}

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help")) || args.contentEquals(arrayOf("-h"))) {
        println(usage)
        return
    }

    try {
        val options = parseOptions(args.toList())
        val report = KotlinAnalyzer().analyze(options.source, options.entries)
        val found = report.composables.flatMap { listOf(it.qualifiedName, it.name) }.toSet()
        val missing = options.entries - found
        require(missing.isEmpty()) { "Composable entry not found: ${missing.joinToString()}" }
        val output = json.encodeToString(report) + "\n"
        if (options.output == null) {
            print(output)
        } else {
            Files.writeString(options.output, output)
        }
    } catch (error: IllegalArgumentException) {
        System.err.println(error.message)
        System.err.println(usage)
        exitProcess(2)
    } catch (error: IOException) {
        System.err.println("I/O error: ${error.message}")
        exitProcess(1)
    }
}

private data class Options(val source: Path, val entries: Set<String>, val output: Path?)

private fun parseOptions(args: List<String>): Options {
    require(args.size >= 2 && args.first() == "analyze" && !args[1].startsWith("--")) {
        "Specify a Kotlin file or source tree."
    }
    val operands = args.drop(2)
    require(operands.size % 2 == 0) { "Every option needs a value." }
    val entries = linkedSetOf<String>()
    var output: Path? = null
    for ((option, value) in operands.chunked(2)) {
        require(value.isNotBlank() && !value.startsWith("--")) { "Invalid value for $option." }
        when (option) {
            "--entry" -> entries += value
            "--output" -> {
                require(output == null) { "--output can be specified once." }
                output = Path(value)
            }
            else -> throw IllegalArgumentException("Unknown option: $option")
        }
    }
    return Options(Path(args[1]), entries, output)
}

private val usage = """
    Usage: compose-state-analyzer analyze <file-or-directory> [--entry <name>]... [--output <report.json>]
           compose-state-analyzer --help
""".trimIndent()
