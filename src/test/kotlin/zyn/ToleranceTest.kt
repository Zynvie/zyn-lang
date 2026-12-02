package zyn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The tolerant lexer and parser, for editors: unfinished code still gives a tree, and every error is found. */
class ToleranceTest {
    private class Parsed(val program: List<Stmt>, val errors: List<ZynError>)

    private fun parse(source: String): Parsed {
        val lexer = Lexer(source.trimIndent(), file = "t.zyn", tolerant = true)
        val parser = Parser(lexer.tokenize(), tolerant = true)
        val program = parser.parseProgram()
        return Parsed(program, lexer.errors + parser.errors)
    }

    private fun Parsed.lines() = errors.map { it.pos!!.line }.sorted()

    /** Every expression in the program (for finding the stand-ins). */
    private fun exprs(stmts: List<Stmt>): List<Expr> {
        val out = mutableListOf<Expr>()
        SourceIndex(stmts).byPos.values.flatten().filterIsInstance<Expr>().forEach { out += it }
        return out
    }

    @Test
    fun `unfinished code keeps the rest of the file`() {
        val p = parse("""
            data User(name: String, age: Int)
            fn greet(u: User): String {
                let a = u.
                if u.age > 3
                foo(u.name,
                let ok = u.name.length
                println(&)
                return "hi"
            }
            let x =
            fn after(): Int = 4
        """)
        // Every problem is found, each on its own line
        assertEquals(listOf(3, 4, 5, 7, 10), p.lines(), p.errors.joinToString("\n") { "${it.pos} ${it.message}" })
        val names = p.program.map { (it as? FnDecl)?.name ?: (it as? LetStmt)?.name ?: (it as? DataDecl)?.name }
        assertEquals(listOf("User", "greet", "x", "after"), names)
        // Inside greet: `let a = u.` (with an empty name), the if (with an empty body), foo(...), let ok, println() and return
        val greet = p.program[1] as FnDecl
        assertEquals(6, greet.body.statements.size, greet.body.statements.toString())
        val a = greet.body.statements[0] as LetStmt
        assertEquals("", (a.value as Get).name)
        assertTrue(greet.body.statements[1] is ExprStmt && (greet.body.statements[1] as ExprStmt).expr is IfExpr)
        assertTrue(greet.body.statements[3] is LetStmt)
    }

    @Test
    fun `strings, characters and interpolations`() {
        val p = parse("""
            let a = "never closed
            let b = 'x
            let c = "x {a.} y"
            let d = 1
        """)
        assertEquals(listOf(1, 2, 3), p.lines())
        assertEquals(listOf("a", "b", "c", "d"), p.program.map { (it as LetStmt).name })
        assertTrue(exprs(p.program).any { it is Get && it.name == "" })
    }

    @Test
    fun `an unclosed block ends at the end of the file`() {
        val p = parse("""
            fn f() {
                if true {
                    println(1)
        """)
        assertEquals(2, p.errors.size)
        val f = p.program.single() as FnDecl
        assertTrue(((f.body.statements.single() as ExprStmt).expr as IfExpr).thenBlock.statements.size == 1)
    }

    @Test
    fun `the type checker sees what the parser kept`() {
        val p = parse("""
            data User(name: String, age: Int)
            fn greet(u: User) {
                let n = u.
                println(n)
            }
        """)
        val checker = Checker()
        val errors = checker.check(p.program, preludeProgram())
        // The missing name isn't reported again, but u's type is known (for completion)
        assertTrue(errors.none { "''" in it.message }, errors.toString())
        val get = exprs(p.program).filterIsInstance<Get>().singleOrNull { it.name == "" } ?: error(SourceIndex(p.program).byPos.toString() + p.program)
        assertEquals("User", show(checker.exprTypes[get.obj]!!))
    }

    @Test
    fun `without tolerance, the first error stops the parse as before`() {
        assertFailsWith<ZynError> { Parser(Lexer("let a = u.\nlet b = 1").tokenize()).parseProgram() }
        assertFailsWith<ZynError> { Lexer("let a = \"x").tokenize() }
    }
}
