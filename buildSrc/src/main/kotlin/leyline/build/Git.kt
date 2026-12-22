package leyline.build

import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import javax.inject.Inject

/**
 * Removes the `GIT_*` variables. A Git hook, or the shell that started the Gradle
 * daemon, can set `GIT_DIR` and friends, which override the directory git runs in.
 */
fun MutableMap<String, *>.removeGitVariables() {
    keys.removeIf { it.startsWith("GIT_") }
}

/** Standard output of git run in [Parameters.directory], free of the caller's `GIT_*` variables. */
abstract class GitOutput : ValueSource<String, GitOutput.Parameters> {
    interface Parameters : ValueSourceParameters {
        val directory: DirectoryProperty
        val arguments: ListProperty<String>
    }

    @get:Inject
    abstract val execOperations: ExecOperations

    override fun obtain(): String {
        val output = ByteArrayOutputStream()
        execOperations.exec {
            workingDir(parameters.directory.get().asFile)
            commandLine(listOf("git") + parameters.arguments.get())
            environment.removeGitVariables()
            standardOutput = output
        }
        return output.toString(Charset.defaultCharset())
    }
}
