package zyn

import zyn.TokenType.*

/**
 * Turns tokens into an AST using recursive descent.
 *
 * Operator precedence, lowest to highest:
 *   ||   &&   == !=   < <= > >=   + -   * / %   unary - !   calls
 */
class Parser(private val tokens: List<Token>) {
    private var current = 0

    fun parseProgram(): List<Stmt> {
        val statements = mutableListOf<Stmt>()
        skipNewlines()
        while (!check(EOF)) {
            statements += statement()
            endOfStatement()
            skipNewlines()
        }
        return statements
    }

    // ---- Statements ------------------------------------------------------

    private fun statement(): Stmt = when {
        match(LET) -> letStatement(mutable = false)
        match(VAR) -> letStatement(mutable = true)
        else -> expressionOrAssignment()
    }

    private fun letStatement(mutable: Boolean): Stmt {
        val keyword = previous()
        val name = consume(IDENTIFIER, "Expected a variable name after '${keyword.text}'")
        val type = if (match(COLON)) typeRef() else null
        if (!check(EQ)) {
            throw syntaxError("Variables need a starting value, like: ${keyword.text} ${name.text} = ...", peek().pos)
        }
        advance()
        return LetStmt(name.text, mutable, type, expression(), keyword.pos)
    }

    private val assignmentOps = setOf(EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ)

    private fun expressionOrAssignment(): Stmt {
        val expr = expression()
        if (peek().type in assignmentOps) {
            val op = advance()
            if (expr !is Variable) throw syntaxError("Only variables can be assigned to", expr.pos)
            return AssignStmt(expr.name, op, expression(), expr.pos)
        }
        return ExprStmt(expr, expr.pos)
    }

    private fun endOfStatement() {
        if (match(NEWLINE) || check(EOF)) return
        val token = peek()
        val upcoming = notSupportedYet[token.type]
        if (upcoming != null) throw syntaxError("${token.describe()} is not supported yet (coming in $upcoming)", token.pos)
        throw syntaxError("Expected a new line after this statement, but found ${token.describe()}", token.pos)
    }

    /** Syntax the lexer understands but the parser doesn't yet, mapped to the milestone that adds it. */
    private val notSupportedYet = mapOf(
        DOT_DOT to "M2", DOT_DOT_LT to "M2", LBRACE to "M2",
        PIPE to "M3", ARROW to "M3",
        LBRACKET to "M4", DOT to "M4",
        QUESTION_DOT to "M6", QUESTION_QUESTION to "M6", IS to "M6",
    )

    // ---- Types -----------------------------------------------------------

    private fun typeRef(): TypeRef {
        val name = consume(IDENTIFIER, "Expected a type name")
        val args = mutableListOf<TypeRef>()
        if (match(LT)) {
            do { args += typeRef() } while (match(COMMA))
            consume(GT, "Expected '>' to close the type arguments")
        }
        val nullable = match(QUESTION)
        return TypeRef(name.text, args, nullable, name.pos)
    }

    // ---- Expressions -----------------------------------------------------

    private fun expression(): Expr = or()

    private fun or() = binaryLeft(::and, OR_OR)
    private fun and() = binaryLeft(::equality, AND_AND)
    private fun equality() = binaryLeft(::comparison, EQ_EQ, BANG_EQ)
    private fun comparison() = binaryLeft(::additive, LT, LT_EQ, GT, GT_EQ)
    private fun additive() = binaryLeft(::multiplicative, PLUS, MINUS)
    private fun multiplicative() = binaryLeft(::unary, STAR, SLASH, PERCENT)

    /** Parses a left-associative chain like `a + b - c`. */
    private fun binaryLeft(operand: () -> Expr, vararg ops: TokenType): Expr {
        var left = operand()
        while (peek().type in ops) {
            val op = advance()
            val right = operand()
            left = Binary(left, op, right, op.pos)
        }
        return left
    }

    private fun unary(): Expr {
        if (check(MINUS) || check(BANG)) {
            val op = advance()
            return Unary(op, unary(), op.pos)
        }
        return call()
    }

    private fun call(): Expr {
        var expr = primary()
        while (check(LPAREN)) {
            val paren = advance()
            val args = mutableListOf<Expr>()
            if (!check(RPAREN)) {
                do {
                    if (check(RPAREN)) break // trailing comma
                    args += expression()
                } while (match(COMMA))
            }
            consume(RPAREN, "Expected ')' after the arguments")
            expr = Call(expr, args, paren.pos)
        }
        return expr
    }

    private fun primary(): Expr {
        val token = peek()
        return when (token.type) {
            INT -> { advance(); IntLit(token.literal as Long, token.pos) }
            FLOAT -> { advance(); FloatLit(token.literal as Double, token.pos) }
            STRING -> { advance(); StringLit(token.literal as String, token.pos) }
            CHAR -> { advance(); CharLit(token.literal as Char, token.pos) }
            TRUE -> { advance(); BoolLit(true, token.pos) }
            FALSE -> { advance(); BoolLit(false, token.pos) }
            IDENTIFIER -> { advance(); Variable(token.text, token.pos) }
            LPAREN -> {
                advance()
                val expr = expression()
                consume(RPAREN, "Expected ')'")
                expr
            }
            else -> {
                val upcoming = notSupportedYet[token.type]
                    ?: keywordMilestones[token.type]
                if (upcoming != null) {
                    throw syntaxError("${token.describe()} is not supported yet (coming in $upcoming)", token.pos)
                }
                throw syntaxError("Expected an expression, but found ${token.describe()}", token.pos)
            }
        }
    }

    private val keywordMilestones = mapOf(
        IF to "M2", WHILE to "M2", FOR to "M2", BREAK to "M2", CONTINUE to "M2",
        FN to "M3", RETURN to "M3",
        DATA to "M5", ENUM to "M5", MATCH to "M5",
        NULL to "M6",
        CLASS to "M7", INTERFACE to "M7", OPEN to "M7", OVERRIDE to "M7", THIS to "M7",
        TRY to "M8",
        IMPORT to "M9", TEST to "M9",
    )

    // ---- Helpers ---------------------------------------------------------

    private fun peek() = tokens[current]
    private fun previous() = tokens[current - 1]
    private fun check(type: TokenType) = peek().type == type
    private fun advance(): Token = tokens[current].also { if (it.type != EOF) current++ }

    private fun match(type: TokenType): Boolean {
        if (!check(type)) return false
        advance()
        return true
    }

    private fun consume(type: TokenType, message: String): Token {
        if (check(type)) return advance()
        throw syntaxError("$message, but found ${peek().describe()}", peek().pos)
    }

    private fun skipNewlines() {
        while (match(NEWLINE)) { }
    }
}
