package zyn

import org.eclipse.aether.RepositorySystem
import org.eclipse.aether.RepositorySystemSession
import org.eclipse.aether.artifact.DefaultArtifact
import org.eclipse.aether.collection.CollectRequest
import org.eclipse.aether.graph.DependencyNode
import org.eclipse.aether.repository.RemoteRepository
import org.eclipse.aether.repository.RepositoryPolicy
import org.eclipse.aether.resolution.ArtifactRequest
import org.eclipse.aether.resolution.DependencyRequest
import org.eclipse.aether.supplier.RepositorySystemSupplier
import org.eclipse.aether.supplier.SessionBuilderSupplier
import org.eclipse.aether.transfer.AbstractTransferListener
import org.eclipse.aether.transfer.TransferEvent
import org.eclipse.aether.util.repository.JreProxySelector
import java.io.File
import java.security.MessageDigest
import org.eclipse.aether.graph.Dependency as MavenDependency

/** A resolved Maven artifact (a jar), as kept in zyn.lock. [path] is relative to the local repository. */
data class LockedArtifact(val id: String, val scope: String, val size: Long, val sha256: String, val path: String)

/**
 * Resolves Maven dependencies with Apache Maven Resolver, the library Maven itself uses: transitive
 * dependencies, parent POMs, BOMs, version conflicts (nearest wins) and scopes work as in Maven.
 * Downloads are kept in ~/.zyn/maven (or $ZYN_HOME/maven), shared by all projects.
 */
object Maven {
    fun localRepository(): File = File(zynHome(), "maven")

    /** Maven's scope for each kind of dependency. */
    fun scopeOf(kind: DependencyKind) = when (kind) {
        DependencyKind.IMPLEMENTATION -> "compile"
        DependencyKind.COMPILE_ONLY -> "provided"
        DependencyKind.TEST_IMPLEMENTATION -> "test"
    }

    class Resolution(val artifacts: List<LockedArtifact>, val root: DependencyNode)

    private class Session(val system: RepositorySystem, val session: RepositorySystemSession, val repositories: List<RemoteRepository>) : AutoCloseable {
        override fun close() {
            (session as? AutoCloseable)?.close()
            system.shutdown()
        }
    }

    private fun open(project: Project, offline: Boolean, update: Boolean, log: (String) -> Unit): Session {
        val system = RepositorySystemSupplier().get()
        val builder = SessionBuilderSupplier(system).get()
            .withLocalRepositoryBaseDirectories(localRepository().toPath())
            .setSystemProperties(System.getProperties())
            .setProxySelector(JreProxySelector())
            .setOffline(offline)
            // Only build.zyn says where libraries come from: repositories that POMs declare (and Maven Central,
            // from Maven's built-in POM) aren't used, as in Gradle. It's safer, and predictable.
            .setIgnoreArtifactDescriptorRepositories(true)
            // A missing or broken POM is an error, not a library without dependencies: zyn.lock must be complete
            .setArtifactDescriptorPolicy(org.eclipse.aether.util.repository.SimpleArtifactDescriptorPolicy(false, false))
            .setConfigProperty("aether.transport.http.userAgent", "Zyn/$ZYN_VERSION")
            .setTransferListener(object : AbstractTransferListener() {
                override fun transferSucceeded(event: TransferEvent) {
                    val name = event.resource.resourceName
                    if (event.requestType != TransferEvent.RequestType.GET || !name.endsWith(".jar")) return
                    log("  Downloaded ${name.substringAfterLast('/')} (${sizeText(event.transferredBytes)})")
                }
            })
        if (update) builder.setUpdatePolicy(RepositoryPolicy.UPDATE_POLICY_ALWAYS)
        val session = builder.build()
        val repositories = system.newResolutionRepositories(session, project.repositories.map {
            RemoteRepository.Builder(it.name, "default", it.url).build()
        })
        return Session(system, session, repositories)
    }

    /** Resolves every Maven dependency of [project], with what they depend on. */
    fun resolve(project: Project, offline: Boolean = false, update: Boolean = false, log: (String) -> Unit = {}): Resolution {
        val roots = project.dependencies.filter { it.coordinates != null }
        open(project, offline, update, log).use { s ->
            val collect = CollectRequest()
            collect.repositories = s.repositories
            collect.dependencies = roots.map { d ->
                val c = d.coordinates!!
                val exact = if (c.version.endsWith("+")) c.copy(version = newestMatching(s, d, offline)) else c
                MavenDependency(DefaultArtifact(artifactId(exact)), scopeOf(d.kind))
            }
            val result = try {
                s.system.resolveDependencies(s.session, DependencyRequest(collect, null))
            } catch (e: org.eclipse.aether.RepositoryException) {
                throw ZynError("Dependency error", explain(e, offline), positionOf(e, roots))
            }
            val artifacts = result.artifactResults.filter { it.isResolved && it.artifact.extension == "jar" }.map { r ->
                val file = r.artifact.path.toFile()
                LockedArtifact(
                    id = r.artifact.toString(),
                    scope = r.request.dependencyNode?.dependency?.scope?.ifEmpty { "compile" } ?: "compile",
                    size = file.length(),
                    sha256 = sha256(file),
                    path = file.relativeToOrNull(localRepository())?.invariantSeparatorsPath ?: file.path,
                )
            }
            return Resolution(artifacts, result.root)
        }
    }

    /**
     * A Gradle-style version: "26.3.build.+" is the newest version starting with "26.3.build.", and "+" the newest
     * of all (Paper's docs, for example, write versions like this). Maven has no such versions, so the
     * repositories' version lists are read, and the newest match (by Maven's ordering) is used. zyn.lock then
     * keeps it until `zyn deps --update`.
     */
    private fun newestMatching(s: Session, d: Dependency, offline: Boolean): String {
        val c = d.coordinates!!
        val prefix = c.version.removeSuffix("+")
        val request = org.eclipse.aether.resolution.VersionRangeRequest(
            DefaultArtifact("${c.group}:${c.artifact}:[0,)"), s.repositories, null,
        )
        val versions = try {
            s.system.resolveVersionRange(s.session, request).versions.map { it.toString() }
        } catch (e: org.eclipse.aether.RepositoryException) {
            throw ZynError("Dependency error", explain(e, offline), d.pos)
        }
        return versions.lastOrNull { it.startsWith(prefix) && !it.endsWith("-SNAPSHOT") }
            ?: versions.lastOrNull { it.startsWith(prefix) }
            ?: throw ZynError(
                "Dependency error",
                if (versions.isEmpty()) "Couldn't find any version of ${c.group}:${c.artifact} in ${s.repositories.joinToString { it.url }}. " +
                    "Check the name, and that build.zyn lists the repository that has it."
                else "No version of ${c.group}:${c.artifact} starts with '$prefix'. The newest are: ${versions.takeLast(5).reversed().joinToString()}",
                d.pos,
            )
    }

    /** Downloads locked artifacts that aren't in the local repository (on a new computer, say). */
    fun fetch(project: Project, missing: List<LockedArtifact>, offline: Boolean, log: (String) -> Unit) {
        open(project, offline, false, log).use { s ->
            val requests = missing.map { ArtifactRequest(DefaultArtifact(it.id), s.repositories, null) }
            try {
                s.system.resolveArtifacts(s.session, requests)
            } catch (e: org.eclipse.aether.RepositoryException) {
                throw ZynError("Dependency error", explain(e, offline), null)
            }
        }
    }

    private fun artifactId(c: Coordinates) =
        if (c.classifier == null) "${c.group}:${c.artifact}:${c.version}" else "${c.group}:${c.artifact}:jar:${c.classifier}:${c.version}"

    /** Maven's error, without its long chain of causes. */
    private fun explain(e: Exception, offline: Boolean): String {
        val messages = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.toList()
        val main = messages.firstOrNull { "Could not find artifact" in it || "not found" in it }
            ?: messages.lastOrNull { it.isNotBlank() } ?: e.toString()
        val text = main.lines().first().replace(Regex("""\s*->\s*\[Help.*"""), "").trim()
        val hint = when {
            "429" in text -> "\n(The repository is refusing requests right now because there were too many. Try again in a minute.)"
            offline -> "\n(Zyn is offline: it can only use what was downloaded before)"
            "Could not find" in text || "not found" in text -> "\nCheck the name and version, and that build.zyn lists the repository that has it."
            else -> ""
        }
        return "Couldn't get the dependencies: $text$hint"
    }

    /** The dependency of build.zyn an error is about, if its message names one. */
    private fun positionOf(e: Exception, roots: List<Dependency>): Pos? {
        val text = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString("\n")
        return roots.firstOrNull { "${it.coordinates!!.group}:${it.coordinates.artifact}" in text }?.pos ?: roots.firstOrNull()?.pos
    }

    fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                md.update(buffer, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    fun sizeText(bytes: Long): String = when {
        bytes >= 1 shl 20 -> "%.1f MB".format(bytes / 1048576.0)
        bytes >= 1 shl 10 -> "${bytes / 1024} KB"
        else -> "$bytes bytes"
    }

    /** The dependency tree under [roots], like `gradle dependencies`: one line per library. */
    fun tree(roots: List<DependencyNode>): String {
        val sb = StringBuilder()
        fun walk(node: DependencyNode, prefix: String, last: Boolean) {
            val d = node.dependency ?: return
            val a = d.artifact
            sb.append(prefix).append(if (last) "\\--- " else "+--- ").append("${a.groupId}:${a.artifactId}:${a.version}")
                .append(if (a.classifier.isNotEmpty()) " (${a.classifier})" else "").append('\n')
            val children = node.children
            children.forEachIndexed { i, c -> walk(c, prefix + if (last) "     " else "|    ", i == children.size - 1) }
        }
        roots.forEachIndexed { i, c -> walk(c, "", i == roots.size - 1) }
        return sb.toString()
    }
}
