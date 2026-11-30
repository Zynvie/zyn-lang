package zyn

/*
 * Which names lambdas and nested functions use, so the compilers know what to capture.
 *
 * It works on names and is generous: it may say a lambda uses an outer `x` when the lambda only uses its
 * own inner `x`. That's harmless (the compiler captures something it doesn't need); missing a name wouldn't be.
 */
object FreeVars {
    /** Every name read or assigned anywhere inside [stmts], including inside nested lambdas. */
    fun usedNames(stmts: List<Stmt>): Set<String> = mutableSetOf<String>().also { names -> stmts.forEach { stmt(it, names) } }

    fun usedNames(e: Expr): Set<String> = mutableSetOf<String>().also { expr(e, it) }

    /**
     * The names used inside lambdas and nested functions in [stmts] (not counting [stmts] itself).
     * A `var` with one of these names must be stored in a cell, so the lambda and the outside share it.
     */
    fun capturedInside(stmts: List<Stmt>): Set<String> {
        val result = mutableSetOf<String>()
        fun visitExpr(e: Expr) = walkExpr(e) { node ->
            if (node is Lambda) result += usedNames(node.body.statements)
        }
        fun visitStmt(s: Stmt) {
            if (s is FnDecl) {
                result += usedNames(s.body.statements)
                s.params.forEach { p -> p.default?.let { result += usedNames(it) } }
            } else {
                walkStmt(s, ::visitExpr, ::visitStmt)
            }
        }
        stmts.forEach(::visitStmt)
        return result
    }

    private fun stmt(s: Stmt, names: MutableSet<String>) {
        when (s) {
            is AssignStmt -> (s.target as? Variable)?.let { names += it.name }
            is FnDecl -> names += s.name
            else -> {}
        }
        walkStmt(s, { expr(it, names) }, { stmt(it, names) })
    }

    private fun expr(e: Expr, names: MutableSet<String>) {
        walkExpr(e) { node ->
            if (node is Variable) names += node.name
            if (node is Lambda) node.body.statements.forEach { stmt(it, names) }
        }
    }

    /** Calls [visit] on [e] and every expression inside it (not inside lambda bodies; those are statements). */
    fun walkExpr(e: Expr, visit: (Expr) -> Unit) {
        visit(e)
        fun go(x: Expr) = walkExpr(x, visit)
        fun block(b: Block) = b.statements.forEach { s -> walkStmt(s, ::go) { inner -> walkStmtDeep(inner, visit) } }
        when (e) {
            is Unary -> go(e.operand)
            is Binary -> { go(e.left); go(e.right) }
            is Call -> { go(e.callee); e.args.forEach(::go); e.named.forEach { go(it.second) } }
            is StringTemplate -> e.parts.forEach { if (it is Expr) go(it) }
            is Get -> go(e.obj)
            is Index -> { go(e.obj); go(e.index) }
            is RangeExpr -> { go(e.start); go(e.end) }
            is IfExpr -> { go(e.condition); block(e.thenBlock); e.elseBlock?.let(::block) }
            is ListLit -> e.items.forEach(::go)
            is MapLit -> e.entries.forEach { go(it.first); go(it.second) }
            is MatchExpr -> {
                e.subject?.let(::go)
                for (arm in e.arms) {
                    arm.condition?.let(::go)
                    arm.guard?.let(::go)
                    block(arm.body)
                }
            }
            is TryExpr -> go(e.value)
            is IsExpr -> go(e.value)
            is Lambda -> {} // the caller decides whether to look inside
            else -> {}
        }
    }

    private fun walkStmtDeep(s: Stmt, visit: (Expr) -> Unit) {
        walkStmt(s, { walkExpr(it, visit) }) { walkStmtDeep(it, visit) }
    }

    /** Calls [onExpr] on the expressions directly in [s], and [onStmt] on the statements in its blocks. */
    fun walkStmt(s: Stmt, onExpr: (Expr) -> Unit, onStmt: (Stmt) -> Unit) {
        when (s) {
            is ExprStmt -> onExpr(s.expr)
            is LetStmt -> onExpr(s.value)
            is AssignStmt -> {
                if (s.target !is Variable) onExpr(s.target)
                onExpr(s.value)
            }
            is ReturnStmt -> s.value?.let(onExpr)
            is WhileStmt -> { onExpr(s.condition); s.body.statements.forEach(onStmt) }
            is ForStmt -> { onExpr(s.iterable); s.body.statements.forEach(onStmt) }
            is FnDecl -> { s.body.statements.forEach(onStmt); s.params.forEach { p -> p.default?.let(onExpr) } }
            is TestDecl -> s.body.statements.forEach(onStmt)
            is InitBlock -> s.body.statements.forEach(onStmt)
            else -> {}
        }
    }
}
