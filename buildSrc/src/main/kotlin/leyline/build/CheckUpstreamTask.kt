package leyline.build

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

/**
 * Fails the build when the Forge jars in `forge/.m2-local` were not built from the
 * pinned `forge` checkout and its local changes. `gradle/scripts/forge-jars.sh`
 * owns the rule; the `just` recipes call it too, to link or install the jars first.
 */
abstract class CheckUpstreamTask : DefaultTask() {
    @get:Input
    abstract val rootDir: Property<String>

    init {
        outputs.upToDateWhen { false }
    }

    @TaskAction
    fun check() {
        val root = rootDir.get()
        val proc = ProcessBuilder("$root/gradle/scripts/forge-jars.sh", root, "check")
            .redirectErrorStream(true)
            .also {
                // A Gradle daemon inherits env from whichever shell started it;
                // if GIT_DIR / GIT_WORK_TREE are set (common in worktree shells)
                // they override `-C` and make git look at the wrong repo.
                it.environment().keys.removeIf { k -> k.startsWith("GIT_") }
            }
            .start()
        val output = proc.inputStream.bufferedReader().readText().trim()
        if (proc.waitFor() != 0) {
            throw GradleException(output)
        }
    }
}
