package zyn

/**
 * Prints a syntax tree exactly as the compiler written in Zyn prints its own (compiler/src/debug.zyn), so
 * SelfHostTest can compare the two parsers.
 */
class TreeDump {
    private val out = StringBuilder()
    private var depth = 0

    fun program(statements: List<Stmt>): String {
        statements("program", statements)
        return out.toString()
    }

    private fun line(label: String, text: String) {
        out.append("  ".repeat(depth))
        if (label.isNotEmpty()) out.append(label).append(": ")
        out.append(text).append("\n")
    }

    private fun node(label: String, text: String, children: () -> Unit) {
        line(label, text)
        depth++
        children()
        depth--
    }

    private fun statements(label: String, list: List<Stmt>) = node(label, "${list.size}") { list.forEach { stmt("", it) } }
    private fun exprs(label: String, list: List<Expr>) = node(label, "${list.size}") { list.forEach { expr("", it) } }
    private fun named(label: String, list: List<Pair<String, Expr>>) = node(label, "${list.size}") { list.forEach { (n, e) -> expr(n, e) } }

    private fun params(label: String, list: List<Param>) = node(label, "${list.size}") {
        for (p in list) node("", "param ${p.name} ${optType(p.type)} ${at(p.pos)} vararg=${p.vararg}") { optExpr("default", p.default) }
    }

    private fun annotations(list: List<Annotation>) {
        if (list.isEmpty()) return
        node("annotations", "${list.size}") {
            for (a in list) node("", "@${a.name} ${at(a.pos)}") { named("args", a.args) }
        }
    }

    private fun block(label: String, b: Block) = node(label, "block ${at(b.pos)}") { statements("statements", b.statements) }

    private fun optExpr(label: String, e: Expr?) = if (e == null) line(label, "none") else expr(label, e)

    private fun expr(label: String, e: Expr) {
        when (e) {
            is IntLit -> line(label, "Int ${e.value} ${at(e.pos)}")
            is FloatLit -> line(label, "Float ${e.value} ${at(e.pos)}")
            is StringLit -> line(label, "String ${quote(e.value)} ${at(e.pos)}")
            is CharLit -> line(label, "Char ${e.value.code} ${at(e.pos)}")
            is BoolLit -> line(label, "Bool ${e.value} ${at(e.pos)}")
            is Variable -> line(label, "Var ${e.name} ${at(e.pos)}")
            is NullLit -> line(label, "Null ${at(e.pos)}")
            is ThisExpr -> line(label, "This ${at(e.pos)}")
            is SuperExpr -> line(label, "Super ${at(e.pos)}")
            is Unary -> node(label, "Unary ${e.op.type} ${at(e.pos)}") { expr("operand", e.operand) }
            is Binary -> node(label, "Binary ${e.op.type} ${at(e.pos)}") {
                expr("left", e.left)
                expr("right", e.right)
            }
            is Call -> {
                val typeArgs = e.typeArgs.joinToString(", ") { typeText(it) }
                val namedPos = e.namedPos.joinToString(" ") { at(it) }
                node(label, "Call ${at(e.pos)} typeArgs=[$typeArgs] namedPos=[$namedPos]") {
                    expr("callee", e.callee)
                    exprs("args", e.args)
                    named("named", e.named)
                }
            }
            is IsExpr -> node(label, "Is ${typeText(e.target)} ${at(e.pos)}") { expr("value", e.value) }
            is StringTemplate -> node(label, "Template ${at(e.pos)}") {
                for (part in e.parts) if (part is String) line("", "text ${quote(part)}") else expr("", part as Expr)
            }
            is Get -> node(label, "Get ${e.name} safe=${e.safe} ${at(e.pos)}") { expr("obj", e.obj) }
            is Index -> node(label, "Index ${at(e.pos)}") {
                expr("obj", e.obj)
                expr("index", e.index)
            }
            is ListLit -> node(label, "List ${at(e.pos)}") { exprs("items", e.items) }
            is MapLit -> node(label, "Map ${at(e.pos)}") {
                for ((k, v) in e.entries) node("", "entry") {
                    expr("key", k)
                    expr("value", v)
                }
            }
            is TryExpr -> node(label, "Try ${at(e.pos)}") { expr("value", e.value) }
            is RangeExpr -> node(label, "Range inclusive=${e.inclusive} ${at(e.pos)}") {
                expr("start", e.start)
                expr("end", e.end)
            }
            is IfExpr -> node(label, "If ${at(e.pos)}") {
                expr("condition", e.condition)
                block("then", e.thenBlock)
                if (e.elseBlock == null) line("else", "none") else block("else", e.elseBlock)
            }
            is Lambda -> node(label, "Lambda ${at(e.pos)}") {
                if (e.params == null) line("params", "none") else params("params", e.params)
                block("body", e.body)
            }
            is MatchExpr -> node(label, "Match ${at(e.pos)}") {
                optExpr("subject", e.subject)
                for (arm in e.arms) node("", "arm ${at(arm.pos)}") {
                    if (arm.pattern == null) line("pattern", "none") else pattern("pattern", arm.pattern)
                    optExpr("condition", arm.condition)
                    optExpr("guard", arm.guard)
                    block("body", arm.body)
                }
            }
        }
    }

    private fun pattern(label: String, p: Pattern) {
        when (p) {
            is WildcardPattern -> line(label, "_ ${at(p.pos)}")
            is LiteralPattern -> line(label, "lit ${litText(p.value)} ${at(p.pos)}")
            is RangePattern -> line(label, "range ${litText(p.start)} ${litText(p.end)} inclusive=${p.inclusive} ${at(p.pos)}")
            is NamePattern -> line(label, "name ${p.name} ${at(p.pos)}")
            is ConstructorPattern -> if (p.args == null) {
                line(label, "ctor ${p.path.joinToString(".")} ${at(p.pos)} args=none")
            } else {
                node(label, "ctor ${p.path.joinToString(".")} ${at(p.pos)} args=${p.args.size}") { p.args.forEach { pattern("", it) } }
            }
        }
    }

    private fun stmt(label: String, s: Stmt) {
        when (s) {
            is LetStmt -> node(label, "Let ${s.name} mutable=${s.mutable} type=${optType(s.type)} ${at(s.pos)}") {
                expr("value", s.value)
                annotations(s.annotations)
            }
            is AssignStmt -> node(label, "Assign ${s.op.type} ${at(s.pos)}") {
                expr("target", s.target)
                expr("value", s.value)
            }
            is ExprStmt -> node(label, "ExprStmt ${at(s.pos)}") { expr("expr", s.expr) }
            is WhileStmt -> node(label, "While ${at(s.pos)}") {
                expr("condition", s.condition)
                block("body", s.body)
            }
            is ForStmt -> node(label, "For ${s.names.joinToString(",")} ${at(s.pos)}") {
                expr("iterable", s.iterable)
                block("body", s.body)
            }
            is BreakStmt -> line(label, "Break ${at(s.pos)}")
            is ContinueStmt -> line(label, "Continue ${at(s.pos)}")
            is FnDecl -> node(label, "Fn ${s.name} ${at(s.pos)} expressionBody=${s.expressionBody} receiver=${optType(s.receiver)} " +
                "returns=${optType(s.returnType)} typeParams=${typeParams(s.typeParams)} open=${s.isOpen} override=${s.isOverride} abstract=${s.isAbstract}") {
                params("params", s.params)
                block("body", s.body)
                annotations(s.annotations)
            }
            is ReturnStmt -> node(label, "Return ${at(s.pos)}") { optExpr("value", s.value) }
            is DataDecl -> node(label, "Data ${s.name} ${at(s.pos)} typeParams=${typeParams(s.typeParams)}") { params("fields", s.fields) }
            is EnumDecl -> node(label, "Enum ${s.name} ${at(s.pos)} typeParams=${typeParams(s.typeParams)}") {
                for (v in s.variants) node("", "variant ${v.name} ${at(v.pos)}") {
                    if (v.fields == null) line("fields", "none") else params("fields", v.fields)
                }
            }
            is ClassDecl -> node(label, "Class ${s.name} ${at(s.pos)} open=${s.isOpen} interface=${s.isInterface} typeParams=${typeParams(s.typeParams)}") {
                node("params", "${s.params.size}") {
                    for (cp in s.params) node("", "classParam property=${cp.property} mutable=${cp.mutable}") { params("param", listOf(cp.param)) }
                }
                node("supers", "${s.supers.size}") {
                    for (sup in s.supers) node("", "super ${typeText(sup.type)} ${at(sup.pos)}") {
                        if (sup.args == null) line("args", "none") else exprs("args", sup.args)
                        named("named", sup.named)
                    }
                }
                statements("members", s.members)
                annotations(s.annotations)
            }
            is InitBlock -> node(label, "Init ${at(s.pos)}") { block("body", s.body) }
            is ImportStmt -> {
                fun alias(name: String) = s.aliases[name]?.let { " as " + it.first + at(it.second) } ?: ""
                val names = s.names?.let { list -> "[" + list.joinToString(", ") { it.first + at(it.second) + alias(it.first) } + "]" } ?: "none"
                val whole = if (s.names == null) alias(s.path.last()) else ""
                line(label, "${if (s.java) "JavaImport" else "Import"} ${s.path.joinToString(".")}$whole ${at(s.pos)} names=$names")
            }
            is TestDecl -> node(label, "Test ${quote(s.name)} ${at(s.pos)}") { block("body", s.body) }
        }
    }

    private fun at(p: Pos) = "@${p.line}:${p.col}"

    private fun typeText(t: TypeRef): String = when (t) {
        is NamedType -> t.name + at(t.pos) + (if (t.args.isEmpty()) "" else "<" + t.args.joinToString(", ") { typeText(it) } + ">") +
            (if (t.nullable) "?" else "")
        is FunctionType -> "(" + t.params.joinToString(", ") { typeText(it) } + ")" + at(t.pos) + " -> " + typeText(t.returns)
    }

    private fun optType(t: TypeRef?) = if (t == null) "-" else typeText(t)

    private fun typeParams(list: List<TypeParam>) =
        "[" + list.joinToString(", ") { it.name + (if (it.bound == null) "" else ":${it.bound}") + at(it.pos) } + "]"

    private fun litText(v: Any): String = when (v) {
        is Long -> "int $v"
        is Double -> "float $v"
        is String -> "str ${quote(v)}"
        is Char -> "char ${v.code}"
        is Boolean -> "bool $v"
        else -> "null"
    }

    companion object {
        fun quote(text: String): String = buildString {
            append('"')
            for (c in text) {
                when {
                    c == '\\' -> append("\\\\")
                    c == '"' -> append("\\\"")
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c.code < 32 -> append("\\x${c.code}")
                    else -> append(c)
                }
            }
            append('"')
        }
    }
}
