package zyn

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/*
 * The Zyn language server (`zyn lsp`): gives editors that speak the Language Server Protocol (VS Code,
 * Neovim, IntelliJ, Helix, ...) live errors, types on hover, go to definition, completion and an outline.
 *
 * It runs the real parser and type checker on every change, so editors see exactly what `zyn run` would.
 * Messages are JSON-RPC over stdin/stdout, each with a Content-Length header.
 */

/** Runs the server on [input]/[output] until the editor says exit. Returns the exit code. */
fun runLanguageServer(input: InputStream, output: OutputStream): Int {
    val out = BufferedOutputStream(output)
    val lock = Any()
    val server = LanguageServer(checkInBackground = true) { message ->
        val bytes = Json.write(message).toByteArray(Charsets.UTF_8)
        synchronized(lock) {
            out.write("Content-Length: ${bytes.size}\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.write(bytes)
            out.flush()
        }
    }
    val reader = BufferedInputStream(input)
    while (true) {
        var length = -1
        while (true) {
            val line = readHeaderLine(reader) ?: return 1
            if (line.isEmpty()) break
            if (line.startsWith("Content-Length:", ignoreCase = true)) length = line.substringAfter(':').trim().toInt()
        }
        if (length < 0) continue
        val body = reader.readNBytes(length)
        @Suppress("UNCHECKED_CAST")
        val message = try {
            Json.parse(String(body, Charsets.UTF_8)) as? Map<String, Any?>
        } catch (e: IllegalArgumentException) {
            null
        } ?: continue
        server.handle(message)
        server.exitCode?.let { return it }
    }
}

private fun readHeaderLine(input: InputStream): String? {
    val sb = StringBuilder()
    while (true) {
        val b = input.read()
        if (b < 0) return null
        if (b == '\n'.code) return sb.toString().trimEnd('\r')
        sb.append(b.toChar())
    }
}

/** What the server knows about one document: its text, and (if it parsed) its program and checker. */
private class Analysis(
    val uri: String,
    val text: String,
    val file: String,
    val baseDir: File?,
    val tokens: List<Token>?,
    val program: List<Stmt>?,
    val checker: Checker?,
    val diagnostics: List<ZynError>,
    val loader: ModuleLoader? = null,
) {
    /** Which declaration each name refers to, in this file and the files it imports. */
    val index: SymbolIndex by lazy {
        val c = checker ?: return@lazy SymbolIndex()
        SymbolIndex.build(
            program.orEmpty(), c, file, uri, baseDir,
            mapOf(file to text) + loader?.sources.orEmpty(),
            loader?.loaded.orEmpty().mapValues { it.value.program },
        )
    }

    /** Declarations and names in the program, found by position (line:col). */
    val nodes: Map<String, List<Any>> by lazy { program?.let { SourceIndex(it).byPos } ?: emptyMap() }
    val callees: Map<Expr, Call> by lazy { program?.let { SourceIndex(it).callees } ?: emptyMap() }
    val all: List<Any> by lazy { program?.let { SourceIndex(it).all } ?: emptyList() }
}

/** Walks a program and remembers every name-bearing node by its position. */
internal class SourceIndex(program: List<Stmt>) {
    val byPos = mutableMapOf<String, MutableList<Any>>()
    val callees = java.util.IdentityHashMap<Expr, Call>()
    val all = mutableListOf<Any>()

    private fun add(node: Any, pos: Pos) {
        byPos.getOrPut("${pos.line}:${pos.col}") { mutableListOf() } += node
        all += node
    }

    init {
        program.forEach(::stmt)
    }

    private fun block(b: Block) = b.statements.forEach(::stmt)

    private fun params(ps: List<Param>) = ps.forEach { p -> add(p, p.pos); p.default?.let(::expr) }

    private fun stmt(s: Stmt) {
        when (s) {
            is ExprStmt -> expr(s.expr)
            is LetStmt -> { add(s, s.pos); expr(s.value) }
            is AssignStmt -> { expr(s.target); expr(s.value) }
            is ReturnStmt -> s.value?.let(::expr)
            is WhileStmt -> { expr(s.condition); block(s.body) }
            is ForStmt -> { add(s, s.pos); expr(s.iterable); block(s.body) }
            is FnDecl -> { add(s, s.pos); params(s.params); block(s.body) }
            is ClassDecl -> {
                add(s, s.pos)
                params(s.params.map { it.param })
                s.supers.forEach { r -> r.args?.forEach(::expr); r.named.forEach { expr(it.second) } }
                s.members.forEach(::stmt)
            }
            is DataDecl -> { add(s, s.pos); params(s.fields) }
            is EnumDecl -> { add(s, s.pos); s.variants.forEach { v -> add(v, v.pos); v.fields?.let(::params) } }
            is TestDecl -> block(s.body)
            is InitBlock -> block(s.body)
            else -> {}
        }
    }

    private fun pattern(p: Pattern) {
        when (p) {
            is NamePattern -> add(p, p.pos)
            is ConstructorPattern -> p.args?.forEach(::pattern)
            else -> {}
        }
    }

    private fun expr(e: Expr) {
        when (e) {
            is Variable -> add(e, e.pos)
            is Get -> { add(e, e.pos); expr(e.obj) }
            is Call -> {
                callees[e.callee] = e
                expr(e.callee)
                e.args.forEach(::expr)
                e.named.forEach { expr(it.second) }
            }
            is Unary -> expr(e.operand)
            is Binary -> { expr(e.left); expr(e.right) }
            is StringTemplate -> e.parts.forEach { if (it is Expr) expr(it) }
            is Index -> { expr(e.obj); expr(e.index) }
            is RangeExpr -> { expr(e.start); expr(e.end) }
            is IfExpr -> { expr(e.condition); block(e.thenBlock); e.elseBlock?.let(::block) }
            is ListLit -> e.items.forEach(::expr)
            is MapLit -> e.entries.forEach { expr(it.first); expr(it.second) }
            is Lambda -> { e.params?.let(::params); block(e.body) }
            is MatchExpr -> {
                e.subject?.let(::expr)
                for (arm in e.arms) {
                    arm.pattern?.let(::pattern)
                    arm.condition?.let(::expr)
                    arm.guard?.let(::expr)
                    block(arm.body)
                }
            }
            is TryExpr -> expr(e.value)
            is IsExpr -> expr(e.value)
            else -> {}
        }
    }
}

/** Keyword completions that insert a whole construct: description and snippet ($1 is where the cursor goes). */
private val SNIPPETS = mapOf(
    "fn" to ("fn name(...) { }" to "fn \${1:name}(\$2) {\n    \$0\n}"),
    "class" to ("class Name(...) { }" to "class \${1:Name}(\$2) {\n    \$0\n}"),
    "test" to ("test \"...\" { }" to "test \"\${1:name}\" {\n    \$0\n}"),
    "for" to ("for item in items { }" to "for \${1:item} in \${2:items} {\n    \$0\n}"),
    "if" to ("if condition { }" to "if \${1:condition} {\n    \$0\n}"),
    "while" to ("while condition { }" to "while \${1:condition} {\n    \$0\n}"),
)

/** Semantic token types and modifiers the server uses (LSP's standard names, so themes color them). */
private val TOKEN_TYPES = listOf(
    "namespace", "type", "class", "enum", "interface", "struct", "typeParameter", "parameter", "variable", "property",
    "enumMember", "function", "method",
)
private val TOKEN_MODIFIERS = listOf("declaration", "readonly", "defaultLibrary")

/** Put at the cursor for completion: an identifier no one writes, so the node under the cursor can be found. */
private const val COMPLETION_MARKER = "zynCompletionMarker"

/**
 * The server. With [checkInBackground] (as `zyn lsp` runs it), edits only mark documents as changed: a background
 * thread checks them once typing pauses for [debounceMillis], the edited file first, then the open files that import
 * it, and drops work that newer edits made stale. Requests check their own document right away if it changed, so
 * answers are never stale. Without it (tests), every edit is checked before handle() returns.
 */
class LanguageServer(
    private val checkInBackground: Boolean = false,
    private val debounceMillis: Long = 150,
    /** Offer Java classes (the JDK's and the classpath's) in completions and imports. */
    private val javaClasses: Boolean = true,
    private val send: (Map<String, Any?>) -> Unit,
) {
    private val docs = LinkedHashMap<String, String>()
    private val analyses = mutableMapOf<String, Analysis>()
    private val lastGood = mutableMapOf<String, Analysis>()
    private val published = mutableMapOf<String, Set<String>>()
    private var classpath: List<File> = emptyList()
    private var root: File? = null
    private var shutdownRequested = false
    /** Projects (folders with a build.zyn) of open files, with their libraries. */
    private val projects = mutableMapOf<File, ProjectState>()
    /** Handling messages, background checks and finishing a dependency download take turns. */
    private val lock = java.lang.Object()
    private val background = mutableListOf<Thread>()

    /** Documents to check again. Insertion order: the edited one first. */
    private val dirty = LinkedHashSet<String>()
    /** Goes up with every edit, so a background check can tell its work went stale. */
    private var version = 0L
    private var worker: Thread? = null
    private var checking = false
    @Volatile private var stopped = false
    /** Projects (null: files outside projects) whose index the code lenses wait for, built in the background. */
    private val indexWanted = LinkedHashMap<File?, Project?>()
    /** The editor can be asked to request code lenses again (once the index they wait for is built). */
    private var codeLensRefresh = false
    private var nextRequestId = 1
    /** The last "N references" titles of each document's declarations, shown while the counts are worked out again. */
    private val lensTitles = mutableMapOf<String, Map<String, String>>()
    /** How many times the background built a project's index (for tests). */
    internal var indexBuilds = 0

    /** How many times each document was checked (for tests). */
    internal val checkCounts = mutableMapOf<String, Int>()

    /** Waits until every change has been checked (for tests, with background checks). */
    fun awaitIdle() {
        while (true) {
            synchronized(lock) { if (dirty.isEmpty() && indexWanted.isEmpty() && !checking) return }
            Thread.sleep(5)
        }
    }

    /**
     * A project as saved on disk: its build file, or the error in it, and its libraries. Maven libraries come
     * from zyn.lock right away; if they need resolving (or downloading), that happens in the background.
     */
    private class ProjectState(val dir: File, val project: Project?, val error: ZynError?, var classpath: List<File>, var dependencyError: ZynError? = null)

    /** Waits for dependency downloads to finish (for tests). */
    fun awaitBackground() {
        while (true) {
            val t = synchronized(lock) { background.firstOrNull { it.isAlive } } ?: return
            t.join()
        }
    }

    /** Set when the editor sends exit: 0 after a shutdown request, 1 otherwise. */
    var exitCode: Int? = null
        private set

    fun handle(message: Map<String, Any?>) = synchronized(lock) { handleMessage(message) }

    @Suppress("UNCHECKED_CAST")
    private fun handleMessage(message: Map<String, Any?>) {
        val method = message["method"] as? String ?: return // a response to something we sent
        val id = message["id"]
        val params = message["params"] as? Map<String, Any?> ?: emptyMap()
        try {
            val result: Any? = when (method) {
                "initialize" -> initialize(params)
                "shutdown" -> { shutdownRequested = true; null }
                "exit" -> {
                    exitCode = if (shutdownRequested) 0 else 1
                    stopped = true
                    lock.notifyAll()
                    return
                }
                "textDocument/didOpen" -> {
                    val doc = params["textDocument"] as Map<String, Any?>
                    docs[doc["uri"] as String] = doc["text"] as String
                    changed(listOf(doc["uri"] as String))
                    return
                }
                "textDocument/didChange" -> {
                    val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
                    val changes = params["contentChanges"] as List<Map<String, Any?>>
                    changes.lastOrNull()?.get("text")?.let { docs[uri] = it as String }
                    changed(listOf(uri))
                    return
                }
                "textDocument/didClose" -> {
                    val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
                    // The files importing it now see what's saved on disk
                    val importers = importersOf(listOf(uri))
                    docs.remove(uri)
                    lensTitles.remove(uri)
                    analyses.remove(uri)
                    lastGood.remove(uri)
                    dirty.remove(uri)
                    for (u in published.remove(uri) ?: emptySet()) publish(u, emptyList())
                    changed(importers.filter { it != uri })
                    return
                }
                "textDocument/didSave" -> {
                    // A saved build.zyn: read the project (and its dependencies) again
                    val file = fileOf((params["textDocument"] as Map<String, Any?>)["uri"] as String)
                    if (file?.name == Project.BUILD_FILE) {
                        projects.remove(file.absoluteFile.normalize().parentFile)
                        changed(docs.keys.toList())
                    }
                    return
                }
                "workspace/didChangeConfiguration" -> {
                    ((params["settings"] as? Map<String, Any?>)?.get("zyn") as? Map<String, Any?>)?.let(::configure)
                    changed(docs.keys.toList())
                    return
                }
                "textDocument/hover" -> hover(params)
                "textDocument/definition" -> definition(params)
                "textDocument/completion" -> completion(params)
                "textDocument/documentSymbol" -> symbols(params)
                "textDocument/documentHighlight" -> highlights(params)
                "textDocument/references" -> references(params)
                "textDocument/codeAction" -> codeActions(params)
                "textDocument/signatureHelp" -> signatureHelp(params)
                "textDocument/inlayHint" -> inlayHints(params)
                "textDocument/codeLens" -> codeLenses(params)
                "textDocument/semanticTokens/full" -> semanticTokens(params)
                "textDocument/foldingRange" -> foldingRanges(params)
                "textDocument/willSaveWaitUntil" -> willSave(params)
                // A code lens clicked in an editor that sends its command here (IntelliJ): nothing to do
                "workspace/executeCommand" -> null
                "textDocument/formatting" -> formatting(params)
                "textDocument/selectionRange" -> selectionRanges(params)
                "workspace/symbol" -> workspaceSymbols(params)
                "textDocument/prepareCallHierarchy" -> prepareCallHierarchy(params)
                "callHierarchy/incomingCalls" -> incomingCalls(params)
                "callHierarchy/outgoingCalls" -> outgoingCalls(params)
                "textDocument/prepareRename" -> prepareRename(params)
                "textDocument/rename" -> rename(params)
                "textDocument/typeDefinition" -> typeDefinition(params)
                "textDocument/implementation" -> implementations(params)
                else -> {
                    if (id != null) send(mapOf("jsonrpc" to "2.0", "id" to id, "error" to mapOf("code" to -32601, "message" to "Unknown method $method")))
                    return
                }
            }
            if (id != null) send(mapOf("jsonrpc" to "2.0", "id" to id, "result" to result))
        } catch (e: RequestFailed) {
            // A request that can't be done, with a reason the editor shows (like "Can't rename a built-in")
            if (id != null) send(mapOf("jsonrpc" to "2.0", "id" to id, "error" to mapOf("code" to -32803, "message" to e.message)))
        } catch (e: Exception) {
            if (id != null) send(mapOf("jsonrpc" to "2.0", "id" to id, "error" to mapOf("code" to -32603, "message" to "Zyn: $e")))
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun initialize(params: Map<String, Any?>): Any {
        (params["rootUri"] as? String)?.let { root = fileOf(it) }
        (params["initializationOptions"] as? Map<String, Any?>)?.let(::configure)
        runCommands = (params["initializationOptions"] as? Map<String, Any?>)?.get("runCommands") == true
        codeLensRefresh = ((params["capabilities"] as? Map<String, Any?>)?.get("workspace") as? Map<String, Any?>)
            ?.let { it["codeLens"] as? Map<String, Any?> }?.get("refreshSupport") == true
        return mapOf(
            "capabilities" to mapOf(
                "textDocumentSync" to mapOf("openClose" to true, "change" to 1, "save" to true, "willSaveWaitUntil" to true),
                "hoverProvider" to true,
                "definitionProvider" to true,
                "completionProvider" to mapOf("triggerCharacters" to listOf(".")),
                "documentSymbolProvider" to true,
                "documentHighlightProvider" to true,
                "referencesProvider" to true,
                "inlayHintProvider" to true,
                "codeLensProvider" to mapOf("resolveProvider" to false),
                "semanticTokensProvider" to mapOf(
                    "legend" to mapOf("tokenTypes" to TOKEN_TYPES, "tokenModifiers" to TOKEN_MODIFIERS),
                    "full" to true,
                ),
                "foldingRangeProvider" to true,
                "documentFormattingProvider" to true,
                "selectionRangeProvider" to true,
                "workspaceSymbolProvider" to true,
                "callHierarchyProvider" to true,
                "renameProvider" to mapOf("prepareProvider" to true),
                "typeDefinitionProvider" to true,
                "implementationProvider" to true,
                "signatureHelpProvider" to mapOf("triggerCharacters" to listOf("(", ","), "retriggerCharacters" to listOf(",")),
                "codeActionProvider" to mapOf("codeActionKinds" to listOf("quickfix", "source.organizeImports", "source.addMissingImports")),
            ),
            "serverInfo" to mapOf("name" to "zyn", "version" to ZYN_VERSION),
        )
    }

    /**
     * The editor can run programs and tests (the VS Code extension's zyn.run, zyn.runTest and zyn.runTests
     * commands): then "Run" and "Run test" code lenses are offered. Editors that would send the commands back to
     * the server don't say so, and get none.
     */
    private var runCommands = false

    /** Organize imports when a file is saved (off unless the editor's settings turn it on). */
    private var organizeImportsOnSave = false

    /** "N references" above declarations. */
    private var referencesLens = true

    /** Inlay hints shown: inferred types, and parameter names at calls. */
    private var typeHints = true
    private var parameterHints = true

    /**
     * Settings: "classpath" (jars for Java classes, like zyn's --classpath, relative to the workspace), and
     * "inlayHints": { "types": true, "parameterNames": true }, "organizeImportsOnSave" (false unless set) and
     * "referencesLens" (true unless set).
     */
    @Suppress("UNCHECKED_CAST")
    private fun configure(settings: Map<String, Any?>) {
        (settings["organizeImportsOnSave"] as? Boolean)?.let { organizeImportsOnSave = it }
        (settings["referencesLens"] as? Boolean)?.let { referencesLens = it }
        (settings["inlayHints"] as? Map<String, Any?>)?.let { h ->
            (h["types"] as? Boolean)?.let { typeHints = it }
            (h["parameterNames"] as? Boolean)?.let { parameterHints = it }
        }
        val cp = settings["classpath"] as? String ?: return
        classpath = expandClasspath(cp, root).first
    }

    // ---- Analysis ----

    private fun fileOf(uri: String): File? = try {
        val u = java.net.URI(uri)
        if (u.scheme == "file") File(u) else null
    } catch (e: Exception) {
        null
    }

    private fun uriOf(f: File): String = f.toPath().toAbsolutePath().normalize().toUri().toString()

    /**
     * [uris] changed: check them again, and the open documents that import them (an edit in one file can fix or
     * break the files importing it), now or in the background.
     */
    private fun changed(uris: List<String>) {
        projectIndexes.clear()
        version++
        dirty += uris.filter { it in docs } + importersOf(uris).filter { it in docs }
        if (!checkInBackground) {
            while (dirty.isNotEmpty()) {
                val u = dirty.first()
                dirty.remove(u)
                store(analyze(u))
            }
            return
        }
        if (worker == null) {
            worker = Thread({ checkLoop() }, "zyn-lsp-checks").also { it.isDaemon = true; it.start() }
        }
        lock.notifyAll()
    }

    /** The open documents whose last check read any of [uris] as an imported file. */
    private fun importersOf(uris: List<String>): List<String> {
        val files = uris.mapNotNull { fileOf(it)?.absoluteFile?.normalize() }
        return analyses.values.filter { a ->
            val base = a.baseDir?.absoluteFile?.normalize() ?: return@filter false
            val imported = a.loader?.loaded?.keys.orEmpty()
            files.any { f -> f.relativeToOrNull(base)?.invariantSeparatorsPath?.let { it in imported } == true }
        }.map { it.uri }.filter { it !in uris }
    }

    /** Keeps a check's result and publishes its diagnostics. */
    private fun store(a: Analysis) {
        analyses[a.uri] = a
        if (a.checker != null && a.program != null) lastGood[a.uri] = a
        checkCounts[a.uri] = (checkCounts[a.uri] ?: 0) + 1
        publishFor(a)
    }

    /** The background checks: wait for changes, let typing pause, check, and start over when a newer edit comes. */
    private fun checkLoop() {
        while (true) {
            val todo: List<String>
            val startVersion: Long
            val snapshot: Map<String, String>
            synchronized(lock) {
                while (dirty.isEmpty() && indexWanted.isEmpty() && !stopped) lock.wait()
                // Wait until no edit has come for a while
                var seen = version
                while (!stopped) {
                    lock.wait(debounceMillis)
                    if (version == seen) break
                    seen = version
                }
                if (stopped) return
                todo = dirty.toList()
                dirty.clear()
                startVersion = version
                snapshot = LinkedHashMap(docs)
                checking = true
            }
            try {
                for ((i, u) in todo.withIndex()) {
                    val text = snapshot[u] ?: continue
                    // The slow part, while editors' requests are answered
                    val a = analyzeText(u, text, snapshot)
                    val stale = synchronized(lock) {
                        if (docs[u] == text) store(a)
                        if (version != startVersion) {
                            // Newer edits: what's left is checked with them
                            dirty += todo.drop(i + 1).filter { it in docs }
                            true
                        } else false
                    }
                    if (stale) break
                }
                buildWantedIndexes(startVersion, snapshot)
            } finally {
                synchronized(lock) { checking = false }
            }
        }
    }

    /**
     * The project indexes the code lenses wait for, built from [snapshot] (the documents at [startVersion]) while
     * editors' requests are answered. Kept if no edit came meanwhile; then the editor is asked for new lenses.
     */
    private fun buildWantedIndexes(startVersion: Long, snapshot: Map<String, String>) {
        val (wanted, open) = synchronized(lock) {
            if (version != startVersion || dirty.isNotEmpty()) return
            LinkedHashMap(indexWanted) to analyses.toMap()
        }
        for ((key, project) in wanted) {
            val built = try {
                buildProjectIndex(key, project, snapshot) { u, text -> open[u]?.takeIf { it.text == text } ?: analyzeText(u, text, snapshot) }
            } catch (e: Exception) {
                // A file that can't be read, say: no counts, rather than the background checks stopping
                synchronized(lock) { indexWanted.remove(key) }
                continue
            }
            synchronized(lock) {
                if (version != startVersion) return
                projectIndexes[key] = built.first
                projectPrograms[key] = built.second
                indexWanted.remove(key)
                indexBuilds++
                if (codeLensRefresh) send(mapOf("jsonrpc" to "2.0", "id" to "zyn-${nextRequestId++}", "method" to "workspace/codeLens/refresh", "params" to null))
            }
        }
    }

    /** The check of [uri] as it is now in the editor: the last one if it's up to date, or a new one. */
    private fun current(uri: String): Analysis? {
        val text = docs[uri] ?: return analyses[uri]
        analyses[uri]?.let { if (it.text == text) return it }
        dirty.remove(uri)
        return analyze(uri).also(::store)
    }

    /** The project [file] is in, read from disk once (and again after build.zyn is saved). */
    private fun projectOf(file: File?): ProjectState? {
        val dir = file?.let { Project.findDir(it) } ?: return null
        projects[dir]?.let { return it }
        val project = try {
            Project.load(dir)
        } catch (e: ZynError) {
            return ProjectState(dir, null, e, emptyList()).also { projects[dir] = it }
        }
        val state = ProjectState(dir, project, null, emptyList())
        projects[dir] = state
        try {
            // Quick when zyn.lock is up to date and its jars are downloaded: nothing is resolved
            state.classpath = Dependencies.classpaths(project, offline = true).test
        } catch (e: ZynError) {
            // Resolve and download in the background, then check the open files again
            val t = Thread({
                val result = try {
                    Dependencies.classpaths(project).test to null
                } catch (e: ZynError) {
                    emptyList<File>() to e
                } catch (e: Exception) {
                    emptyList<File>() to ZynError("Dependency error", "Couldn't get the dependencies: $e", null)
                }
                synchronized(lock) {
                    if (projects[dir] === state) {
                        state.classpath = result.first
                        state.dependencyError = result.second
                        changed(docs.keys.toList())
                    }
                }
            }, "zyn-lsp-dependencies")
            t.isDaemon = true
            background += t
            t.start()
        }
        return state
    }

    /** build.zyn: checked by reading it as a build file (it isn't a program). */
    private fun analyzeBuildFile(uri: String, text: String, path: File): Analysis {
        val diagnostics = mutableListOf<ZynError>()
        var tokens: List<Token>? = null
        try {
            tokens = Lexer(text, file = Project.BUILD_FILE).tokenize()
            Project.read(path.absoluteFile.parentFile, text)
            // Problems with the dependencies, as of the last save
            val state = projectOf(path)
            if (state != null && path.isFile && path.readText(Charsets.UTF_8) == text) {
                state.dependencyError?.let { diagnostics += it }
            }
        } catch (e: ZynError) {
            diagnostics += e
        }
        return Analysis(uri, text, Project.BUILD_FILE, path.parentFile, tokens, null, null, diagnostics)
    }

    private fun analyze(uri: String): Analysis = analyzeText(uri, docs.getValue(uri))

    /**
     * Checks [text] as the document [uri] (which may differ from what's open: completion adds a marker), with
     * [openDocs] as the open documents (a copy, when checking in the background).
     */
    private fun analyzeText(uri: String, text: String, openDocs: Map<String, String> = docs, probe: ((String) -> Boolean)? = null): Analysis {
        val path = fileOf(uri)
        if (path?.name == Project.BUILD_FILE) return synchronized(lock) { analyzeBuildFile(uri, text, path) }
        val file = path?.name ?: "untitled.zyn"
        val state = synchronized(lock) { projectOf(path) }
        val baseDir = state?.project?.importRoot(path!!) ?: path?.parentFile
        // Open documents count, not what's saved on disk
        val virtual = mutableMapOf<String, String>()
        if (baseDir != null) {
            for ((u, t) in openDocs) {
                if (u == uri) continue
                val f = fileOf(u) ?: continue
                val rel = f.relativeToOrNull(baseDir)?.invariantSeparatorsPath ?: continue
                if (!rel.startsWith("..")) virtual[rel] = t
            }
        }
        val loader = ModuleLoader(baseDir, virtual, (classpath + state?.classpath.orEmpty()).distinct(), tolerant = true)
        val diagnostics = mutableListOf<ZynError>()
        var tokens: List<Token>? = null
        var program: List<Stmt>? = null
        var checker: Checker? = null
        val thread = Thread(null, {
            try {
                // Tolerant: code being typed is usually unfinished, and the rest of the file should still work
                val lexer = Lexer(text, file = file, tolerant = true)
                tokens = lexer.tokenize()
                val parser = Parser(tokens!!, tolerant = true)
                program = parser.parseProgram()
                diagnostics += lexer.errors + parser.errors
                val c = Checker(loader)
                c.probe = probe
                diagnostics += c.check(program!!, preludeProgram())
                diagnostics += c.warnings
                diagnostics += loader.syntaxErrors
                checker = c
            } catch (e: ZynError) {
                diagnostics += e
            } catch (e: StackOverflowError) {
                diagnostics += ZynError("Error", "This file is too deeply nested to check", Pos(1, 1, file))
            } catch (e: Exception) {
                diagnostics += ZynError("Internal error", "Zyn couldn't check this file: $e", Pos(1, 1, file))
            }
        }, "zyn-lsp-check", 1L shl 28)
        thread.start()
        thread.join()
        return Analysis(uri, text, file, baseDir, tokens, program, checker, diagnostics.distinctBy { Triple(it.pos, it.message, it.kind) }, loader)
    }

    private fun publishFor(a: Analysis) {
        val byUri = mutableMapOf<String, MutableList<Map<String, Any?>>>()
        for (d in a.diagnostics) {
            val pos = d.pos
            val uri = when {
                pos == null || pos.file == a.file || pos.file.isEmpty() -> a.uri
                pos.file == PRELUDE_FILE -> continue
                a.baseDir != null -> uriOf(File(a.baseDir, pos.file))
                else -> continue
            }
            val warning = d.kind == "Warning"
            byUri.getOrPut(uri) { mutableListOf() } += mapOf(
                "range" to rangeAt(if (uri == a.uri) a else null, pos),
                "severity" to if (warning) 2 else 1,
                "source" to "zyn",
                "message" to if (warning) d.message else "${d.kind}: ${d.message}",
            )
        }
        byUri.putIfAbsent(a.uri, mutableListOf())
        // Files that had problems before but don't now
        for (u in published[a.uri].orEmpty()) if (u !in byUri && u !in docs.keys) publish(u, emptyList())
        published[a.uri] = byUri.keys.toSet()
        for ((u, list) in byUri) {
            // Another open document's own check reports its problems
            if (u != a.uri && u in docs.keys) continue
            publish(u, list)
        }
    }

    private fun publish(uri: String, diagnostics: List<Map<String, Any?>>) {
        send(mapOf("jsonrpc" to "2.0", "method" to "textDocument/publishDiagnostics",
            "params" to mapOf("uri" to uri, "diagnostics" to diagnostics)))
    }

    /** An LSP range for a Zyn position: the token there (or one character). */
    private fun rangeAt(a: Analysis?, pos: Pos?): Map<String, Any?> {
        if (pos == null) return range(0, 0, 0, 1)
        val line = (pos.line - 1).coerceAtLeast(0)
        val col = (pos.col - 1).coerceAtLeast(0)
        val token = a?.tokens?.firstOrNull { it.pos.line == pos.line && it.pos.col == pos.col && it.type != TokenType.NEWLINE && it.type != TokenType.EOF }
        val length = token?.text?.length?.takeIf { it > 0 } ?: 1
        return range(line, col, line, col + length)
    }

    private fun range(l1: Int, c1: Int, l2: Int, c2: Int) = mapOf(
        "start" to mapOf("line" to l1, "character" to c1),
        "end" to mapOf("line" to l2, "character" to c2),
    )

    // ---- Requests ----

    @Suppress("UNCHECKED_CAST")
    private fun where(params: Map<String, Any?>): Pair<String, Pos> {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val p = params["position"] as Map<String, Any?>
        return uri to Pos((p["line"] as Number).toInt() + 1, (p["character"] as Number).toInt() + 1)
    }

    /** The identifier token under the cursor, and the one before it. */
    private fun tokenAt(a: Analysis, pos: Pos): Pair<Token, Token?>? {
        val tokens = a.tokens ?: return null
        for ((i, t) in tokens.withIndex()) {
            if (t.type != TokenType.IDENTIFIER && t.type != TokenType.THIS) continue
            if (t.pos.line == pos.line && pos.col >= t.pos.col && pos.col <= t.pos.col + t.text.length) {
                return t to tokens.getOrNull(i - 1)
            }
        }
        return null
    }

    /** What's at the cursor: a name used in an expression, a parameter, a pattern, or a declaration. */
    private fun nodeAt(a: Analysis, pos: Pos): Any? {
        // Names in expressions, parameters and patterns (also inside "{...}" in strings, which isn't in the tokens)
        for (node in a.all) {
            val (name, at) = when (node) {
                is Variable -> node.name to node.pos
                is Get -> node.name to node.pos
                is Param -> node.name to node.pos
                is NamePattern -> node.name to node.pos
                is EnumVariantDecl -> node.name to node.pos
                else -> continue
            }
            if (at.line == pos.line && pos.col >= at.col && pos.col <= at.col + name.length) return node
        }
        val (token, before) = tokenAt(a, pos) ?: return null
        // A declaration's name comes after its keyword (or after the receiver of an extension: fn String.shout)
        val tokens = a.tokens!!
        val i = tokens.indexOf(token)
        var j = i - 1
        while (j >= 0 && tokens[j].pos.line == token.pos.line) {
            val t = tokens[j]
            if (t.type in setOf(TokenType.LET, TokenType.VAR, TokenType.FN, TokenType.CLASS, TokenType.INTERFACE, TokenType.DATA, TokenType.ENUM, TokenType.FOR)) {
                return a.nodes["${t.pos.line}:${t.pos.col}"]?.firstOrNull { it is Stmt }
            }
            if (t.type == TokenType.IDENTIFIER && before != null && j < i - 1 && before.type != TokenType.DOT) break
            j--
        }
        return null
    }

    private fun signature(name: String, sig: Sig, constructor: Boolean = false): String {
        val params = sig.params.joinToString(", ") { (if (it.vararg) "vararg " else "") + "${it.name}: ${show(it.type)}" }
        if (constructor) return "$name($params)"
        val receiver = sig.receiver?.let { show(it) + "." } ?: ""
        val tps = if (sig.typeParams.isEmpty()) "" else sig.typeParams.joinToString(", ", "<", ">") { it.name }
        return "fn $receiver$name$tps($params): ${show(sig.ret)}"
    }

    private fun javaSignature(e: java.lang.reflect.Executable): String {
        val params = e.genericParameterTypes.joinToString(", ") { show(JavaInterop.type(it, emptyMap())) }
        return when (e) {
            is java.lang.reflect.Method -> "Java: ${JavaInterop.shortName(e.declaringClass.name)}.${e.name}($params): ${show(JavaInterop.type(e.genericReturnType, emptyMap()))}"
            else -> "Java: ${JavaInterop.shortName(e.declaringClass.name)}($params)"
        }
    }

    private fun hoverText(a: Analysis, node: Any): String? {
        val c = a.checker ?: return null
        val call = if (node is Expr) a.callees[node] else null
        if (call != null) {
            val sig = c.callSigs[call]
            c.javaCalls[call]?.let { jc ->
                // Java's method, with this call's types (ArrayList<User>.add takes a User)
                val owner = JavaInterop.shortName(jc.target.declaringClass.name)
                if (sig == null) return javaSignature(jc.target)
                val params = sig.params.joinToString(", ") { (if (it.vararg) "vararg " else "") + show(it.type) }
                return if (jc.target is java.lang.reflect.Method) "Java: $owner.${jc.target.name}($params): ${show(sig.ret)}" else "Java: $owner($params)"
            }
            if (sig == null) return null
            val name = (node as? Variable)?.name ?: (node as? Get)?.name ?: sig.name
            return signature(name, sig, constructor = sig.kind == SigKind.CONSTRUCTOR)
        }
        return when (node) {
            is Variable -> c.exprTypes[node]?.let { "${node.name}: ${show(it)}" }
            is Get -> c.exprTypes[node]?.let { "${node.name}: ${show(it)}" }
            is Param -> c.paramTypes[node]?.let { "${node.name}: ${show(it)}" }
            is NamePattern -> c.patternTypes[node]?.let { "${node.name}: ${show(it)}" }
            is LetStmt -> c.letTypes[node]?.let { "${if (node.mutable) "var" else "let"} ${node.name}: ${show(it)}" }
            is FnDecl -> c.fnSigs[node]?.let { signature(node.name, it) }
            is ClassDecl -> (if (node.isInterface) "interface " else "class ") + node.name
            is DataDecl -> "data ${node.name}(${node.fields.joinToString(", ") { "${it.name}: ${it.type?.let(::showRef) ?: "?"}" }})"
            is EnumDecl -> "enum ${node.name} { ${node.variants.joinToString(", ") { it.name }} }"
            is EnumVariantDecl -> node.name
            else -> null
        }
    }

    private fun showRef(t: TypeRef): String = when (t) {
        is NamedType -> t.name + (if (t.args.isEmpty()) "" else t.args.joinToString(", ", "<", ">") { showRef(it) }) + if (t.nullable) "?" else ""
        is FunctionType -> t.params.joinToString(", ", "(", ")") { showRef(it) } + " -> " + showRef(t.returns)
    }

    private fun hover(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val a = current(uri)?.takeIf { it.checker != null } ?: return null
        val node = nodeAt(a, pos) ?: return null
        val text = hoverText(a, node) ?: return null
        val docs = hoverDocs(a, node)
        return mapOf("contents" to mapOf("kind" to "markdown", "value" to "```zyn\n$text\n```" + (docs?.let { "\n\n$it" } ?: "")))
    }

    /**
     * What a name is for: the `//` comment lines right above its declaration (in Zyn files and the prelude), a
     * built-in's description, or for Java, whether the result may be null.
     */
    private fun hoverDocs(a: Analysis, node: Any): String? {
        val c = a.checker ?: return null
        val call = if (node is Expr) a.callees[node] else null
        // Declared in Zyn code: its comment
        val decl: Pos? = when (node) {
            is FnDecl, is LetStmt, is ClassDecl, is DataDecl, is EnumDecl, is EnumVariantDecl -> (node as? Stmt)?.pos ?: (node as? EnumVariantDecl)?.pos
            else -> c.definitions[node]
        }
        if (decl != null) {
            val source = when (decl.file) {
                "", a.file -> a.text
                PRELUDE_FILE -> PRELUDE
                else -> a.loader?.sources?.get(decl.file)
            }
            commentAbove(source, decl.line)?.let { return it }
        }
        if (call != null) {
            c.javaCalls[call]?.let { jc ->
                val m = jc.target as? java.lang.reflect.Method ?: return null
                return if (JavaInterop.nullableResult(m)) "Its result may be null (it's marked @Nullable)." else null
            }
            val sig = c.callSigs[call] ?: return null
            val receiver = (sig.receiver?.let { norm(it) } as? SimpleType)?.name
            return STDLIB_DOCS[if (receiver != null) "$receiver.${sig.name}" else sig.name]?.let(::plainLinks)
        }
        // A built-in property: text.length
        if (node is Get) {
            val owner = (c.exprTypes[node.obj]?.let { norm(nonNull(it)) } as? SimpleType)?.name ?: return null
            val key = when (owner) { "MutableList" -> "List"; "MutableMap" -> "Map"; else -> owner } + "." + node.name
            return STDLIB_PROPERTY_DOCS.firstOrNull { it.second == key }?.third?.second?.let(::plainLinks)
        }
        return null
    }

    /** The `//` comment lines right above [line] (from 1) of [source], without the slashes; annotations are skipped. */
    private fun commentAbove(source: String?, line: Int): String? {
        val lines = source?.lines() ?: return null
        var i = line - 2
        while (i >= 0 && lines[i].trim().startsWith("@")) i--
        val comment = mutableListOf<String>()
        while (i >= 0 && lines[i].trim().startsWith("//")) {
            comment.add(0, lines[i].trim().removePrefix("//").removePrefix(" "))
            i--
        }
        return comment.joinToString("\n").trim().ifEmpty { null }
    }

    /** Markdown links to docs pages, as their text (the pages aren't there in an editor). */
    private fun plainLinks(text: String) = text.replace(Regex("""\[([^\]]+)]\([^)]+\)"""), "$1")

    // ---- Semantic highlighting ----

    /**
     * Every name in the file, classified by the type checker: what it is (function, parameter, class, enum
     * case, ...), whether it's being declared, whether it can't change, and whether it's built in.
     */
    @Suppress("UNCHECKED_CAST")
    private fun semanticTokens(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val a = current(uri)?.takeIf { it.checker != null } ?: return mapOf("data" to emptyList<Int>())
        val c = a.checker!!
        // (line, col) → (length, type, modifiers); the first classification of a place wins
        val tokens = java.util.TreeMap<Pair<Int, Int>, Triple<Int, String, Set<String>>>(compareBy<Pair<Int, Int>>({ it.first }, { it.second }))
        fun put(line: Int, col: Int, length: Int, type: String, mods: Set<String> = emptySet()) {
            if (length > 0) tokens.putIfAbsent(line to col, Triple(length, type, mods))
        }
        // Names of Zyn declarations: from the index, with what they are
        for ((key, occurrences) in a.index.occurrences) {
            val kind = a.index.kinds[key] ?: continue
            for (o in occurrences) {
                if (o.uri != uri) continue
                val mods = buildSet {
                    if (o.isDeclaration) add("declaration")
                    if (kind.readonly) add("readonly")
                }
                put(o.line, o.col, o.name.length, kind.type, mods)
            }
        }
        // Built-ins, Java, modules: from the checker's view of each name
        val builtins = c.builtinNames()
        // import geometry: a module
        val modules = a.program.orEmpty().filterIsInstance<ImportStmt>().filter { !it.java && it.names == null }.map { it.path.last() }.toSet()
        for (node in a.all) {
            when (node) {
                is Variable -> {
                    if (node.pos.file.isNotEmpty() && node.pos.file != a.file) continue
                    val isCall = a.callees.containsKey(node)
                    when {
                        node.name in modules -> put(node.pos.line, node.pos.col, node.name.length, "namespace")
                        node.name == "it" -> put(node.pos.line, node.pos.col, 2, "parameter", setOf("readonly"))
                        node.name in builtins -> put(node.pos.line, node.pos.col, node.name.length,
                            if (isCall && !node.name[0].isUpperCase()) "function" else if (node.name[0].isUpperCase()) "class" else "variable", setOf("defaultLibrary"))
                        node.name.firstOrNull()?.isUpperCase() == true -> put(node.pos.line, node.pos.col, node.name.length, "class")
                    }
                }
                is Get -> {
                    if (node.name.isEmpty()) continue
                    val isCall = a.callees.containsKey(node)
                    val java = (isCall && c.javaCalls[a.callees[node]] != null) || c.javaGetters.containsKey(node) || c.javaFields.containsKey(node)
                    val mods = if (java) emptySet() else setOf("defaultLibrary")
                    when {
                        isCall -> put(node.pos.line, node.pos.col, node.name.length, "method", mods)
                        node.name[0].isUpperCase() && !java -> put(node.pos.line, node.pos.col, node.name.length, "enumMember", setOf("readonly"))
                        else -> put(node.pos.line, node.pos.col, node.name.length, "property", mods)
                    }
                }
                else -> {}
            }
        }
        // Type names written in code, and type parameters
        val typeParams = HashSet<String>()
        for (node in a.all) {
            when (node) {
                is FnDecl -> node.typeParams.forEach { typeParams += it.name }
                is ClassDecl -> node.typeParams.forEach { typeParams += it.name }
                is DataDecl -> node.typeParams.forEach { typeParams += it.name }
                is EnumDecl -> node.typeParams.forEach { typeParams += it.name }
                else -> {}
            }
        }
        for (t in a.tokens.orEmpty()) {
            if (t.type != TokenType.IDENTIFIER || t.text.firstOrNull()?.isUpperCase() != true) continue
            when {
                t.text in typeParams -> put(t.pos.line, t.pos.col, t.text.length, "typeParameter")
                t.text in builtins -> put(t.pos.line, t.pos.col, t.text.length, "type", setOf("defaultLibrary"))
                else -> put(t.pos.line, t.pos.col, t.text.length, "class")
            }
        }
        // LSP's encoding: five numbers per token, each position relative to the one before
        val data = ArrayList<Int>()
        var prevLine = 0
        var prevCol = 0
        for ((pos, info) in tokens) {
            val line = pos.first - 1
            val col = pos.second - 1
            data += line - prevLine
            data += if (line == prevLine) col - prevCol else col
            data += info.first
            data += TOKEN_TYPES.indexOf(info.second).coerceAtLeast(0)
            data += info.third.sumOf { 1 shl TOKEN_MODIFIERS.indexOf(it) }
            prevLine = line
            prevCol = col
        }
        return mapOf("data" to data)
    }

    // ---- Folding and selection ----

    /** Blocks over several lines, runs of comment lines, and the imports. */
    @Suppress("UNCHECKED_CAST")
    /**
     * Format document (zyn fmt's style): one edit replacing only the lines that change, so the editor keeps the
     * cursor and the undo step small. Nothing for code with a syntax error, which isn't formatted.
     */
    private fun formatting(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val text = docs[uri] ?: return emptyList<Any>()
        val crlf = "\r\n" in text
        val formatted = try {
            Formatter.format(if (crlf) text.replace("\r\n", "\n") else text, uri.substringAfterLast('/'))
        } catch (e: ZynError) {
            return emptyList<Any>()
        }.let { if (crlf) it.replace("\n", "\r\n") else it }
        if (formatted == text) return emptyList<Any>()
        val eol = if (crlf) "\r\n" else "\n"
        val old = text.split(eol)
        val new = formatted.split(eol)
        var start = 0
        while (start < old.size - 1 && start < new.size - 1 && old[start] == new[start]) start++
        var end = 0 // lines kept at the end
        while (end < old.size - start - 1 && end < new.size - start - 1 && old[old.size - 1 - end] == new[new.size - 1 - end]) end++
        val lines = new.subList(start, new.size - end)
        // Whole lines: from the start of line [start] to the start of the first line kept at the end (or the end)
        val edit = if (end > 0) {
            mapOf("range" to range(start, 0, old.size - end, 0), "newText" to lines.joinToString("") { it + eol })
        } else {
            mapOf("range" to range(start, 0, old.size - 1, old.last().length), "newText" to lines.joinToString(eol))
        }
        return listOf(edit)
    }

    private fun foldingRanges(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val text = docs[uri] ?: return emptyList<Any>()
        val a = current(uri)
        val ranges = mutableListOf<Map<String, Any?>>()
        fun fold(start: Int, end: Int, kind: String? = null) {
            if (end > start) ranges += mapOf("startLine" to start, "endLine" to end) + (kind?.let { mapOf("kind" to it) } ?: emptyMap())
        }
        // { } ( ) [ ] spanning lines: fold up to the line before the closing one
        val open = ArrayDeque<Token>()
        for (t in a?.tokens.orEmpty()) {
            when (t.type) {
                TokenType.LBRACE, TokenType.LPAREN, TokenType.LBRACKET -> open.addLast(t)
                TokenType.RBRACE, TokenType.RPAREN, TokenType.RBRACKET -> open.removeLastOrNull()?.let { o -> fold(o.pos.line - 1, t.pos.line - 2) }
                else -> {}
            }
        }
        // Comments: runs of // lines, and /* */ over several lines
        val lines = text.lines()
        var i = 0
        while (i < lines.size) {
            val t = lines[i].trim()
            if (t.startsWith("//")) {
                var j = i
                while (j + 1 < lines.size && lines[j + 1].trim().startsWith("//")) j++
                fold(i, j, "comment")
                i = j + 1
                continue
            }
            if (t.startsWith("/*")) {
                var j = i
                while (j < lines.size && "*/" !in lines[j]) j++
                fold(i, minOf(j, lines.size - 1), "comment")
                i = j + 1
                continue
            }
            i++
        }
        val imports = a?.program.orEmpty().filterIsInstance<ImportStmt>()
        if (imports.size > 1) fold(imports.first().pos.line - 1, imports.last().pos.line - 1, "imports")
        return ranges.distinctBy { it["startLine"] to it["endLine"] }
    }

    /**
     * Expand selection: from the word at each position outwards, through the brackets around it (their
     * contents, then with the brackets), the line, and the whole file.
     */
    @Suppress("UNCHECKED_CAST")
    private fun selectionRanges(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val text = docs[uri] ?: return emptyList<Any>()
        val lines = text.lines()
        val tokens = current(uri)?.tokens.orEmpty()
        // Bracket pairs, as (start line, start col, end line, end col) from 0, end not included
        val pairs = mutableListOf<IntArray>()
        val open = ArrayDeque<Token>()
        for (t in tokens) {
            when (t.type) {
                TokenType.LBRACE, TokenType.LPAREN, TokenType.LBRACKET -> open.addLast(t)
                TokenType.RBRACE, TokenType.RPAREN, TokenType.RBRACKET -> open.removeLastOrNull()?.let { o ->
                    pairs += intArrayOf(o.pos.line - 1, o.pos.col, t.pos.line - 1, t.pos.col - 1)        // inside
                    pairs += intArrayOf(o.pos.line - 1, o.pos.col - 1, t.pos.line - 1, t.pos.col)        // with the brackets
                }
                else -> {}
            }
        }
        fun before(l1: Int, c1: Int, l2: Int, c2: Int) = l1 < l2 || (l1 == l2 && c1 <= c2)
        fun contains(outer: IntArray, inner: IntArray) = before(outer[0], outer[1], inner[0], inner[1]) && before(inner[2], inner[3], outer[2], outer[3])
        val positions = params["positions"] as? List<Map<String, Any?>> ?: emptyList()
        return positions.map { p ->
            val line = (p["line"] as Number).toInt()
            val col = (p["character"] as Number).toInt()
            val lineText = lines.getOrNull(line) ?: ""
            val candidates = mutableListOf<IntArray>()
            Regex("""[A-Za-z_][A-Za-z0-9_]*""").findAll(lineText).firstOrNull { col in it.range.first..it.range.last + 1 }?.let {
                candidates += intArrayOf(line, it.range.first, line, it.range.last + 1)
            }
            val indent = lineText.length - lineText.trimStart().length
            candidates += intArrayOf(line, indent, line, lineText.trimEnd().length)
            candidates += pairs.filter { contains(it, intArrayOf(line, col, line, col)) }
            candidates += intArrayOf(0, 0, lines.size - 1, lines.last().length)
            // Nested: each range holds the one before it
            val chain = mutableListOf<IntArray>()
            for (r in candidates.sortedWith(compareBy({ (it[2] - it[0]) * 100_000 + (it[3] - it[1]) }))) {
                if (chain.isEmpty() || (contains(r, chain.last()) && !r.contentEquals(chain.last()))) chain += r
            }
            var result: Map<String, Any?>? = null
            for (r in chain.reversed()) result = mapOf("range" to range(r[0], r[1], r[2], r[3])) + (result?.let { mapOf("parent" to it) } ?: emptyMap())
            result
        }
    }

    // ---- Project symbols ----

    /** The project's declarations whose name matches [query] (its letters in order, ignoring case). */
    private fun workspaceSymbols(params: Map<String, Any?>): Any {
        val query = (params["query"] as? String).orEmpty().lowercase()
        fun matches(name: String): Boolean {
            var i = 0
            for (ch in name.lowercase()) if (i < query.length && ch == query[i]) i++
            return i == query.length
        }
        val uris = (docs.keys.toList() + projects.values.mapNotNull { it.project }.flatMap { p -> p.sourceFiles().map(::uriOf) }).distinct()
        val out = mutableListOf<Map<String, Any?>>()
        for (u in uris) {
            if (fileOf(u)?.name == Project.BUILD_FILE) continue
            val program = (if (u in docs) current(u)?.program else fileOf(u)?.takeIf { it.isFile }?.let { analyzeText(u, it.readText(Charsets.UTF_8)).program }) ?: continue
            out += programSymbols(u, program).filter { matches(it["name"] as String) }
        }
        return out.sortedBy { (it["name"] as String).length }.take(200)
    }

    // ---- Call hierarchy ----

    /** A function or method, for the call hierarchy: [key] is its declaration. */
    private fun callItem(key: SymbolKey, kind: Int, name: String = key.name): Map<String, Any?> {
        val r = range(key.line - 1, key.col - 1, key.line - 1, key.col - 1 + name.length)
        return mapOf(
            "name" to name, "kind" to kind, "uri" to key.uri, "range" to r, "selectionRange" to r,
            "data" to mapOf("uri" to key.uri, "line" to key.line, "col" to key.col, "name" to key.name),
        )
    }

    /** The function at the cursor, as the starting point of a call hierarchy. */
    private fun prepareCallHierarchy(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val key = symbolAt(uri, pos) ?: return null
        val kind = projectIndex(uri).kinds[key] ?: current(uri)?.index?.kinds?.get(key) ?: return null
        if (kind.type != "function" && kind.type != "method") return null
        return listOf(callItem(key, if (kind.type == "method") 6 else 12))
    }

    @Suppress("UNCHECKED_CAST")
    private fun keyOf(item: Map<String, Any?>): SymbolKey {
        val d = item["data"] as Map<String, Any?>
        return SymbolKey(d["uri"] as String, (d["line"] as Number).toInt(), (d["col"] as Number).toInt(), d["name"] as String)
    }

    /** Where the functions of a file start and end (lines and columns from 1), innermost last. */
    private class FnSpan(val decl: FnDecl, val start: Pos, val endLine: Int, val endCol: Int)

    private fun fnSpans(program: List<Stmt>, text: String): List<FnSpan> {
        val tokens = Lexer(text, tolerant = true).tokenize()
        val fns = SourceIndex(program).all.filterIsInstance<FnDecl>()
        val lines = text.lines()
        return fns.map { f ->
            // A block body ends at its }; an expression body at the end of its line
            val end = if (!f.expressionBody) bodyBrace(tokens, f.pos.line, f.pos.col) else null
            FnSpan(f, f.pos, end?.first ?: f.pos.line, end?.second ?: (lines.getOrNull(f.pos.line - 1)?.length ?: 0) + 1)
        }
    }

    /** The places that call the function, grouped by the function they're in. */
    @Suppress("UNCHECKED_CAST")
    private fun incomingCalls(params: Map<String, Any?>): Any {
        val key = keyOf(params["item"] as Map<String, Any?>)
        val index = projectIndex(key.uri)
        val programs = projectPrograms[projectOf(fileOf(key.uri))?.project?.dir].orEmpty()
        // Uses, not counting import lines (import tools.{helper} doesn't call it)
        val uses = index.of(key).filter { o ->
            !o.isDeclaration && (docs[o.uri] ?: fileOf(o.uri)?.takeIf { it.isFile }?.readText()).orEmpty().lines().getOrNull(o.line - 1)?.trimStart()?.let { it.startsWith("import ") || it.startsWith("jimport ") } != true
        }
        val result = mutableListOf<Map<String, Any?>>()
        for ((u, list) in uses.groupBy { it.uri }) {
            val program = programs[u] ?: current(u)?.program ?: continue
            val text = docs[u] ?: fileOf(u)?.takeIf { it.isFile }?.readText() ?: continue
            val spans = fnSpans(program, text)
            for ((span, calls) in list.groupBy { o ->
                spans.filter { s -> (o.line > s.start.line || (o.line == s.start.line && o.col >= s.start.col)) && (o.line < s.endLine || (o.line == s.endLine && o.col <= s.endCol)) }
                    .maxByOrNull { it.start.line * 10_000 + it.start.col }
            }) {
                val from = if (span != null) {
                    val nameAt = text.lines()[span.start.line - 1].indexOf(span.decl.name, span.start.col - 1).let { if (it < 0) span.start.col - 1 else it }
                    callItem(SymbolKey(u, span.start.line, nameAt + 1, span.decl.name), 12)
                } else {
                    // Code at the top level of a file
                    callItem(SymbolKey(u, 1, 1, u.substringAfterLast('/')), 1)
                }
                result += mapOf("from" to from, "fromRanges" to calls.map { location(it)["range"] })
            }
        }
        return result
    }

    /** The functions this one calls, with where. */
    @Suppress("UNCHECKED_CAST")
    private fun outgoingCalls(params: Map<String, Any?>): Any {
        val key = keyOf(params["item"] as Map<String, Any?>)
        val a = current(key.uri) ?: (fileOf(key.uri)?.takeIf { it.isFile }?.let { analyzeText(key.uri, it.readText()) }) ?: return emptyList<Any>()
        val span = fnSpans(a.program.orEmpty(), a.text).firstOrNull { it.decl.name == key.name && it.start.line == key.line } ?: return emptyList<Any>()
        val index = projectIndex(key.uri)
        val calls = SourceIndex(listOf(span.decl)).callees.keys.filter { it is Variable || it is Get }
        val byTarget = LinkedHashMap<SymbolKey, MutableList<Map<String, Any?>>>()
        for (callee in calls) {
            val target = a.index.keyAt(key.uri, callee.pos.line, callee.pos.col) ?: continue
            val kind = index.kinds[target] ?: a.index.kinds[target] ?: continue
            if (kind.type != "function" && kind.type != "method") continue
            val name = (callee as? Variable)?.name ?: (callee as Get).name
            byTarget.getOrPut(target) { mutableListOf() } += range(callee.pos.line - 1, callee.pos.col - 1, callee.pos.line - 1, callee.pos.col - 1 + name.length)
        }
        return byTarget.map { (target, ranges) ->
            val decl = (index.of(target) + a.index.of(target)).firstOrNull { it.isDeclaration }
            val k = decl?.let { SymbolKey(it.uri, it.line, it.col, it.name) } ?: target
            mapOf("to" to callItem(k, if (index.kinds[target]?.type == "method") 6 else 12), "fromRanges" to ranges)
        }
    }

    // ---- Organize imports on save ----

    /** The edits made just before a file is saved: organizing its imports, if that's turned on. */
    @Suppress("UNCHECKED_CAST")
    private fun willSave(params: Map<String, Any?>): Any {
        if (!organizeImportsOnSave) return emptyList<Any>()
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        if (fileOf(uri)?.name == Project.BUILD_FILE) return emptyList<Any>()
        val text = docs[uri] ?: return emptyList<Any>()
        return listOfNotNull(ImportEditor.organize(text)?.let(::textEdit))
    }

    // ---- Code lenses: Run, Run test, N references ----

    @Suppress("UNCHECKED_CAST")
    private fun codeLenses(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        if (fileOf(uri)?.name == Project.BUILD_FILE) return emptyList<Any>()
        val a = current(uri) ?: return emptyList<Any>()
        val program = a.program ?: return emptyList<Any>()
        val lenses = mutableListOf<Map<String, Any?>>()
        fun lens(line: Int, title: String, command: String, vararg args: Any) {
            lenses += mapOf(
                "range" to range(line - 1, 0, line - 1, 0),
                "command" to mapOf("title" to title, "command" to command, "arguments" to args.toList()),
            )
        }
        if (referencesLens) referenceLenses(uri, a, ::lens)
        if (!runCommands) return lenses
        val main = program.firstOrNull { it is FnDecl && it.name == "main" && it.receiver == null }
        val script = program.firstOrNull { it !is FnDecl && it !is LetStmt && it !is DataDecl && it !is EnumDecl && it !is ClassDecl && it !is ImportStmt && it !is TestDecl }
        // A program: above main, or above the first line of a script's code
        (main ?: script?.let { program.firstOrNull { it !is ImportStmt } })?.let { lens(it.pos.line, "▶ Run", "zyn.run", uri) }
        val tests = program.filterIsInstance<TestDecl>()
        if (tests.size > 1) lens(tests.first().pos.line, "▶ Run all tests", "zyn.runTests", uri)
        for (t in tests) lens(t.pos.line, "▶ Run test", "zyn.runTest", uri, t.name)
        return lenses
    }

    /** Declarations that get an "N references" lens: functions, methods and types (not main, variables or fields). */
    private val lensKinds = setOf("function", "method", "class", "interface", "struct", "enum")

    /**
     * "N references" above the file's functions, methods and types, counting uses in the whole project. Clicking
     * runs zyn.showReferences (uri, line, character), which the VS Code extension turns into its references view.
     */
    private fun referenceLenses(uri: String, a: Analysis, lens: (Int, String, String, Array<out Any>) -> Unit) {
        val declarations = a.index.kinds.filter { (k, kind) -> k.uri == uri && kind.type in lensKinds && k.name != "main" }.keys
            .sortedWith(compareBy({ it.line }, { it.col }))
        if (declarations.isEmpty()) return
        // Counting needs the whole project checked. With background checks, that's done there (the editor is asked
        // for new lenses when it's ready), and meanwhile the last counts are shown, so the lenses don't jump.
        val project = if (!checkInBackground || projectIndexReady(uri)) projectIndex(uri) else {
            val p = projectOf(fileOf(uri))?.project
            indexWanted[p?.dir] = p
            if (worker == null) worker = Thread({ checkLoop() }, "zyn-lsp-checks").also { it.isDaemon = true; it.start() }
            lock.notifyAll()
            null
        }
        val old = lensTitles[uri].orEmpty()
        val titles = LinkedHashMap<String, String>()
        val seen = HashMap<String, Int>()
        for (k in declarations) {
            val declaration = a.index.of(k).firstOrNull { it.isDeclaration && it.uri == uri } ?: continue
            // Which declaration this is, the same after edits move it: its name, and the how-manyth of that name
            val id = k.name + "#" + seen.merge(k.name, 1, Int::plus)
            val title = if (project != null) {
                when (val uses = project.of(k).count { !it.isDeclaration }) {
                    0 -> "no references"
                    1 -> "1 reference"
                    else -> "$uses references"
                }
            } else old[id] ?: "references"
            titles[id] = title
            lens(declaration.line, title, "zyn.showReferences", arrayOf<Any>(uri, declaration.line - 1, declaration.col - 1))
        }
        lensTitles[uri] = titles
    }

    // ---- Inlay hints ----

    /**
     * Hints between the code: `: Type` after names whose type is inferred (let and var without a type, lambda
     * parameters, loop variables), unless the value makes it obvious; and `name:` before literal arguments.
     */
    @Suppress("UNCHECKED_CAST")
    private fun inlayHints(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val a = current(uri)?.takeIf { it.checker != null } ?: return emptyList<Any>()
        val c = a.checker!!
        val r = params["range"] as? Map<String, Any?>
        val firstLine = ((r?.get("start") as? Map<String, Any?>)?.get("line") as? Number)?.toInt()?.plus(1) ?: 1
        val lastLine = ((r?.get("end") as? Map<String, Any?>)?.get("line") as? Number)?.toInt()?.plus(1) ?: Int.MAX_VALUE
        val tokens = a.tokens.orEmpty()
        val hints = mutableListOf<Map<String, Any?>>()
        fun hint(line: Int, col: Int, label: String, kind: Int) {
            if (line !in firstLine..lastLine) return
            hints += mapOf(
                "position" to mapOf("line" to line - 1, "character" to col - 1),
                "label" to label, "kind" to kind,
                "paddingLeft" to false, "paddingRight" to (kind == 2),
            )
        }
        /** Right after [name], written at or after [from]. */
        fun after(from: Pos, name: String) = tokens.firstOrNull {
            it.type == TokenType.IDENTIFIER && it.text == name && (it.pos.line > from.line || (it.pos.line == from.line && it.pos.col >= from.col))
        }?.let { it.pos.line to it.pos.col + name.length }
        fun obvious(value: Expr, type: Type): Boolean = when (value) {
            is IntLit, is FloatLit, is StringLit, is StringTemplate, is BoolLit, is CharLit -> true
            // User("Ada", 3): a constructor call says what it makes
            is Call -> ((value.callee as? Variable)?.name ?: (value.callee as? Get)?.name)?.let { n ->
                n.firstOrNull()?.isUpperCase() == true && show(type).startsWith(n)
            } == true
            else -> false
        }
        for (node in a.all) {
            when {
                typeHints && node is LetStmt && node.type == null -> {
                    val t = c.letTypes[node] ?: continue
                    if (t is ErrorType || obvious(node.value, t)) continue
                    after(node.pos, node.name)?.let { (l, col) -> hint(l, col, ": ${show(t)}", 1) }
                }
                typeHints && node is ForStmt -> {
                    val types = c.forTypes[node] ?: continue
                    node.names.zip(types).forEach { (n, t) -> if (n != "_" && t !is ErrorType) after(node.pos, n)?.let { (l, col) -> hint(l, col, ": ${show(t)}", 1) } }
                }
                typeHints && node is Param && node.type == null -> {
                    // A lambda's parameter (fn parameters always have their types written)
                    val t = c.paramTypes[node] ?: continue
                    if (t !is ErrorType) hint(node.pos.line, node.pos.col + node.name.length, ": ${show(t)}", 1)
                }
            }
        }
        if (parameterHints) {
            for (call in a.callees.values) {
                if (c.javaCalls.containsKey(call)) continue // Java's parameter names aren't known
                val sig = c.callSigs[call] ?: continue
                if (sig.params.size < 2) continue // one argument: its meaning is clear
                for ((i, arg) in call.args.withIndex()) {
                    val p = sig.params.getOrNull(i) ?: break
                    if (p.vararg) break
                    val literal = arg is IntLit || arg is FloatLit || arg is StringLit || arg is BoolLit || arg is CharLit || arg is NullLit ||
                        (arg is Unary && arg.operand is IntLit)
                    if (!literal) continue
                    val start = startOf(arg)
                    hint(start.line, start.col, "${p.name}:", 2)
                }
            }
        }
        @Suppress("UNCHECKED_CAST")
        return hints.sortedWith(compareBy({ (it["position"] as Map<String, Int>)["line"] }, { (it["position"] as Map<String, Int>)["character"] }))
    }

    // ---- Signature help ----

    /** The parameters of the call the cursor is in, with the one being typed marked. */
    private fun signatureHelp(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val text = docs[uri] ?: return null
        val lines = text.lines()
        val line = lines.getOrNull(pos.line - 1) ?: return null
        val col = (pos.col - 1).coerceIn(0, line.length)
        val marked = lines.mapIndexed { i, l -> if (i == pos.line - 1) l.take(col) + COMPLETION_MARKER + l.drop(col) else l }.joinToString("\n")
        val m = analyzeText(uri, marked, probe = { COMPLETION_MARKER in it })
        val c = m.checker ?: return null
        val marker = m.all.firstOrNull { (it is Variable && COMPLETION_MARKER in it.name) || (it is Get && COMPLETION_MARKER in it.name) } as? Expr ?: return null
        fun holds(e: Expr) = SourceIndex(listOf(ExprStmt(e, e.pos))).all.any { it === marker }
        // The innermost call with the cursor in one of its arguments
        data class Found(val call: Call, val index: Int, val named: String?)
        val found = m.callees.values.mapNotNull { call ->
            if (call.pos.line > pos.line || (call.pos.line == pos.line && call.pos.col > pos.col)) return@mapNotNull null
            call.args.indexOfFirst { holds(it) }.takeIf { it >= 0 }?.let { return@mapNotNull Found(call, it, null) }
            call.named.firstOrNull { holds(it.second) }?.let { Found(call, -1, it.first) }
        }.maxWithOrNull(compareBy({ it.call.pos.line }, { it.call.pos.col })) ?: return null
        val call = found.call
        val sigs = mutableListOf<Pair<String, List<String>>>() // label, parameter texts
        val chosen = c.callSigs[call]
        val candidates: List<Sig> = when (val callee = call.callee) {
            is Variable -> when (val sym = c.probedScope?.get(callee.name)) {
                is FnSym -> listOfNotNull(c.fnSigs[sym.decl])
                is ConstructorSym -> listOf(sym.sig)
                is BuiltinSym -> sym.sigs
                else -> listOfNotNull(chosen)
            }
            is Get -> c.exprTypes[callee.obj]?.let { t -> c.memberDetails(t).firstOrNull { it.name == callee.name } }?.let { mem ->
                mem.java.forEach { jm -> sigs += javaSignature(jm) to jm.genericParameterTypes.map { show(JavaInterop.type(it, emptyMap())) } }
                mem.sigs
            } ?: listOfNotNull(chosen)
            else -> listOfNotNull(chosen)
        }
        val name = (call.callee as? Variable)?.name ?: (call.callee as? Get)?.name ?: ""
        val zynSigs = candidates.map { sig ->
            signature(name, sig, constructor = sig.kind == SigKind.CONSTRUCTOR) to sig.params.map { (if (it.vararg) "vararg " else "") + "${it.name}: ${show(it.type)}" }
        }
        val all = zynSigs + sigs
        if (all.isEmpty()) return null
        val active = (chosen?.let { ch -> candidates.indexOf(ch) }?.takeIf { it >= 0 }
            ?: all.indexOfFirst { it.second.size > found.index }.takeIf { it >= 0 } ?: 0)
        val activeParam = if (found.named != null) {
            candidates.getOrNull(active)?.params?.indexOfFirst { it.name == found.named } ?: 0
        } else found.index
        return mapOf(
            "signatures" to all.map { (label, ps) ->
                var from = label.indexOf('(') + 1
                mapOf("label" to label, "parameters" to ps.map { p ->
                    val start = label.indexOf(p, from).takeIf { it >= 0 } ?: from
                    from = start + p.length
                    mapOf("label" to listOf(start, start + p.length))
                })
            },
            "activeSignature" to active,
            "activeParameter" to activeParam,
        )
    }

    private fun definition(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val a = current(uri)?.takeIf { it.checker != null } ?: return null
        val node = nodeAt(a, pos) ?: return null
        val target = a.checker!!.definitions[node] ?: return null
        val targetUri = when {
            target.file == a.file || target.file.isEmpty() -> a.uri
            target.file == PRELUDE_FILE -> return null
            a.baseDir != null -> uriOf(File(a.baseDir, target.file))
            else -> return null
        }
        val line = target.line - 1
        val col = target.col - 1
        return mapOf("uri" to targetUri, "range" to range(line, col, line, col))
    }

    // ---- The symbol index ----

    /**
     * The index of a whole project: every source file is checked (open documents as they are in the editor), and
     * their indexes merged. Kept until a document changes or is saved. Files outside projects: just the open ones.
     */
    private var projectIndexes = mutableMapOf<File?, SymbolIndex>()
    /** The programs of a project's files (by URI), from the same checks as its index. */
    private var projectPrograms = mutableMapOf<File?, Map<String, List<Stmt>>>()

    private fun projectIndex(uri: String): SymbolIndex {
        val project = projectOf(fileOf(uri))?.project
        val key = project?.dir
        projectIndexes[key]?.let { return it }
        val (index, programs) = buildProjectIndex(key, project, docs) { u, _ -> current(u) }
        projectIndexes[key] = index
        projectPrograms[key] = programs
        indexWanted.remove(key)
        return index
    }

    /** True if the index of [uri]'s project is up to date (so asking for it is quick). */
    private fun projectIndexReady(uri: String): Boolean = projectOf(fileOf(uri))?.project?.dir.let { it in projectIndexes }

    /**
     * Checks every file of a project ([key] is its folder; null for files outside projects: just the open ones)
     * and merges their indexes. [texts] are the open documents, checked with [analysisOf]; the other files as saved.
     */
    private fun buildProjectIndex(key: File?, project: Project?, texts: Map<String, String>, analysisOf: (String, String) -> Analysis?): Pair<SymbolIndex, Map<String, List<Stmt>>> {
        val index = SymbolIndex()
        val programs = LinkedHashMap<String, List<Stmt>>()
        val open = texts.keys.filter { u -> fileOf(u)?.let { Project.findDir(it) } == key && fileOf(u)?.name != Project.BUILD_FILE }
        for (u in open) analysisOf(u, texts.getValue(u))?.let { index.addAll(it.index); programs[u] = it.program.orEmpty() }
        if (project != null) {
            for (f in project.sourceFiles()) {
                val u = uriOf(f)
                if (u in texts) continue
                val a = analyzeText(u, f.readText(Charsets.UTF_8), texts)
                index.addAll(a.index)
                programs[u] = a.program.orEmpty()
            }
        }
        return index to programs
    }

    /** The declaration of the name at the cursor. */
    private fun symbolAt(uri: String, pos: Pos): SymbolKey? {
        val a = current(uri) ?: return null
        return a.index.keyAt(uri, pos.line, pos.col)
    }

    private fun location(o: Occurrence) = mapOf(
        "uri" to o.uri,
        "range" to range(o.line - 1, o.col - 1, o.line - 1, o.col - 1 + o.name.length),
    )

    /** The other places in this file where the name at the cursor is written. */
    private fun highlights(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val key = symbolAt(uri, pos) ?: return null
        return current(uri)!!.index.of(key).filter { it.uri == uri }.sortedWith(compareBy({ it.line }, { it.col })).map { o ->
            mapOf("range" to location(o)["range"], "kind" to if (o.isDeclaration) 3 else 2)
        }
    }

    // ---- Rename ----

    private fun checkRenamable(uri: String, pos: Pos): Pair<SymbolKey, Occurrence> {
        val key = symbolAt(uri, pos) ?: throw RequestFailed("There's nothing to rename here: only names declared in Zyn code can be renamed")
        val here = current(uri)!!.index.of(key).first { it.contains(uri, pos.line, pos.col) }
        return key to here
    }

    private fun prepareRename(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val (_, here) = checkRenamable(uri, pos)
        return mapOf("range" to location(here)["range"], "placeholder" to here.name)
    }

    /** Renames the declaration of the name at the cursor, and every use of it in the project. */
    private fun rename(params: Map<String, Any?>): Any {
        val (uri, pos) = where(params)
        val newName = params["newName"] as? String ?: throw RequestFailed("No new name")
        val (key, _) = checkRenamable(uri, pos)
        if (!Regex("[A-Za-z_][A-Za-z0-9_]*").matches(newName)) throw RequestFailed("'$newName' isn't a name: use letters, digits and _, not starting with a digit")
        if (newName in KEYWORDS || newName == "init") throw RequestFailed("'$newName' is a keyword")
        val occurrences = projectIndex(uri).of(key)
        // A top-level declaration can't take the name of another one in the same file
        val programs = projectPrograms[projectOf(fileOf(uri))?.project?.dir].orEmpty()
        val declaringProgram = programs[key.uri] ?: current(key.uri)?.program
        val topLevel = declaringProgram.orEmpty()
        val isTop = topLevel.any { it.pos.line == key.line && it.pos.col == key.col }
        if (isTop) {
            val clash = topLevel.firstOrNull { s ->
                when (s) {
                    is FnDecl -> s.name == newName && s.receiver == null
                    is LetStmt -> s.name == newName
                    is ClassDecl -> s.name == newName
                    is DataDecl -> s.name == newName
                    is EnumDecl -> s.name == newName
                    else -> false
                }
            }
            if (clash != null) throw RequestFailed("This file already declares '$newName' (line ${clash.pos.line})")
        }
        val changes = occurrences.groupBy { it.uri }.mapValues { (_, list) ->
            list.distinctBy { it.line to it.col }.map { o -> mapOf("range" to location(o)["range"], "newText" to newName) }
        }
        return mapOf("changes" to changes)
    }

    // ---- Type definitions and implementations ----

    /** Where the type of the value at the cursor is declared. */
    private fun typeDefinition(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val a = current(uri)?.takeIf { it.checker != null } ?: return null
        val c = a.checker!!
        val node = nodeAt(a, pos) ?: return null
        val type = when (node) {
            is Expr -> c.exprTypes[node]
            is Param -> c.paramTypes[node]
            is LetStmt -> c.letTypes[node]
            is NamePattern -> c.patternTypes[node]
            else -> null
        } ?: return null
        val decl = c.typeDeclaration(type) ?: return null
        return locationOf(a, decl, (norm(nonNull(type)) as? SimpleType)?.name)
    }

    /** A location for [target] (a declaration's position); with [name], at the name rather than the keyword. */
    private fun locationOf(a: Analysis, target: Pos, name: String? = null): Map<String, Any?>? {
        val targetUri = when {
            target.file == a.file || target.file.isEmpty() -> a.uri
            target.file == PRELUDE_FILE -> return null
            a.baseDir != null -> uriOf(File(a.baseDir, target.file))
            else -> return null
        }
        var col = target.col - 1
        if (name != null) {
            val text = docs[targetUri] ?: fileOf(targetUri)?.takeIf { it.isFile }?.readText() ?: ""
            val line = text.lines().getOrNull(target.line - 1) ?: ""
            Regex("""\b${Regex.escape(name)}\b""").find(line, col.coerceIn(0, line.length))?.let { col = it.range.first }
        }
        return mapOf("uri" to targetUri, "range" to range(target.line - 1, col, target.line - 1, col))
    }

    /**
     * For a class or interface: the classes that extend or implement it (also through others). For a method: the
     * methods that override it in those classes.
     */
    private fun implementations(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val key = symbolAt(uri, pos) ?: return emptyList<Any>()
        projectIndex(uri)
        val programs = projectPrograms[projectOf(fileOf(uri))?.project?.dir].orEmpty() + mapOfNotNull(uri to current(uri)?.program)
        class Found(val uri: String, val decl: ClassDecl)
        val classes = programs.flatMap { (u, prog) -> prog.filterIsInstance<ClassDecl>().map { Found(u, it) } }
        fun subclassesOf(name: String): List<Found> {
            val direct = classes.filter { f -> f.decl.supers.any { it.type.name == name } }
            return direct + direct.flatMap { subclassesOf(it.decl.name) }
        }
        val declUri = key.uri
        val target = classes.firstOrNull { it.uri == declUri && it.decl.pos.line == key.line && it.decl.pos.col == key.col }
        val places = mutableListOf<Pair<String, Pos>>()
        if (target != null) {
            subclassesOf(target.decl.name).distinctBy { it.uri to it.decl.pos }.forEach { places += it.uri to it.decl.pos }
        } else {
            // A method: find its class, then the overrides in the subclasses
            val owner = classes.firstOrNull { f -> f.uri == declUri && f.decl.members.any { it is FnDecl && it.pos.line == key.line && it.pos.col == key.col } }
                ?: return emptyList<Any>()
            for (sub in subclassesOf(owner.decl.name)) {
                sub.decl.members.filterIsInstance<FnDecl>().filter { it.name == key.name && it.isOverride }.forEach { places += sub.uri to it.pos }
            }
        }
        return places.map { (u, p) ->
            // Point at the name, not the keyword
            val lines = (docs[u] ?: fileOf(u)?.takeIf { it.isFile }?.readText() ?: "").lines()
            val line = lines.getOrNull(p.line - 1) ?: ""
            val col = Regex("""\b${Regex.escape(if (target != null) "" else key.name)}""").takeIf { target == null }?.find(line, (p.col - 1).coerceAtLeast(0))?.range?.first
                ?: Regex("""(class|interface)\s+([A-Za-z_][A-Za-z0-9_]*)""").find(line, (p.col - 1).coerceAtLeast(0))?.groups?.get(2)?.range?.first
                ?: (p.col - 1)
            mapOf("uri" to u, "range" to range(p.line - 1, col, p.line - 1, col))
        }
    }

    private fun <K, V> mapOfNotNull(pair: Pair<K, V?>): Map<K, V> = if (pair.second == null) emptyMap() else mapOf(pair.first to pair.second!!)

    /** Everywhere in the project the name at the cursor is written. */
    @Suppress("UNCHECKED_CAST")
    private fun references(params: Map<String, Any?>): Any? {
        val (uri, pos) = where(params)
        val key = symbolAt(uri, pos) ?: return emptyList<Any>()
        val withDeclaration = (params["context"] as? Map<String, Any?>)?.get("includeDeclaration") != false
        return projectIndex(uri).of(key)
            .filter { withDeclaration || !it.isDeclaration }
            .sortedWith(compareBy({ it.uri }, { it.line }, { it.col }))
            .map(::location)
    }

    private val keywords = KEYWORDS.keys.toList() + listOf("init")

    private fun completion(params: Map<String, Any?>): Any {
        val (uri, pos) = where(params)
        val text = docs[uri] ?: return emptyList<Any>()
        val lineText = text.lines().getOrNull(pos.line - 1) ?: ""
        val before = lineText.take((pos.col - 1).coerceIn(0, lineText.length))
        val items = LinkedHashMap<String, Map<String, Any?>>()
        fun item(label: String, kind: Int, detail: String? = null) {
            if (label.isNotEmpty() && !label.startsWith("$") && !label.startsWith("__") && COMPLETION_MARKER !in label) {
                items.putIfAbsent(label, mapOf("label" to label, "kind" to kind, "detail" to detail))
            }
        }
        if (fileOf(uri)?.name == Project.BUILD_FILE) {
            // In build.zyn: what the block the cursor is in can have
            val opened = text.lines().take(pos.line - 1).plus(before).joinToString("\n")
            val block = Regex("""(project|repositories|dependencies)\s*\{[^}]*$""").find(opened)?.groupValues?.get(1)
            when (block) {
                "project" -> BuildFileReader.PROJECT_PROPERTIES.forEach { item(it, 10) }
                "repositories" -> BuildFileReader.REPOSITORY_FUNCTIONS.forEach { item(it, 3) }
                "dependencies" -> { DependencyKind.entries.forEach { item(it.word, 3, it.description) }; item("files", 3, "local jars or folders") }
                else -> { BuildFileReader.BLOCKS.forEach { item(it, 14) }; item("let", 14) }
            }
            return items.values.toList()
        }

        // After `import`: modules and folders; after `jimport`, Java packages and classes; inside { }, what the module offers
        Regex("""^\s*(j?)import\s+([A-Za-z0-9_.]*)(\.\{[^}]*)?$""").find(before)?.let { im ->
            return importCompletion(uri, im.groupValues[2], im.groupValues[3].isNotEmpty(), java = im.groupValues[1].isNotEmpty())
        }

        // Check the file with a marker name at the cursor, like IntelliJ does: `user.na|` becomes `user.na<marker>`,
        // which parses as a member access whose object the checker gives a type
        val lines = text.lines()
        val marked = lines.mapIndexed { i, l ->
            if (i != pos.line - 1) l else l.take((pos.col - 1).coerceIn(0, l.length)) + COMPLETION_MARKER + l.drop((pos.col - 1).coerceIn(0, l.length))
        }.joinToString("\n")
        val m = analyzeText(uri, marked, probe = { COMPLETION_MARKER in it })
        val c = m.checker
        val target = m.all.firstOrNull { (it is Get && COMPLETION_MARKER in it.name) || (it is Variable && COMPLETION_MARKER in it.name) }
        val typed = when (target) {
            is Get -> target.name.substringBefore(COMPLETION_MARKER)
            is Variable -> target.name.substringBefore(COMPLETION_MARKER)
            else -> ""
        }
        val importable by lazy { importables(uri, m) }

        // After `value.`: the members of value's type; after `Color.`, `geometry.` or `Math.`: its static members
        if (target is Get && c != null) {
            val obj = target.obj
            val type = c.exprTypes[obj]
            val members = type?.let { c.memberDetails(it) }
                ?: (obj as? Variable)?.let { c.staticMembers(it.name) }
                ?: emptyList()
            for (mem in members) {
                when {
                    mem.isProperty -> item(mem.name, if (mem.name[0].isUpperCase()) 20 else 10, show(mem.type!!))
                    mem.sigs.isNotEmpty() -> item(mem.name, 2, signature(mem.name, mem.sigs.first()) + overloads(mem.sigs.size + mem.java.size))
                    mem.java.isNotEmpty() -> item(mem.name, 2, javaSignature(mem.java.first()) + overloads(mem.java.size))
                    else -> item(mem.name, 2)
                }
            }
            // `shape.match`: a match on the value with a branch for every case, as Kotlin's postfix templates
            if (type != null) postfixMatch(c, type, obj, text, pos)?.let { items["match"] = it }
            // Extension functions of other files, for this type: offered with their import, as in Kotlin
            val typeName = (type?.let { norm(nonNull(it)) } as? SimpleType)?.name
            if (typeName != null) {
                for (d in importable) {
                    if (d.kind != ImportableDecl.Kind.EXTENSION || d.receiver != typeName || d.name in items) continue
                    importItem(items, d.name, 2, d.module, ImportEditor.add(text, d.module, d.name, java = false), "0")
                }
            }
            return items.values.sortedBy { it["sortText"] as String? ?: it["label"] as String }
        }
        // `name.` on a line the marker didn't make sense of: nothing, rather than every name in the file
        if (Regex("""\.\s*[A-Za-z_0-9]*$""").containsMatchIn(before)) return emptyList<Any>()

        // Inside a call's parentheses: its parameters' names, for named arguments
        if (c != null && target is Variable) {
            val call = m.callees.values.firstOrNull { call -> call.args.any { it === target } }
            if (call != null) {
                val sig = c.callSigs[call] ?: calleeSig(c, call.callee)
                for (p in sig?.params.orEmpty()) {
                    if (call.named.any { it.first == p.name } || p.vararg) continue
                    items.putIfAbsent("${p.name} =", mapOf(
                        "label" to "${p.name} =", "kind" to 5, "detail" to show(p.type),
                        "insertText" to "${p.name} = ", "filterText" to p.name, "sortText" to "!${p.name}",
                    ))
                }
            }
        }
        val indent = lineText.takeWhile { it == ' ' || it == '\t' }
        for (k in keywords) {
            val snippet = SNIPPETS[k]
            if (snippet == null) item(k, 14) else items.putIfAbsent(k, mapOf(
                "label" to k, "kind" to 15, "detail" to snippet.first,
                "insertText" to snippet.second.replace("\n", "\n$indent"), "insertTextFormat" to 2,
            ))
        }
        val visible = c?.probedScope
        if (c != null && visible != null) {
            // What's visible at the cursor: locals, parameters, this file's and imported declarations, built-ins
            for ((name, sym) in visible) {
                when (sym) {
                    is VarSym -> item(name, if (name[0].isUpperCase()) 21 else 6, show(sym.type))
                    is FnSym -> item(name, 3, c.fnSigs[sym.decl]?.let { signature(name, it) })
                    is BuiltinSym -> item(name, 3, sym.sigs.firstOrNull()?.let { signature(name, it) + overloads(sym.sigs.size) })
                    is ConstructorSym -> item(name, if (sym.klass != null) 7 else if (sym.variant != null) 20 else 22, signature(name, sym.sig, constructor = true))
                    is InterfaceSym -> item(name, 8)
                    is EnumTypeSym -> item(name, 13)
                    is UnitVariantSym -> item(name, 20, sym.variant.enum.name)
                    is ModuleSym -> item(name, 9, "module")
                    is JavaClassSym -> item(name, 7, sym.c.name)
                    else -> {}
                }
            }
            // Members of `this`, inside a class
            c.probedThis?.let { t -> for (mem in c.memberDetails(t)) item(mem.name, if (mem.isProperty) 10 else 2, mem.type?.let(::show)) }
        } else {
            // The marker wasn't checked (unusual code around it): the names this file declares
            val a = m.takeIf { it.checker != null } ?: lastGood[uri]
            for (node in a?.all.orEmpty()) {
                when (node) {
                    is LetStmt -> item(node.name, 6)
                    is FnDecl -> if (node.receiver == null) item(node.name, 3)
                    is ClassDecl -> item(node.name, if (node.isInterface) 8 else 7)
                    is DataDecl -> item(node.name, 22)
                    is EnumDecl -> item(node.name, 13)
                    else -> {}
                }
            }
        }

        // Auto-import: names declared by other files of the project, and Java classes, with the import they need
        val builtins = c?.builtinNames().orEmpty()
        val taken = items.keys + builtins
        for (d in importable) {
            if (d.kind == ImportableDecl.Kind.EXTENSION || d.name in taken) continue
            if (typed.isNotEmpty() && !d.name.startsWith(typed, ignoreCase = true)) continue
            val kind = when (d.kind) {
                ImportableDecl.Kind.FUNCTION -> 3
                ImportableDecl.Kind.VALUE -> 6
                ImportableDecl.Kind.CLASS -> 7
                ImportableDecl.Kind.INTERFACE -> 8
                ImportableDecl.Kind.DATA -> 22
                ImportableDecl.Kind.ENUM -> 13
                else -> 20
            }
            importItem(items, d.name, kind, d.module, ImportEditor.add(text, d.module, d.importName, java = false), "1")
        }
        var incomplete = false
        if (typed.isNotEmpty() && javaClasses) {
            val classpath = m.loader?.classpath.orEmpty()
            val candidates = JavaClassIndex.startingWith(typed, classpath)
                .filter { it.substringAfterLast('.') !in taken }
                .sortedWith(compareBy({ JavaClassIndex.rank(it) }, { it.substringAfterLast('.').length }, { it }))
            incomplete = candidates.size > 60
            for (fqn in candidates.take(60)) {
                // Only public classes (the index has every class file)
                if (m.loader?.java?.find(fqn) == null) continue
                val simple = fqn.substringAfterLast('.')
                val pkg = fqn.substringBeforeLast('.')
                importItem(items, simple, 7, pkg, ImportEditor.add(text, pkg, simple, java = true), "2" + JavaClassIndex.rank(fqn), key = fqn)
            }
        }
        return mapOf("isIncomplete" to incomplete, "items" to items.values.toList())
    }

    // ---- Imports: quick fixes and source actions ----

    /** A name that could be imported: from a Zyn module, or a Java class. */
    private class ImportChoice(val name: String, val from: String, val java: Boolean) {
        val title get() = "Import '$name' from $from"
    }

    /** Where [name] could be imported from, best first: the project's files, then public Java classes by rank. */
    private fun importChoices(name: String, uri: String, a: Analysis): List<ImportChoice> {
        if (a.checker?.builtinNames()?.contains(name) == true) return emptyList()
        val zyn = importables(uri, a).filter { it.name == name && it.kind != ImportableDecl.Kind.EXTENSION }
            .map { ImportChoice(it.importName, it.module, java = false) }
        val java = (if (javaClasses) JavaClassIndex.named(name, a.loader?.classpath.orEmpty()) else emptyList())
            .sortedWith(compareBy({ JavaClassIndex.rank(it) }, { it }))
            .filter { a.loader?.java?.find(it) != null }
            .map { ImportChoice(name, it.substringBeforeLast('.'), java = true) }
        return (zyn + java).distinctBy { it.from + "." + it.name }
    }

    /** The name an "unknown name" diagnostic is about, and whether it's a missing extension function on a type. */
    private fun unknownName(message: String): Pair<String, String?>? {
        Regex("""Unknown (?:variable|function|type) '([A-Za-z_][A-Za-z0-9_]*)'""").find(message)?.let { return it.groupValues[1] to null }
        Regex("""^(?:Type error: )?([A-Za-z_][A-Za-z0-9_]*)(?:<.*>)?\?? has no member '([A-Za-z_][A-Za-z0-9_]*)'""").find(message)?.let {
            return it.groupValues[2] to it.groupValues[1]
        }
        return null
    }

    private fun action(title: String, kind: String, uri: String, edits: List<TextChange>, diagnostic: Any? = null, preferred: Boolean = false) = mapOf(
        "title" to title,
        "kind" to kind,
        "diagnostics" to listOfNotNull(diagnostic),
        "isPreferred" to preferred,
        "edit" to mapOf("changes" to mapOf(uri to edits.map(::textEdit))),
    )

    @Suppress("UNCHECKED_CAST")
    private fun codeActions(params: Map<String, Any?>): Any {
        val uri = (params["textDocument"] as Map<String, Any?>)["uri"] as String
        val text = docs[uri] ?: return emptyList<Any>()
        val a = current(uri) ?: return emptyList<Any>()
        val context = params["context"] as? Map<String, Any?> ?: emptyMap()
        val only = (context["only"] as? List<String>)
        fun wanted(kind: String) = only == null || only.any { kind == it || kind.startsWith("$it.") }
        val actions = mutableListOf<Map<String, Any?>>()

        if (wanted("quickfix")) {
            for (d in context["diagnostics"] as? List<Map<String, Any?>> ?: emptyList()) {
                actions += fixes(uri, text, a, d)
                val (name, receiver) = unknownName(d["message"] as? String ?: continue) ?: continue
                val choices = if (receiver != null) {
                    // A missing extension function: the files that declare one for this type
                    importables(uri, a).filter { it.kind == ImportableDecl.Kind.EXTENSION && it.name == name && it.receiver == receiver }
                        .map { ImportChoice(it.name, it.module, java = false) }
                } else importChoices(name, uri, a)
                for ((i, ch) in choices.take(10).withIndex()) {
                    actions += action(ch.title, "quickfix", uri, listOf(ImportEditor.add(text, ch.from, ch.name, ch.java)), d, preferred = i == 0 && choices.size == 1)
                }
            }
        }
        if (wanted("source.addMissingImports")) {
            // Every unknown name with exactly one place to import it from
            var newText = text
            val names = a.diagnostics.mapNotNull { unknownName(it.message)?.takeIf { (_, r) -> r == null }?.first }.distinct()
            var count = 0
            for (n in names) {
                val ch = importChoices(n, uri, a).singleOrNull() ?: continue
                newText = applyChange(newText, ImportEditor.add(newText, ch.from, ch.name, ch.java))
                count++
            }
            if (count > 0) actions += action("Import all missing names ($count)", "source.addMissingImports", uri, listOf(wholeText(text, newText)))
        }
        if (wanted("source.organizeImports")) {
            ImportEditor.organize(text)?.let { actions += action("Organize imports", "source.organizeImports", uri, listOf(it)) }
        }
        return actions
    }

    /** Quick fixes for one diagnostic (other than imports). */
    @Suppress("UNCHECKED_CAST")
    private fun fixes(uri: String, text: String, a: Analysis, d: Map<String, Any?>): List<Map<String, Any?>> {
        val message = d["message"] as? String ?: return emptyList()
        val (line0, col0) = (d["range"] as Map<String, Any?>)["start"].let { s -> s as Map<String, Any?>; (s["line"] as Number).toInt() to (s["character"] as Number).toInt() }
        val lines = text.lines()
        val line = lines.getOrNull(line0) ?: return emptyList()
        val out = mutableListOf<Map<String, Any?>>()
        fun fix(title: String, vararg edits: TextChange, preferred: Boolean = true) { out += action(title, "quickfix", uri, edits.toList(), d, preferred) }
        val c = a.checker
        fun <V> at(map: Map<Pos, V>?): V? = map?.entries?.firstOrNull { (p, _) -> p.line == line0 + 1 && p.col == col0 + 1 && (p.file.isEmpty() || p.file == a.file) }?.value

        // "Unknown variable 'cout'. Did you mean 'count'?"
        Regex("""Did you mean '([A-Za-z_][A-Za-z0-9_]*)'\?""").find(message)?.let { m ->
            val word = Regex("""[A-Za-z_][A-Za-z0-9_]*""").find(line, col0)?.takeIf { it.range.first == col0 } ?: return@let
            fix("Change to '${m.groupValues[1]}'", TextChange(line0, col0, line0, col0 + word.value.length, m.groupValues[1]))
        }
        // "'x' never changes, so it can be 'let' instead of 'var'"
        if ("can be 'let' instead of 'var'" in message && line.startsWith("var", col0)) {
            fix("Change 'var' to 'let'", TextChange(line0, col0, line0, col0 + 3, "let"))
        }
        // Unused names
        Regex("""^(?:The loop variable )?'([A-Za-z_][A-Za-z0-9_]*)' is never used""").find(message)?.let { m ->
            val name = m.groupValues[1]
            val at = Regex("""(?<![A-Za-z0-9_])${Regex.escape(name)}(?![A-Za-z0-9_])""").find(line, col0) ?: return@let
            if ("Name it _" in message || "Use _ in the pattern" in message) {
                fix("Replace '$name' with _", TextChange(line0, at.range.first, line0, at.range.last + 1, "_"))
            } else {
                fix("Rename to '_$name' (unused on purpose)", TextChange(line0, at.range.first, line0, at.range.first, "_"))
            }
        }
        // "'speak' is already in Animal. Mark it 'override' to replace it"
        if ("Mark it 'override'" in message) {
            val open = Regex("""\bopen\s+fn\b""").find(line, col0)
            if (open != null && open.range.first == col0) fix("Add 'override'", TextChange(line0, col0, line0, col0 + 4, "override"))
            else Regex("""\bfn\b""").find(line, col0)?.let { fix("Add 'override'", TextChange(line0, it.range.first, line0, it.range.first, "override ")) }
        }
        // "Cannot use '.length' on a String?, which might be null. Use '?.length' ..."
        if ("which might be null. Use '?." in message) {
            var i = col0 - 1
            while (i >= 0 && line[i].isWhitespace()) i--
            if (i >= 0 && line[i] == '.' && (i == 0 || line[i - 1] != '?')) fix("Use '?.'", TextChange(line0, i, line0, i + 1, "?."))
        }
        // "'match' doesn't cover every case. Missing: ..."
        if (message.contains("'match' doesn't cover every case") && c != null) {
            val cases = at(c.missingCases)
            val close = a.tokens?.let { closingBrace(it, line0 + 1, col0 + 1) }
            if (cases != null && close != null) {
                val (cl, cc) = close
                val closeLine = lines[cl - 1]
                val branches = cases.map { "$it -> panic(\"Not written yet\")" }
                val edit = if (closeLine.take(cc - 1).isBlank()) {
                    // The } on its own line: a line for each branch, indented like the others
                    val firstArm = lines.drop(line0 + 1).firstOrNull { it.isNotBlank() }
                    val indent = firstArm?.takeWhile { it == ' ' || it == '\t' }?.takeIf { cl - 1 > line0 } ?: (closeLine.takeWhile { it == ' ' || it == '\t' } + "    ")
                    TextChange(cl - 1, 0, cl - 1, 0, branches.joinToString("") { "$indent$it\n" })
                } else {
                    // A match on one line
                    val before = closeLine.take(cc - 1).trimEnd()
                    TextChange(cl - 1, before.length, cl - 1, cc - 1, ", " + branches.joinToString(", ") + " ")
                }
                fix("Add the missing branches (${cases.joinToString(", ") { it.substringBefore('(') }})", edit)
            }
        }
        // "Mute must implement 'speak' from Speaker"
        if (" must implement '" in message && c != null) {
            val stubs = at(c.missingMembers)
            val tokens = a.tokens
            if (stubs != null && tokens != null) {
                val indent = line.takeWhile { it == ' ' || it == '\t' }
                val body = bodyBrace(tokens, line0 + 1, col0 + 1)
                val edit = if (body == null) {
                    // No body yet: add one
                    val end = lines[line0].length
                    TextChange(line0, end, line0, end, " {\n" + stubs.joinToString("\n") { "$indent    $it" } + "\n$indent}")
                } else {
                    val (cl, cc) = body
                    val closeLine = lines[cl - 1]
                    if (closeLine.take(cc - 1).isBlank()) TextChange(cl - 1, 0, cl - 1, 0, stubs.joinToString("") { "$indent    $it\n" })
                    else TextChange(cl - 1, cc - 1, cl - 1, cc - 1, "\n" + stubs.joinToString("") { "$indent    $it\n" } + indent)
                }
                fix("Implement the missing members (${stubs.size})", edit)
            }
        }
        return out
    }

    /** The `}` that closes the first `{` at or after (line, col): its line and column (from 1). */
    private fun closingBrace(tokens: List<Token>, line: Int, col: Int): Pair<Int, Int>? {
        val start = tokens.indexOfFirst { it.type == TokenType.LBRACE && (it.pos.line > line || (it.pos.line == line && it.pos.col >= col)) }
        if (start < 0) return null
        var depth = 0
        for (t in tokens.drop(start)) {
            if (t.type == TokenType.LBRACE) depth++
            if (t.type == TokenType.RBRACE && --depth == 0) return t.pos.line to t.pos.col
        }
        return null
    }

    /** The `}` that closes the body of the class declared at (line, col), or null if it has no body. */
    private fun bodyBrace(tokens: List<Token>, line: Int, col: Int): Pair<Int, Int>? {
        val from = tokens.indexOfFirst { it.pos.line > line || (it.pos.line == line && it.pos.col >= col) }
        if (from < 0) return null
        var parens = 0
        for (t in tokens.drop(from)) {
            when (t.type) {
                TokenType.LPAREN -> parens++
                TokenType.RPAREN -> parens--
                TokenType.NEWLINE, TokenType.EOF -> if (parens == 0) return null
                TokenType.LBRACE -> if (parens == 0) return closingBrace(tokens, t.pos.line, t.pos.col)
                else -> {}
            }
        }
        return null
    }

    /** A change replacing all of [old] with [new]. */
    private fun wholeText(old: String, new: String): TextChange {
        val lines = old.lines()
        return TextChange(0, 0, lines.size - 1, lines.last().length, new)
    }

    /** A completion item that also adds an import: shown with where it comes from. */
    private fun importItem(items: MutableMap<String, Map<String, Any?>>, name: String, kind: Int, from: String, change: TextChange, rank: String, key: String = "$from.$name") {
        items.putIfAbsent(key, mapOf(
            "label" to name,
            "kind" to kind,
            "detail" to "import from $from",
            "labelDetails" to mapOf("description" to from),
            "sortText" to "~$rank$name",
            "filterText" to name,
            "additionalTextEdits" to listOf(textEdit(change)),
        ))
    }

    private fun textEdit(c: TextChange) = mapOf("range" to range(c.startLine, c.startCol, c.endLine, c.endCol), "newText" to c.newText)

    /**
     * What other Zyn files offer for import into [uri]: the declarations of a project's files (as open in the
     * editor), or outside projects, of the .zyn files next to it.
     */
    private fun importables(uri: String, a: Analysis): List<ImportableDecl> {
        val root = a.baseDir?.absoluteFile?.normalize() ?: return emptyList()
        val self = fileOf(uri)?.absoluteFile?.normalize()
        val project = synchronized(lock) { projectOf(self) }?.project
        val files = project?.sourceFiles() ?: root.walkTopDown().maxDepth(3).filter { it.isFile && it.name.endsWith(".zyn") && it.name != Project.BUILD_FILE }.sortedBy { it.path }.take(300).toList()
        val out = mutableListOf<ImportableDecl>()
        for (f in files) {
            val abs = f.absoluteFile.normalize()
            if (abs == self) continue
            val rel = abs.relativeToOrNull(root)?.invariantSeparatorsPath ?: continue
            if (rel.startsWith("..")) continue
            val module = rel.removeSuffix(".zyn").replace('/', '.')
            if (!module.split('.').all { it.isNotEmpty() && (it[0].isLetter() || it[0] == '_') && it.all { ch -> ch.isLetterOrDigit() || ch == '_' } }) continue
            val text = docs[uriOf(abs)] ?: try { abs.readText(Charsets.UTF_8) } catch (e: Exception) { continue }
            out += ZynDeclarations.of(module, text)
        }
        return out
    }

    /** The signature of what [callee] names, when the call's own wasn't worked out (it has an unfinished argument). */
    private fun calleeSig(c: Checker, callee: Expr): Sig? = when (callee) {
        is Variable -> when (val sym = c.probedScope?.get(callee.name)) {
            is FnSym -> c.fnSigs[sym.decl]
            is ConstructorSym -> sym.sig
            is BuiltinSym -> sym.sigs.firstOrNull()
            else -> null
        }
        is Get -> c.exprTypes[callee.obj]?.let { t -> c.memberDetails(t).firstOrNull { it.name == callee.name }?.sigs?.firstOrNull() }
        else -> null
    }

    /** Where an expression starts: its leftmost part (`a` in `a.b(c).d`). */
    private fun startOf(e: Expr): Pos = when (e) {
        is Get -> startOf(e.obj)
        is Call -> startOf(e.callee)
        is Index -> startOf(e.obj)
        is Binary -> startOf(e.left)
        else -> e.pos
    }

    /**
     * `value.match`: replaced with `match value {` and a branch for each case of value's type: an enum's variants
     * (with their fields), true and false, null and the rest for a nullable value. Null for other types.
     */
    private fun postfixMatch(c: Checker, type: Type, obj: Expr, text: String, cursor: Pos): Map<String, Any?>? {
        val start = startOf(obj)
        if (start.line != cursor.line) return null
        val lines = text.lines()
        val line = lines[cursor.line - 1]
        val subject = line.substring((start.col - 1).coerceIn(0, line.length), (cursor.col - 1).coerceIn(0, line.length)).replace(Regex("""\s*\??\.\s*[A-Za-z0-9_]*$"""), "")
        val nullable = type is NullableType
        val cases = c.matchCases(nonNull(type)) ?: if (nullable) listOf("_") else return null
        val indent = line.takeWhile { it == ' ' || it == '\t' }
        var tab = 1
        val branches = (if (nullable) listOf("null") else emptyList()) + cases
        val body = branches.joinToString("\n") { "$indent    $it -> \${${tab++}}" }
        // From the start of the value to the cursor (the `.` and what's typed after it go too)
        val wordEnd = line.drop(cursor.col - 1).takeWhile { it.isLetterOrDigit() || it == '_' }.length
        return mapOf(
            "label" to "match", "kind" to 15, "detail" to "match $subject { ${branches.joinToString(", ") { it.substringBefore('(') }} }",
            "insertTextFormat" to 2, "filterText" to "match", "sortText" to "!match",
            "textEdit" to mapOf(
                "range" to range(start.line - 1, start.col - 1, cursor.line - 1, cursor.col - 1 + wordEnd),
                "newText" to "match $subject {\n$body\n$indent}",
            ),
        )
    }

    /** `jimport java.ut|` or `import util.|`: what can come next; inside `{ }`, what the module or package offers. */
    private fun importCompletion(uri: String, path: String, inBraces: Boolean, java: Boolean): Any {
        val a = analyses[uri] ?: current(uri) ?: return emptyList<Any>()
        val items = LinkedHashMap<String, Map<String, Any?>>()
        fun add(label: String, kind: Int, detail: String) { items.putIfAbsent(label, mapOf("label" to label, "kind" to kind, "detail" to detail)) }
        val zyn = if (java) emptyList() else importables(uri, a)
        val javaNames = if (javaClasses && java) JavaClassIndex.all(a.loader?.classpath.orEmpty()) else emptySequence()
        if (inBraces) {
            // import util.text.{|}: the module's declarations; jimport java.util.{|}: the package's classes
            zyn.filter { it.module == path && it.kind != ImportableDecl.Kind.VARIANT && it.kind != ImportableDecl.Kind.EXTENSION }.forEach { add(it.name, 3, it.module) }
            javaNames.filter { it.substringBeforeLast('.') == path }.forEach { add(it.substringAfterLast('.'), 7, path) }
            return items.values.toList()
        }
        val parent = path.substringBeforeLast('.', "")
        val prefix = if (parent.isEmpty()) "" else "$parent."
        for (d in zyn) {
            if (!d.module.startsWith(prefix) && prefix.isNotEmpty()) continue
            val next = d.module.removePrefix(prefix).substringBefore('.')
            add(next, if (d.module == prefix + next) 17 else 19, if (d.module == prefix + next) "module" else "folder")
        }
        for (name in javaNames) {
            if (prefix.isNotEmpty() && !name.startsWith(prefix)) continue
            val rest = name.removePrefix(prefix)
            val next = rest.substringBefore('.')
            if ('.' in rest) add(next, 19, "package") else add(next, 7, name)
        }
        return items.values.toList()
    }

    private fun overloads(n: Int) = if (n > 1) "  (+${n - 1} overload${if (n > 2) "s" else ""})" else ""

    /** The type of a variable called [name] near [line], from the last time the file checked without errors. */
    private fun typeOfName(a: Analysis, name: String, line: Int): Type? {
        val c = a.checker ?: return null
        if (name == "this") return null
        val candidates = a.all.mapNotNull { node ->
            when {
                node is Variable && node.name == name -> c.exprTypes[node]?.let { node.pos to it }
                node is LetStmt && node.name == name -> c.letTypes[node]?.let { node.pos to it }
                node is Param && node.name == name -> c.paramTypes[node]?.let { node.pos to it }
                else -> null
            }
        }
        // The closest one above the cursor, else the first
        return (candidates.filter { it.first.line <= line }.maxByOrNull { it.first.line } ?: candidates.firstOrNull())?.second
    }

    private fun symbols(params: Map<String, Any?>): Any {
        val (uri, _) = where(params + ("position" to mapOf("line" to 0, "character" to 0)))
        val a = current(uri)?.takeIf { it.program != null } ?: lastGood[uri] ?: return emptyList<Any>()
        return programSymbols(uri, a.program.orEmpty())
    }

    /** A file's declarations, as LSP SymbolInformation: top-level ones, and the members of its types. */
    private fun programSymbols(uri: String, program: List<Stmt>): List<Map<String, Any?>> {
        val result = mutableListOf<Map<String, Any?>>()
        fun symbol(name: String, kind: Int, pos: Pos, container: String? = null) {
            val line = pos.line - 1
            val col = pos.col - 1
            result += mapOf("name" to name, "kind" to kind, "containerName" to container,
                "location" to mapOf("uri" to uri, "range" to range(line, col, line, col + name.length)))
        }
        for (s in program) {
            when (s) {
                is FnDecl -> symbol(s.name, 12, s.pos)
                is LetStmt -> symbol(s.name, if (s.mutable) 13 else 14, s.pos)
                is DataDecl -> symbol(s.name, 23, s.pos)
                is EnumDecl -> {
                    symbol(s.name, 10, s.pos)
                    s.variants.forEach { symbol(it.name, 22, it.pos, s.name) }
                }
                is ClassDecl -> {
                    symbol(s.name, if (s.isInterface) 11 else 5, s.pos)
                    for (cp in s.params) if (cp.property) symbol(cp.param.name, 7, cp.param.pos, s.name)
                    for (m in s.members) {
                        when (m) {
                            is FnDecl -> symbol(m.name, 6, m.pos, s.name)
                            is LetStmt -> symbol(m.name, 7, m.pos, s.name)
                            else -> {}
                        }
                    }
                }
                is TestDecl -> symbol("test \"${s.name}\"", 24, s.pos)
                else -> {}
            }
        }
        return result
    }
}

/** [text] with [change] made. */
fun applyChange(text: String, change: TextChange): String {
    val lines = text.lines()
    fun offset(line: Int, col: Int): Int {
        if (line >= lines.size) return text.length
        return lines.take(line).sumOf { it.length + 1 } + col.coerceAtMost(lines[line].length)
    }
    return text.substring(0, offset(change.startLine, change.startCol)) + change.newText + text.substring(offset(change.endLine, change.endCol))
}

/** A request that can't be done; the message tells the user why. */
class RequestFailed(message: String) : Exception(message)
