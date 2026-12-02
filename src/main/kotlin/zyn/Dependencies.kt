package zyn

import java.io.File
import java.security.MessageDigest

/**
 * The jars a project uses, for each purpose:
 *
 * | Kind               | compile | run | test | bundled in the jar |
 * |--------------------|---------|-----|------|--------------------|
 * | implementation     | yes     | yes | yes  | yes                |
 * | compileOnly        | yes     | no  | yes  | no                 |
 * | testImplementation | no      | no  | yes  | no                 |
 *
 * What implementation and compileOnly libraries depend on comes along, with Maven's rules.
 */
class Classpaths(val compile: List<File>, val runtime: List<File>, val test: List<File>) {
    /** What `zyn build` puts in the jar: the same as what the program runs with. */
    val bundle get() = runtime
}

/** Finds the jars of a project's dependencies: local files, and Maven artifacts with what they depend on. */
object Dependencies {
    /**
     * The project's classpaths. Maven dependencies come from zyn.lock while it's up to date with build.zyn,
     * so nothing is resolved (or downloaded) again; otherwise they're resolved, and zyn.lock is written.
     */
    fun classpaths(project: Project, offline: Boolean = false, update: Boolean = false, log: (String) -> Unit = {}): Classpaths {
        val local = mutableMapOf<DependencyKind, MutableList<File>>()
        for (d in project.dependencies) {
            val paths = d.files ?: continue
            for (path in paths) {
                val (files, missing) = expandClasspath(path, project.dir)
                missing.firstOrNull()?.let { throw ZynError("Build file error", "Not found: ${it.path}", d.pos) }
                local.getOrPut(d.kind) { mutableListOf() } += files
            }
        }
        val maven = mavenArtifacts(project, offline, update, log)
        fun of(kinds: List<DependencyKind>, scopes: Set<String>) =
            (kinds.flatMap { local[it].orEmpty() } + maven.filter { it.scope in scopes }.map { File(Maven.localRepository(), it.path) }).distinct()
        return Classpaths(
            compile = of(listOf(DependencyKind.IMPLEMENTATION, DependencyKind.COMPILE_ONLY), setOf("compile", "provided", "system")),
            runtime = of(listOf(DependencyKind.IMPLEMENTATION), setOf("compile", "runtime")),
            test = of(DependencyKind.entries, setOf("compile", "provided", "system", "runtime", "test")),
        )
    }

    /** The project's Maven artifacts: from zyn.lock if it's up to date, or resolved (and locked) now. */
    fun mavenArtifacts(project: Project, offline: Boolean, update: Boolean, log: (String) -> Unit): List<LockedArtifact> {
        if (project.dependencies.none { it.coordinates != null }) {
            if (project.lockFile.isFile) project.lockFile.delete()
            return emptyList()
        }
        val key = inputKey(project)
        val lock = if (update) null else Lock.read(project.lockFile)
        if (lock != null && lock.key == key) {
            val missing = lock.artifacts.filter { val f = File(Maven.localRepository(), it.path); !f.isFile || f.length() != it.size }
            if (missing.isNotEmpty()) {
                log("Downloading ${missing.size} locked ${if (missing.size == 1) "library" else "libraries"} of ${project.name}...")
                Maven.fetch(project, missing, offline, log)
                for (a in missing) {
                    val f = File(Maven.localRepository(), a.path)
                    if (!f.isFile || Maven.sha256(f) != a.sha256) {
                        throw ZynError("Dependency error", "${a.id} isn't what zyn.lock says it should be (its SHA-256 differs). " +
                            "If the library really changed, run 'zyn deps --update'.", null)
                    }
                }
            }
            return lock.artifacts
        }
        log("Resolving the dependencies of ${project.name}...")
        val resolution = Maven.resolve(project, offline, update, log)
        Lock(key, resolution.artifacts).write(project.lockFile)
        return resolution.artifacts
    }

    /** What zyn.lock depends on: the repositories and Maven dependencies of build.zyn. */
    fun inputKey(project: Project): String {
        val text = project.repositories.joinToString("\n") { "repository ${it.url}" } + "\n" +
            project.dependencies.filter { it.coordinates != null }.joinToString("\n") { "${it.kind.word} ${it.coordinates}" }
        return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/**
 * zyn.lock: the exact Maven artifacts a project uses, so every build uses the same ones, and nothing
 * has to be resolved again until build.zyn changes. Each line: id, scope, size, SHA-256, path.
 */
class Lock(val key: String, val artifacts: List<LockedArtifact>) {
    fun write(file: File) {
        val text = buildString {
            append("# zyn.lock: the exact versions of this project's Maven dependencies. Made by Zyn: commit it, but don't edit it.\n")
            append("# 'zyn deps' shows them as a tree; 'zyn deps --update' resolves them again.\n")
            append("inputs $key\n")
            for (a in artifacts) append("${a.id} ${a.scope} ${a.size} ${a.sha256} ${a.path}\n")
        }
        if (!file.isFile || file.readText() != text) file.writeText(text)
    }

    companion object {
        fun read(file: File): Lock? {
            if (!file.isFile) return null
            var key: String? = null
            val artifacts = mutableListOf<LockedArtifact>()
            for (line in file.readLines()) {
                if (line.isBlank() || line.startsWith("#")) continue
                val parts = line.trim().split(' ')
                if (parts[0] == "inputs" && parts.size == 2) { key = parts[1]; continue }
                if (parts.size != 5) return null
                artifacts += LockedArtifact(parts[0], parts[1], parts[2].toLongOrNull() ?: return null, parts[3], parts[4])
            }
            return Lock(key ?: return null, artifacts)
        }
    }
}
