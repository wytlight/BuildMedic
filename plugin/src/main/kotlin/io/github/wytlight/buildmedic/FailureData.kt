package io.github.wytlight.buildmedic

import com.intellij.openapi.diagnostic.Logger
import org.gradle.tooling.model.build.BuildEnvironment
import org.jetbrains.plugins.gradle.issue.GradleIssueData
import java.nio.file.Path

/**
 * The parts of Studio's failure report that BuildMedic needs, read by method name. GradleIssueData is a class in
 * 2026.1 and an interface from 2026.2, so a normal call built against one crashes on the other. Once 2026.1 is no
 * longer supported, replace this with plain calls to projectRoot, failure and buildEnvironment.
 */
internal class FailureData(data: GradleIssueData) {
    private val type = GradleIssueData::class.java

    val projectDir: Path? = read(type, data, "getProjectRoot") as? Path
        ?: (read(type, data, "getProjectPath") as? String)?.let(Path::of)

    val jvmArguments: List<String> =
        (read(type, data, "getBuildEnvironment") as? BuildEnvironment)?.java?.jvmArguments.orEmpty()

    /** One "exception class: message" line per cause, outermost first. */
    val text: String = run {
        // 2026.2's getError() can turn "OutOfMemoryError: Java heap space" into a plain RuntimeException, so prefer getFailure().
        val failure = read(type, data, "getFailure")
        if (failure != null) failureLines(type.getMethod("getFailure").returnType, failure)
        else generateSequence(read(type, data, "getError") as? Throwable) { it.cause }.take(MAX_CAUSES).map { it.toString() }.toList()
    }.joinToString("\n")

    private fun failureLines(failureType: Class<*>, root: Any): List<String> {
        val lines = mutableListOf<String>()
        val queue = ArrayDeque(listOf(root))
        while (queue.isNotEmpty() && lines.size < MAX_CAUSES) {
            val f = queue.removeFirst()
            lines += listOfNotNull(read(failureType, f, "getClassName"), read(failureType, f, "getMessageOrDescription")).joinToString(": ")
            (read(failureType, f, "getCauses") as? List<*>)?.filterNotNullTo(queue)
        }
        return lines
    }

    private companion object {
        const val MAX_CAUSES = 30

        /** Null when this Studio version doesn't have [getter]. */
        fun read(type: Class<*>, target: Any, getter: String): Any? {
            val method = type.methods.firstOrNull { it.name == getter && it.parameterCount == 0 } ?: return null
            return runCatching { method.invoke(target) }
                .onFailure { Logger.getInstance("BuildMedic").warn("BuildMedic couldn't read $getter", it) }.getOrNull()
        }
    }
}
