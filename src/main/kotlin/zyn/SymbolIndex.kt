package zyn

import java.io.File

/**
 * Which declaration each name in the code refers to, for editors: find references, highlighting, rename.
 *
 * A declaration is identified by where the type checker says it is (its file, line and column) and its name
 * (two loop variables of one `for` share a position). Files are named by URI, so the indexes of several files'
 * checks can be merged into one for a whole project.
 */
data class SymbolKey(val uri: String, val line: Int, val col: Int, val name: String)

/** A place a name is written: the declaration itself, or a use of it. Lines and columns start at 1. */
data class Occurrence(val uri: String, val line: Int, val col: Int, val name: String, val isDeclaration: Boolean) {
    fun contains(uri: String, line: Int, col: Int) = this.uri == uri && this.line == line && col >= this.col && col <= this.col + name.length
}

/** What a declaration is, for highlighting and symbol lists: an LSP semantic token type, and whether it can't change. */
data class SymbolKind(val type: String, val readonly: Boolean = false)

class SymbolIndex {
    val occurrences = LinkedHashMap<SymbolKey, LinkedHashSet<Occurrence>>()
    val kinds = HashMap<SymbolKey, SymbolKind>()

    fun add(key: SymbolKey, occurrence: Occurrence) {
        occurrences.getOrPut(key) { LinkedHashSet() } += occurrence
    }

    fun addAll(other: SymbolIndex) {
        for ((k, list) in other.occurrences) list.forEach { add(k, it) }
        kinds.putAll(other.kinds)
    }

    /** The declaration of the name at this place (line and column from 1), if the index knows it. */
    fun keyAt(uri: String, line: Int, col: Int): SymbolKey? =
        occurrences.entries.firstOrNull { (_, list) -> list.any { it.contains(uri, line, col) } }?.key

    fun of(key: SymbolKey): List<Occurrence> = occurrences[key]?.toList().orEmpty()

    companion object {
        /**
         * The index of one check: [program] (the file [mainFile] at [mainUri]) and the files it imports, whose
         * names are relative to [baseDir]. [sources] has the text of each file, to find where declared names are.
         */
        fun build(
            program: List<Stmt>,
            checker: Checker,
            mainFile: String,
            mainUri: String,
            baseDir: File?,
            sources: Map<String, String>,
            modules: Map<String, List<Stmt>>,
        ): SymbolIndex {
            val index = SymbolIndex()
            fun uriOf(file: String): String? = when {
                file.isEmpty() || file == mainFile -> mainUri
                file == PRELUDE_FILE -> null
                baseDir != null -> File(baseDir, file).toPath().toAbsolutePath().normalize().toUri().toString()
                else -> null
            }
            val tokens = HashMap<String, List<Token>>()
            fun tokensOf(file: String): List<Token> = tokens.getOrPut(file) {
                val text = sources[if (file.isEmpty()) mainFile else file] ?: return@getOrPut emptyList()
                Lexer(text, file = file, tolerant = true).tokenize()
            }
            /** Where [name] is written, at or after [from] (a declaration's position is its keyword's). */
            fun nameAt(from: Pos, name: String): Pos? = tokensOf(from.file).firstOrNull {
                it.type == TokenType.IDENTIFIER && it.text == name &&
                    (it.pos.line > from.line || (it.pos.line == from.line && it.pos.col >= from.col))
            }?.pos
            fun key(decl: Pos, name: String): SymbolKey? = uriOf(decl.file)?.let { SymbolKey(it, decl.line, decl.col, name) }

            // Declarations: in this file and in the files it imports
            fun declarations(stmts: List<Stmt>, file: String) {
                // Members of classes are methods and properties; data fields are properties
                val methods = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
                val properties = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
                for (st in stmts) {
                    when (st) {
                        is ClassDecl -> {
                            st.members.forEach { m -> if (m is FnDecl) methods += m; if (m is LetStmt) properties += m }
                            st.params.forEach { if (it.property) properties += it.param }
                        }
                        is DataDecl -> properties.addAll(st.fields)
                        else -> {}
                    }
                }
                fun kindOf(node: Any): SymbolKind? = when (node) {
                    is FnDecl -> SymbolKind(if (node in methods) "method" else "function")
                    is LetStmt -> SymbolKind(if (node in properties) "property" else "variable", readonly = !node.mutable)
                    is Param -> if (node in properties) SymbolKind("property", readonly = true) else SymbolKind("parameter", readonly = true)
                    is ClassDecl -> SymbolKind(if (node.isInterface) "interface" else "class")
                    is DataDecl -> SymbolKind("struct")
                    is EnumDecl -> SymbolKind("enum")
                    is EnumVariantDecl -> SymbolKind("enumMember", readonly = true)
                    is ForStmt, is NamePattern -> SymbolKind("variable", readonly = true)
                    else -> null
                }
                for (node in SourceIndex(stmts).all) {
                    val found: List<Pair<Pos, String>> = when (node) {
                        is FnDecl -> listOf(node.pos to node.name)
                        is LetStmt -> listOf(node.pos to node.name)
                        is Param -> listOf(node.pos to node.name)
                        is ClassDecl -> listOf(node.pos to node.name)
                        is DataDecl -> listOf(node.pos to node.name)
                        is EnumDecl -> listOf(node.pos to node.name)
                        is EnumVariantDecl -> listOf(node.pos to node.name)
                        is ForStmt -> node.names.map { node.pos to it }
                        is NamePattern -> if (node.name[0].isLowerCase()) listOf(node.pos to node.name) else emptyList()
                        else -> emptyList()
                    }
                    for ((pos, name) in found) {
                        val p = if (pos.file.isEmpty()) pos.copy(file = file) else pos
                        val k = key(p, name) ?: continue
                        val at = nameAt(p, name) ?: continue
                        index.add(k, Occurrence(k.uri, at.line, at.col, name, isDeclaration = true))
                        kindOf(node)?.let { index.kinds[k] = it }
                    }
                }
            }
            declarations(program, mainFile)
            for ((file, stmts) in modules) declarations(stmts, file)

            // Uses: every name the checker resolved to a declaration
            for ((node, decl) in checker.definitions) {
                val (name, pos) = when (node) {
                    is Variable -> node.name to node.pos
                    is Get -> node.name to node.pos
                    is NamedType -> node.name to node.pos
                    is NamePattern -> node.name to node.pos
                    is ConstructorPattern -> node.path.last() to (if (node.path.size == 1) node.pos else nameAt(node.pos, node.path.last()) ?: continue)
                    else -> continue
                }
                if (name.isEmpty()) continue
                val k = key(if (decl.file.isEmpty()) decl.copy(file = mainFile) else decl, name) ?: continue
                val uri = uriOf(pos.file) ?: continue
                index.add(k, Occurrence(uri, pos.line, pos.col, name, isDeclaration = false))
            }

            // Named arguments name a parameter of what's called: User(age = 3), greet(loud = true), u.copy(age = 4)
            val declsAt = HashMap<Triple<String, Int, Int>, Any>()
            val dataByName = HashMap<String, DataDecl>()
            val calls = mutableListOf<Call>()
            for ((file, stmts) in modules.toList() + (mainFile to program)) {
                val idx = SourceIndex(stmts)
                for (node in idx.all) {
                    val pos = when (node) {
                        is FnDecl -> node.pos
                        is DataDecl -> node.pos.also { dataByName[node.name] = node }
                        is ClassDecl -> node.pos
                        is EnumVariantDecl -> node.pos
                        else -> continue
                    }
                    declsAt[Triple(pos.file.ifEmpty { file }, pos.line, pos.col)] = node
                }
                calls += idx.callees.values
            }
            for (call in calls) {
                if (call.namedPos.isEmpty()) continue
                val callee = call.callee
                val def = checker.definitions[callee]
                val target = def?.let { declsAt[Triple(it.file.ifEmpty { mainFile }, it.line, it.col)] }
                    ?: if (callee is Get && callee.name == "copy") {
                        (checker.exprTypes[callee.obj]?.let { norm(nonNull(it)) } as? SimpleType)?.let { dataByName[it.name] }
                    } else null
                val params: List<Param> = when (target) {
                    is FnDecl -> target.params
                    is DataDecl -> target.fields
                    is ClassDecl -> target.params.map { it.param }
                    is EnumVariantDecl -> target.fields.orEmpty()
                    else -> continue
                }
                for ((i, arg) in call.named.withIndex()) {
                    val p = params.firstOrNull { it.name == arg.first } ?: continue
                    val use = call.namedPos.getOrNull(i) ?: continue
                    val k = key(p.pos, p.name) ?: continue
                    val uri = uriOf(use.file) ?: continue
                    index.add(k, Occurrence(uri, use.line, use.col, p.name, isDeclaration = false))
                }
            }

            // `import geometry.{Point, distance}` names declarations of the imported file
            for (stmt in program + modules.values.flatten()) {
                if (stmt !is ImportStmt || stmt.java || stmt.names == null) continue
                val file = stmt.path.joinToString("/") + ".zyn"
                val decls = modules[file] ?: continue
                for ((name, pos) in stmt.names) {
                    val decl = decls.firstOrNull { d ->
                        when (d) {
                            is FnDecl -> d.name == name && d.receiver == null
                            is LetStmt -> d.name == name
                            is ClassDecl -> d.name == name
                            is DataDecl -> d.name == name
                            is EnumDecl -> d.name == name
                            else -> false
                        }
                    } ?: continue
                    val k = key(if (decl.pos.file.isEmpty()) decl.pos.copy(file = file) else decl.pos, name) ?: continue
                    val uri = uriOf(pos.file.ifEmpty { stmt.pos.file }) ?: continue
                    index.add(k, Occurrence(uri, pos.line, pos.col, name, isDeclaration = false))
                }
            }
            return index
        }
    }
}
