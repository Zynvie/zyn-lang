package zyn

import zyn.TokenType.*

/**
 * Turns tokens into an AST using recursive descent.
 *
 * Operator precedence, lowest to highest:
 *   |>   ||   &&   == !=   < <= > >=   ??   .. ..<   + -   * / %   unary - !   calls, .member, [index]
 */
/**
 * [signatures] = true parses the built-in function signatures (receivers, vararg, no bodies).
 *
 * [tolerant] = true is for editors, where code is usually unfinished: syntax errors are collected in [errors]
 * instead of stopping the parse. A statement with an error is skipped (up to the next line or the end of its
 * block), and small gaps are filled so the code around the cursor still has a tree: a missing name after `.`
 * becomes `x.` with an empty name, a missing expression an empty Variable, a missing `)`, `]` or `{ }` is
 * taken as there. Empty names never mean anything, so the checker doesn't report them again.
 */
class Parser(private val tokens: List<Token>, private val signatures: Boolean = false, private val tolerant: Boolean = false) {
    private var current = 0

    /** Syntax errors found, when [tolerant]. */
    val errors = mutableListOf<ZynError>()

    /** A mistake: stops the parse, or with [tolerant] is noted and the parse goes on. */
    private fun problem(message: String, pos: Pos) {
        val e = syntaxError(message, pos)
        if (!tolerant) throw e
        if (errors.none { it.pos == e.pos }) errors += e
    }

    /**
     * Parses something that may fail. With [tolerant], a syntax error is noted, the parser's state is put back,
     * the rest of the statement is skipped, and null is returned.
     */
    private fun <T : Any> recovering(parse: () -> T): T? {
        if (!tolerant) return parse()
        val start = current
        val saved = listOf(loopDepth, blockDepth)
        val savedFlags = listOf(inFunction, inLambda, allowTrailingLambda)
        return try {
            parse()
        } catch (e: ZynError) {
            if (errors.none { it.pos == e.pos }) errors += e
            loopDepth = saved[0]; blockDepth = saved[1]
            inFunction = savedFlags[0]; inLambda = savedFlags[1]; allowTrailingLambda = savedFlags[2]
            if (current == start) advance()
            synchronize()
            null
        }
    }

    /** Skips to the start of the next statement: past the next line break, or up to the `}` of this block. */
    private fun synchronize() {
        var depth = 0
        while (!check(EOF)) {
            when (peek().type) {
                NEWLINE -> if (depth == 0) { advance(); return }
                LBRACE, LPAREN, LBRACKET -> depth++
                RBRACE -> { if (depth == 0) return; depth-- }
                RPAREN, RBRACKET -> if (depth > 0) depth--
                else -> {}
            }
            advance()
        }
    }

    /** A closing `)` or `]`: with [tolerant], a missing one is noted and taken as there. */
    private fun close(type: TokenType, message: String) {
        if (match(type)) return
        if (!tolerant) throw syntaxError("$message, but found ${peek().describe()}", peek().pos)
        problem(message, previous().let { Pos(it.pos.line, it.pos.col + maxOf(it.text.length, 1), it.pos.file) })
    }

    /** What kind of code we're inside, so `break` and `return` can be checked. */
    private var loopDepth = 0
    private var inFunction = false
    private var inLambda = false
    private var blockDepth = 0

    /**
     * False while parsing an `if`/`while`/`for` header, where `{` starts the body,
     * not a trailing lambda. Parentheses turn it back on: `if list.any({ it > 3 }) { ... }`
     */
    private var allowTrailingLambda = true

    fun parseProgram(): List<Stmt> {
        val statements = mutableListOf<Stmt>()
        skipNewlines()
        while (!check(EOF)) {
            if ((check(IMPORT) || check(JIMPORT)) && statements.any { it !is ImportStmt }) {
                problem("Imports must come at the top of the file", peek().pos)
            }
            val stmt = recovering { statement() }
            if (stmt != null) {
                statements += stmt
                recovering { endOfStatement() }
            }
            skipNewlines()
        }
        return statements
    }

    /** Parses the code inside a string interpolation, which must be exactly one expression. */
    fun parseInterpolation(): Expr {
        skipNewlines()
        if (check(EOF)) throw syntaxError("Empty {} in a string", peek().pos)
        val expr = expression()
        skipNewlines()
        if (!check(EOF)) throw syntaxError("Expected '}' to end the interpolation, but found ${peek().describe()}", peek().pos)
        return expr
    }

    // ---- Statements ------------------------------------------------------

    private fun statement(): Stmt = when {
        check(AT) -> annotated { statement() }
        match(LET) -> letStatement(mutable = false)
        match(VAR) -> letStatement(mutable = true)
        match(FN) -> function()
        check(IMPORT) || check(JIMPORT) -> importStatement()
        check(TEST) -> testDeclaration()
        check(DATA) || check(ENUM) || check(CLASS) || check(INTERFACE) || (check(OPEN) && tokens[current + 1].type == CLASS) -> {
            val keyword = advance()
            if (blockDepth > 0) problem("'${keyword.text}' types must be declared at the top level of a file", keyword.pos)
            when (keyword.type) {
                DATA -> dataDeclaration()
                ENUM -> enumDeclaration()
                OPEN -> { advance(); classDeclaration(keyword, isOpen = true, isInterface = false) }
                CLASS -> classDeclaration(keyword, isOpen = false, isInterface = false)
                else -> classDeclaration(keyword, isOpen = false, isInterface = true)
            }
        }
        check(OPEN) || check(OVERRIDE) -> throw syntaxError("'${peek().text}' can only be used inside a class", peek().pos)
        match(RETURN) -> returnStatement()
        match(WHILE) -> whileStatement()
        match(FOR) -> forStatement()
        check(BREAK) || check(CONTINUE) -> breakOrContinue()
        check(LBRACE) && !startsLambdaWithParams() ->
            throw syntaxError("A block can't stand on its own. Use it with if, while or for", peek().pos)
        else -> expressionOrAssignment()
    }

    /** Annotations, then the declaration they belong to: `@EventHandler fn onJoin(...)` */
    private fun annotated(declaration: () -> Stmt): Stmt {
        val annotations = mutableListOf<Annotation>()
        while (check(AT)) {
            val at = advance()
            val name = StringBuilder(consume(IDENTIFIER, "Expected an annotation name after '@'").text)
            while (match(DOT)) name.append('.').append(consume(IDENTIFIER, "Expected a name after '.'").text)
            val args = mutableListOf<Pair<String, Expr>>()
            if (match(LPAREN)) {
                skipNewlines()
                while (!check(RPAREN)) {
                    val named = check(IDENTIFIER) && tokens[current + 1].type == EQ
                    val argName = if (named) advance().text.also { advance() } else "value"
                    skipNewlines()
                    args += argName to expression()
                    skipNewlines()
                    if (!match(COMMA)) break
                    skipNewlines()
                }
                consume(RPAREN, "Expected ')' after the annotation's values")
            }
            annotations += Annotation(name.toString(), args, at.pos)
            skipNewlines()
        }
        return when (val decl = declaration()) {
            is FnDecl -> decl.copy(annotations = annotations)
            is ClassDecl -> decl.copy(annotations = annotations)
            is LetStmt -> decl.copy(annotations = annotations)
            else -> throw syntaxError("Annotations can only go before fn, class, interface, let or var", annotations.first().pos)
        }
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

    private fun function(
        isOpen: Boolean = false,
        isOverride: Boolean = false,
        allowAbstract: Boolean = false,
        inClass: Boolean = false,
    ): FnDecl {
        val keyword = previous()
        val receiver = receiverType()
        if (receiver != null && inClass) throw syntaxError("Extension functions can't be declared inside a class", receiver.pos)
        val name = consume(IDENTIFIER, "Expected a function name after 'fn'")
        val typeParams = typeParams()

        consume(LPAREN, "Expected '(' after the function name")
        val params = parameterList("parameter")
        val returnType = if (match(COLON)) typeRef() else null
        if (signatures) {
            return FnDecl(name.text, params, returnType, Block(emptyList(), keyword.pos), false, keyword.pos, typeParams, receiver)
        }
        if (allowAbstract && !check(EQ) && !check(LBRACE)) {
            if (returnType == null) throw syntaxError("A method without a body needs a return type, like: fn ${name.text}(): Unit", peek().pos)
            return FnDecl(name.text, params, returnType, Block(emptyList(), keyword.pos), false, keyword.pos, typeParams, null,
                isOpen = true, isAbstract = true)
        }

        val wasInFunction = inFunction
        val wasInLambda = inLambda
        val outerLoopDepth = loopDepth
        inFunction = true
        inLambda = false
        loopDepth = 0
        try {
            if (match(EQ)) {
                skipNewlines()
                val expr = expression()
                val body = Block(listOf(ExprStmt(expr, expr.pos)), expr.pos)
                return FnDecl(name.text, params, returnType, body, true, keyword.pos, typeParams, receiver, isOpen, isOverride)
            }
            if (!check(LBRACE)) throw syntaxError("Expected '{' or '=' to start the function body", peek().pos)
            return FnDecl(name.text, params, returnType, block(), false, keyword.pos, typeParams, receiver, isOpen, isOverride)
        } finally {
            inFunction = wasInFunction
            inLambda = wasInLambda
            loopDepth = outerLoopDepth
        }
    }

    /** In `fn String.shout()` or `fn List<T>.second<T>()`, parses the type before the dot. */
    private fun receiverType(): TypeRef? {
        val start = current
        try {
            val type = typeRef()
            if (match(DOT)) return type
        } catch (_: ZynError) {
            // Not a receiver
        }
        current = start
        return null
    }

    /** `<T, R>` after a name. Built-in signatures may add a bound: `<N: Number>`. */
    private fun typeParams(): List<TypeParam> {
        if (!match(LT)) return emptyList()
        val params = mutableListOf<TypeParam>()
        do {
            val name = consume(IDENTIFIER, "Expected a type parameter name, like T")
            if (params.any { it.name == name.text }) throw syntaxError("Duplicate type parameter '${name.text}'", name.pos)
            val bound = if (signatures && match(COLON)) consume(IDENTIFIER, "Expected a bound").text else null
            params += TypeParam(name.text, bound, name.pos)
        } while (match(COMMA))
        consume(GT, "Expected '>' after the type parameters")
        return params
    }

    /** Parses the built-in signatures: one `fn` per line, without bodies. */
    fun parseSignatures(): List<FnDecl> {
        val result = mutableListOf<FnDecl>()
        skipNewlines()
        while (!check(EOF)) {
            consume(FN, "Expected 'fn'")
            result += function()
            skipNewlines()
        }
        return result
    }

    /**
     * Parses `name: Type = default, ...)` after an opening '('. Used by fn and data.
     * With [stopAfterOne], parses a single parameter and doesn't consume the ')'.
     */
    private fun parameterList(what: String, stopAfterOne: Boolean = false): List<Param> {
        val params = mutableListOf<Param>()
        if (!check(RPAREN)) {
            do {
                if (check(RPAREN)) break // trailing comma
                val vararg = signatures && check(IDENTIFIER) && peek().text == "vararg" && tokens[current + 1].type == IDENTIFIER
                if (vararg) advance()
                val name = consume(IDENTIFIER, "Expected a $what name")
                if (!check(COLON)) {
                    throw syntaxError("The $what '${name.text}' needs a type, like: ${name.text}: Int", peek().pos)
                }
                advance()
                if (params.any { it.name == name.text }) throw syntaxError("Duplicate $what '${name.text}'", name.pos)
                val type = typeRef()
                val default = if (match(EQ)) expression() else null
                params += Param(name.text, type, name.pos, default, vararg)
                if (stopAfterOne) return params
            } while (match(COMMA))
        }
        consume(RPAREN, "Expected ')' after the ${what}s")
        return params
    }

    private fun dataDeclaration(): Stmt {
        val keyword = previous()
        if (check(CLASS)) throw syntaxError("Write 'data User(...)' in Zyn, not 'data class'", peek().pos)
        val name = consume(IDENTIFIER, "Expected a name after 'data'")
        val typeParams = typeParams()
        consume(LPAREN, "Expected '(' and the fields, like: data ${name.text}(x: Int)")
        val fields = parameterList("field")
        if (check(LBRACE)) {
            throw syntaxError("Data types can't have a body. Add methods with extension functions: fn ${name.text}.describe(): String = ...", peek().pos)
        }
        return DataDecl(name.text, fields, keyword.pos, typeParams)
    }

    private fun enumDeclaration(): Stmt {
        val keyword = previous()
        val name = consume(IDENTIFIER, "Expected a name after 'enum'")
        val typeParams = typeParams()
        val open = consume(LBRACE, "Expected '{' and the variants of the enum")
        val variants = mutableListOf<EnumVariantDecl>()
        skipNewlines()
        while (!check(RBRACE)) {
            if (check(EOF)) throw syntaxError("This '{' is never closed", open.pos)
            val variant = consume(IDENTIFIER, "Expected a variant name")
            if (variants.any { it.name == variant.text }) throw syntaxError("Duplicate variant '${variant.text}'", variant.pos)
            val fields = if (match(LPAREN)) parameterList("field") else null
            variants += EnumVariantDecl(variant.text, fields, variant.pos)
            if (!match(COMMA) && !check(RBRACE) && !check(NEWLINE)) {
                throw syntaxError("Expected ',' or a new line between variants, but found ${peek().describe()}", peek().pos)
            }
            skipNewlines()
        }
        advance()
        if (variants.isEmpty()) throw syntaxError("An enum needs at least one variant", open.pos)
        return EnumDecl(name.text, variants, keyword.pos, typeParams)
    }

    // ---- Classes -----------------------------------------------------------

    private fun classDeclaration(keyword: Token, isOpen: Boolean, isInterface: Boolean): Stmt {
        val what = if (isInterface) "interface" else "class"
        val name = consume(IDENTIFIER, "Expected a name after '$what'")
        val typeParams = typeParams()

        val params = mutableListOf<ClassParam>()
        if (check(LPAREN)) {
            if (isInterface) throw syntaxError("Interfaces don't have constructors", peek().pos)
            advance()
            while (!check(RPAREN)) {
                val property = check(LET) || check(VAR)
                val mutable = check(VAR)
                if (property) advance()
                val p = parameterList("parameter", stopAfterOne = true).single()
                if (params.any { it.param.name == p.name }) throw syntaxError("Duplicate parameter '${p.name}'", p.pos)
                params += ClassParam(p, property, mutable)
                if (!match(COMMA)) break
            }
            consume(RPAREN, "Expected ')' after the constructor parameters")
        }

        val supers = mutableListOf<SuperRef>()
        if (match(COLON)) {
            do {
                val type = typeRef()
                if (type !is NamedType) throw syntaxError("Expected a class or interface name", type.pos)
                if (check(LPAREN)) {
                    // `{` after the arguments starts the class body, not a trailing lambda
                    val call = header { finishCall(Variable(type.name, type.pos)) } as Call
                    supers += SuperRef(type, call.args, call.named, type.pos)
                } else {
                    supers += SuperRef(type, null, emptyList(), type.pos)
                }
            } while (match(COMMA))
        }

        val members = mutableListOf<Stmt>()
        if (check(LBRACE)) {
            val open = advance()
            skipNewlines()
            while (!check(RBRACE)) {
                if (check(EOF)) throw syntaxError("This '{' is never closed", open.pos)
                members += classMember(isInterface)
                if (!check(RBRACE)) endOfStatement()
                skipNewlines()
            }
            advance()
        }
        return ClassDecl(name.text, typeParams, params, supers, members, isOpen, isInterface, keyword.pos)
    }

    private fun classMember(isInterface: Boolean): Stmt {
        if (check(AT)) return annotated { classMember(isInterface) }
        val token = peek()
        val isOpen = match(OPEN)
        val isOverride = !isOpen && match(OVERRIDE)
        return when {
            match(FN) -> withFunctionContext { function(isOpen, isOverride, allowAbstract = isInterface, inClass = true) }
            isOpen || isOverride -> throw syntaxError("Expected 'fn' after '${token.text}'", peek().pos)
            isInterface -> throw syntaxError("Interfaces can only contain methods (fn)", token.pos)
            match(LET) -> letStatement(mutable = false)
            match(VAR) -> letStatement(mutable = true)
            check(IDENTIFIER) && token.text == "init" && tokens[current + 1].type == LBRACE -> {
                advance()
                InitBlock(withFunctionContext { block() }, token.pos)
            }
            else -> throw syntaxError("A class body can only contain properties (let, var), methods (fn) and init { } blocks", token.pos)
        }
    }

    /** Class members are parsed like the inside of a function (for `return` checks). */
    private fun <T> withFunctionContext(parse: () -> T): T {
        val outerDepth = blockDepth
        blockDepth = 1 // types can't be declared in a class body
        try { return parse() } finally { blockDepth = outerDepth }
    }

    private fun importStatement(): Stmt {
        val keyword = advance()
        val java = keyword.type == JIMPORT
        if (blockDepth > 0) problem("Imports must be at the top level of a file", keyword.pos)
        val path = mutableListOf(consume(IDENTIFIER, if (java) "Expected a Java package after 'jimport'" else "Expected a module name after 'import'").text)
        var names: MutableList<Pair<String, Pos>>? = null
        val aliases = LinkedHashMap<String, Pair<String, Pos>>()
        while (match(DOT)) {
            if (match(LBRACE)) {
                names = mutableListOf()
                do {
                    if (check(RBRACE)) break
                    val name = consume(IDENTIFIER, "Expected a name to import")
                    names += name.text to name.pos
                    alias(java)?.let { aliases[name.text] = it }
                } while (match(COMMA))
                consume(RBRACE, "Expected '}' after the imported names")
                if (names.isEmpty()) throw syntaxError("Name at least one thing to import inside { }", keyword.pos)
                break
            }
            path += consume(IDENTIFIER, if (java) "Expected a package or class name after '.'" else "Expected a module name after '.'").text
        }
        if (names == null) alias(java)?.let { aliases[path.last()] = it }
        return ImportStmt(path, names, keyword.pos, java, aliases)
    }

    /** `as JList` after a Java class in a `jimport`: the name it's used by. */
    private fun alias(java: Boolean): Pair<String, Pos>? {
        if (!(check(IDENTIFIER) && peek().text == "as")) return null
        val token = advance()
        if (!java) throw syntaxError("Only Java classes can be renamed with 'as' (jimport java.util.List as JList)", token.pos)
        val name = consume(IDENTIFIER, "Expected the name to use for the class after 'as'")
        return name.text to name.pos
    }

    private fun testDeclaration(): Stmt {
        val keyword = advance()
        if (blockDepth > 0) problem("Tests must be at the top level of a file", keyword.pos)
        val nameToken = consume(STRING, "Expected the test's name as a string, like: test \"adds numbers\" { ... }")
        val name = (stringLiteral(nameToken) as? StringLit)?.value
            ?: throw syntaxError("A test's name can't contain {interpolation}", nameToken.pos)
        if (!check(LBRACE)) throw syntaxError("Expected '{' to start the test", peek().pos)
        return TestDecl(name, block(), keyword.pos)
    }

    private fun returnStatement(): Stmt {
        val keyword = previous()
        if (inLambda) {
            problem("'return' can't be used in a lambda. The last expression is the lambda's value", keyword.pos)
        } else if (!inFunction) problem("'return' can only be used inside a function", keyword.pos)
        val value = if (check(NEWLINE) || check(RBRACE) || check(EOF)) null else expression()
        return ReturnStmt(value, keyword.pos)
    }

    private fun whileStatement(): Stmt {
        val keyword = previous()
        val condition = header { expression() }
        return WhileStmt(condition, loopBody(), keyword.pos)
    }

    private fun forStatement(): Stmt {
        val keyword = previous()
        val names = mutableListOf(consume(IDENTIFIER, "Expected a variable name after 'for'").text)
        if (match(COMMA)) names += consume(IDENTIFIER, "Expected a second variable name after ','").text
        consume(IN, "Expected 'in' after the loop variable, like: for ${names[0]} in 0..10")
        val iterable = header { expression() }
        return ForStmt(names, iterable, loopBody(), keyword.pos)
    }

    private fun loopBody(): Block {
        loopDepth++
        try { return block() } finally { loopDepth-- }
    }

    private fun breakOrContinue(): Stmt {
        val keyword = advance()
        if (loopDepth == 0) problem("'${keyword.text}' can only be used inside a loop", keyword.pos)
        return if (keyword.type == BREAK) BreakStmt(keyword.pos) else ContinueStmt(keyword.pos)
    }

    private val assignmentOps = setOf(EQ, PLUS_EQ, MINUS_EQ, STAR_EQ, SLASH_EQ, PERCENT_EQ)

    private fun expressionOrAssignment(): Stmt {
        val expr = expression()
        if (peek().type in assignmentOps) {
            val op = advance()
            when (expr) {
                is Variable, is Index -> {}
                is Get -> if (expr.safe) throw syntaxError("Can't assign through '?.'", expr.pos)
                else -> throw syntaxError("Only variables, properties and items like list[0] can be assigned to", expr.pos)
            }
            return AssignStmt(expr, op, expression(), expr.pos)
        }
        return ExprStmt(expr, expr.pos)
    }

    private fun endOfStatement() {
        if (match(NEWLINE) || check(EOF)) return
        val token = peek()
        if (token.type == RBRACE) throw syntaxError("Unexpected '}' with no matching '{'", token.pos)
        val upcoming = notSupportedYet[token.type]
        if (upcoming != null) throw syntaxError("${token.describe()} is not supported yet (coming in $upcoming)", token.pos)
        throw syntaxError("Expected a new line after this statement, but found ${token.describe()}", token.pos)
    }

    /** Syntax the lexer understands but the parser doesn't yet, mapped to the milestone that adds it. */
    private val notSupportedYet = mapOf<TokenType, String>()

    private val keywordMilestones = mapOf<TokenType, String>()

    // ---- Blocks ----------------------------------------------------------

    private fun block(): Block {
        if (tolerant && !check(LBRACE)) {
            // `if x` with no body yet: an empty one
            problem("Expected '{'", peek().pos)
            return Block(emptyList(), peek().pos)
        }
        val open = consume(LBRACE, "Expected '{'")
        return Block(statementsUntilBrace(open), open.pos)
    }

    /** Parses statements up to and including the `}` matching [open]. */
    private fun statementsUntilBrace(open: Token): List<Stmt> {
        val statements = mutableListOf<Stmt>()
        val outerTrailing = allowTrailingLambda
        allowTrailingLambda = true
        blockDepth++
        skipNewlines()
        while (!check(RBRACE)) {
            if (check(EOF)) {
                problem("This '{' is never closed", open.pos)
                break
            }
            val stmt = recovering { statement() }
            if (stmt != null) {
                statements += stmt
                if (!check(RBRACE)) recovering { endOfStatement() }
            }
            skipNewlines()
        }
        advance()
        blockDepth--
        allowTrailingLambda = outerTrailing
        return statements
    }

    /** Parses an if/while/for header, where `{` means the body starts. */
    private fun <T> header(parse: () -> T): T {
        val outer = allowTrailingLambda
        allowTrailingLambda = false
        try { return parse() } finally { allowTrailingLambda = outer }
    }

    // ---- Types -----------------------------------------------------------

    private fun typeRef(): TypeRef {
        if (check(LPAREN)) {
            val open = advance()
            val params = mutableListOf<TypeRef>()
            if (!check(RPAREN)) {
                do { params += typeRef() } while (match(COMMA))
            }
            consume(RPAREN, "Expected ')' after the parameter types")
            consume(ARROW, "Expected '->' and a return type, like: (Int) -> Int")
            return FunctionType(params, typeRef(), open.pos)
        }
        val name = consume(IDENTIFIER, "Expected a type name")
        val args = mutableListOf<TypeRef>()
        if (match(LT)) {
            do { args += typeRef() } while (match(COMMA))
            consume(GT, "Expected '>' to close the type arguments")
        }
        val nullable = match(QUESTION)
        return NamedType(name.text, args, nullable, name.pos)
    }

    // ---- Expressions -----------------------------------------------------

    private fun expression(): Expr = pipe()

    /**
     * `x |> f` becomes `f(x)`, and `x |> f(a, b)` becomes `f(x, a, b)`.
     * The right side is parsed at call level, so `x |> f { ... }` and `x |> obj.method` work.
     */
    private fun pipe(): Expr {
        var left = or()
        while (check(PIPE)) {
            val pipe = advance()
            skipNewlines()
            left = when (val right = unary()) {
                is Call -> Call(right.callee, listOf(left) + right.args, pipe.pos, right.named, right.typeArgs)
                else -> Call(right, listOf(left), pipe.pos)
            }
        }
        return left
    }

    private fun or() = binaryLeft(::and, OR_OR)
    private fun and() = binaryLeft(::equality, AND_AND)
    private fun equality() = binaryLeft(::comparison, EQ_EQ, BANG_EQ)
    private fun comparison() = binaryLeft(::isCheck, LT, LT_EQ, GT, GT_EQ)

    /** `value is String`, `result is Err` or `shape is Shape.Circle` */
    private fun isCheck(): Expr {
        val value = elvis()
        if (!check(IS)) return value
        val keyword = advance()
        val name = consume(IDENTIFIER, "Expected a type or variant name after 'is'")
        var fullName = name.text
        while (match(DOT)) fullName += "." + consume(IDENTIFIER, "Expected a name after '.'").text
        val args = mutableListOf<TypeRef>()
        if (match(LT)) {
            do { args += typeRef() } while (match(COMMA))
            consume(GT, "Expected '>'")
        }
        val nullable = match(QUESTION)
        return IsExpr(value, NamedType(fullName, args, nullable, name.pos), keyword.pos)
    }

    /** `a ?? b`: a, or b if a is null. Groups to the right: `a ?? b ?? c`. */
    private fun elvis(): Expr {
        val left = range()
        if (check(QUESTION_QUESTION)) {
            val op = advance()
            skipNewlines()
            return Binary(left, op, elvis(), op.pos)
        }
        return left
    }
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

    private fun range(): Expr {
        val start = additive()
        if (check(DOT_DOT) || check(DOT_DOT_LT)) {
            val op = advance()
            val end = additive()
            return RangeExpr(start, end, inclusive = op.type == DOT_DOT, op.pos)
        }
        return start
    }

    private fun unary(): Expr {
        if (check(TRY)) {
            val keyword = advance()
            return TryExpr(unary(), keyword.pos)
        }
        if (check(MINUS) || check(BANG)) {
            val op = advance()
            return Unary(op, unary(), op.pos)
        }
        return postfix()
    }

    private fun postfix(): Expr {
        var expr = primary()
        while (true) {
            expr = when {
                check(LPAREN) -> finishCall(expr)
                check(LT) && expr is Variable -> {
                    val typeArgs = typeArguments() ?: return expr
                    finishCall(expr, typeArgs)
                }
                check(DOT) || check(QUESTION_DOT) -> {
                    val dot = advance()
                    val safe = dot.type == QUESTION_DOT
                    if (tolerant && !check(IDENTIFIER)) {
                        // `user.` with nothing after it yet: a member with an empty name, right after the dot
                        val at = Pos(dot.pos.line, dot.pos.col + dot.text.length, dot.pos.file)
                        problem("Expected a name after '${dot.text}'", at)
                        return Get(expr, "", at, safe)
                    }
                    val name = consume(IDENTIFIER, "Expected a name after '${if (safe) "?." else "."}'")
                    Get(expr, name.text, name.pos, safe)
                }
                check(LBRACKET) -> {
                    val open = advance()
                    val index = inBrackets { expression() }
                    close(RBRACKET, "Expected ']' after the index")
                    Index(expr, index, open.pos)
                }
                // `f { ... }` calls f with a lambda
                check(LBRACE) && allowTrailingLambda -> {
                    val pos = peek().pos
                    Call(expr, listOf(lambda()), pos)
                }
                else -> return expr
            }
        }
    }

    /**
     * Type arguments in a call like `mutableListOf<String>()`. If what follows `<` isn't
     * `Types>(`, it's a comparison like `a < b`: rewind and return null.
     */
    private fun typeArguments(): List<TypeRef>? {
        val start = current
        try {
            advance()
            val args = mutableListOf<TypeRef>()
            do { args += typeRef() } while (match(COMMA))
            if (match(GT) && check(LPAREN)) return args
        } catch (_: ZynError) {
            // Not type arguments
        }
        current = start
        return null
    }

    /** Inside ( ) and [ ], a { } is always a lambda again. */
    private fun <T> inBrackets(parse: () -> T): T {
        val outer = allowTrailingLambda
        allowTrailingLambda = true
        try { return parse() } finally { allowTrailingLambda = outer }
    }

    private fun finishCall(callee: Expr, typeArgs: List<TypeRef> = emptyList()): Expr {
        val paren = advance()
        val args = mutableListOf<Expr>()
        val named = mutableListOf<Pair<String, Expr>>()
        val namedPos = mutableListOf<Pos>()
        val outerTrailing = allowTrailingLambda
        allowTrailingLambda = true
        if (!check(RPAREN)) {
            do {
                if (check(RPAREN)) break // trailing comma
                if (tolerant && (check(NEWLINE) || check(EOF) || check(RBRACE))) break // `foo(a,` unfinished: the ) is reported
                if (check(IDENTIFIER) && tokens[current + 1].type == EQ) {
                    // A named argument: copy(age = 37)
                    val name = advance()
                    advance()
                    if (named.any { it.first == name.text }) problem("'${name.text}' is given twice", name.pos)
                    namedPos += name.pos
                    named += name.text to expression()
                } else {
                    if (named.isNotEmpty()) {
                        problem("Unnamed arguments must come before named ones", peek().pos)
                    }
                    args += expression()
                }
            } while (match(COMMA))
        }
        close(RPAREN, "Expected ')' after the arguments")
        allowTrailingLambda = outerTrailing

        // `f(x) { ... }` passes the lambda as the last argument
        if (check(LBRACE) && allowTrailingLambda) args += lambda()
        return Call(callee, args, paren.pos, named, typeArgs, namedPos)
    }

    private fun lambda(): Expr {
        val open = consume(LBRACE, "Expected '{'")
        val params = lambdaParams()

        val wasInLambda = inLambda
        val outerLoopDepth = loopDepth
        inLambda = true
        loopDepth = 0
        try {
            return Lambda(params, Block(statementsUntilBrace(open), open.pos), open.pos)
        } finally {
            inLambda = wasInLambda
            loopDepth = outerLoopDepth
        }
    }

    /** True if the `{` ahead starts a lambda with parameters, like `{ x: Int -> ... }`. */
    private fun startsLambdaWithParams(): Boolean {
        val start = current
        advance()
        val params = lambdaParams()
        current = start
        return params != null
    }

    /**
     * Looks for `a, b: Int ->` at the start of a lambda. If it isn't there, rewinds and returns
     * null, meaning the lambda uses `it`.
     */
    private fun lambdaParams(): List<Param>? {
        val start = current
        try {
            skipNewlines()
            if (match(ARROW)) return emptyList()
            val params = mutableListOf<Param>()
            while (check(IDENTIFIER)) {
                val name = advance()
                val type = if (match(COLON)) typeRef() else null
                params += Param(name.text, type, name.pos)
                if (!match(COMMA)) break
            }
            if (params.isNotEmpty() && match(ARROW)) return params
        } catch (_: ZynError) {
            // Not a parameter list
        }
        current = start
        return null
    }

    private fun primary(): Expr {
        val token = peek()
        return when (token.type) {
            INT -> { advance(); IntLit(token.literal as Long, token.pos) }
            FLOAT -> { advance(); FloatLit(token.literal as Double, token.pos) }
            STRING -> { advance(); stringLiteral(token) }
            CHAR -> { advance(); CharLit(token.literal as Char, token.pos) }
            TRUE -> { advance(); BoolLit(true, token.pos) }
            FALSE -> { advance(); BoolLit(false, token.pos) }
            IDENTIFIER -> { advance(); Variable(token.text, token.pos) }
            NULL -> { advance(); NullLit(token.pos) }
            THIS -> { advance(); ThisExpr(token.pos) }
            SUPER -> {
                advance()
                if (!check(DOT)) throw syntaxError("'super' must be followed by a method call, like super.speak()", peek().pos)
                SuperExpr(token.pos)
            }
            IF -> { advance(); ifExpression(token) }
            MATCH -> { advance(); matchExpression(token) }
            LBRACE -> lambda()
            LBRACKET -> { advance(); collectionLiteral(token) }
            LPAREN -> {
                advance()
                val outerTrailing = allowTrailingLambda
                allowTrailingLambda = true
                skipNewlines()
                val expr = expression()
                skipNewlines()
                close(RPAREN, "Expected ')'")
                allowTrailingLambda = outerTrailing
                expr
            }
            else -> {
                val upcoming = notSupportedYet[token.type] ?: keywordMilestones[token.type]
                if (upcoming != null) {
                    throw syntaxError("${token.describe()} is not supported yet (coming in $upcoming)", token.pos)
                }
                if (tolerant && token.type in setOf(NEWLINE, RPAREN, RBRACKET, RBRACE, COMMA, EOF)) {
                    // `let x = ` with nothing after it yet: an empty name stands for the missing expression
                    problem("Expected an expression, but found ${token.describe()}", token.pos)
                    return Variable("", token.pos)
                }
                throw syntaxError("Expected an expression, but found ${token.describe()}", token.pos)
            }
        }
    }

    /** `[1, 2]` is a list, `["a": 1]` is a map, `[]` is an empty list and `[:]` an empty map. */
    private fun collectionLiteral(open: Token): Expr = inBrackets {
        if (match(COLON)) {
            consume(RBRACKET, "Expected ']' after '[:'")
            return@inBrackets MapLit(emptyList(), open.pos)
        }
        if (match(RBRACKET)) return@inBrackets ListLit(emptyList(), open.pos)

        val first = expression()
        if (match(COLON)) {
            val entries = mutableListOf(first to expression())
            while (match(COMMA)) {
                if (check(RBRACKET)) break // trailing comma
                val key = expression()
                consume(COLON, "Expected ':' between the key and value, like: [\"a\": 1]")
                entries += key to expression()
            }
            close(RBRACKET, "Expected ']' to close the map")
            MapLit(entries, open.pos)
        } else {
            val items = mutableListOf(first)
            while (match(COMMA)) {
                if (check(RBRACKET)) break // trailing comma
                items += expression()
            }
            close(RBRACKET, "Expected ']' to close the list")
            ListLit(items, open.pos)
        }
    }

    // ---- match -----------------------------------------------------------

    private fun matchExpression(keyword: Token): Expr {
        val subject = if (check(LBRACE)) null else header { expression() }
        val open = consume(LBRACE, "Expected '{' to start the branches of 'match'")
        val arms = mutableListOf<MatchArm>()
        skipNewlines()
        while (!check(RBRACE)) {
            if (check(EOF)) throw syntaxError("This '{' is never closed", open.pos)
            arms += matchArm(withSubject = subject != null)
            if (!match(COMMA) && !check(RBRACE) && !check(NEWLINE)) {
                throw syntaxError("Expected a new line after this branch, but found ${peek().describe()}", peek().pos)
            }
            skipNewlines()
        }
        advance()
        if (arms.isEmpty()) throw syntaxError("'match' needs at least one branch", open.pos)
        return MatchExpr(subject, arms, keyword.pos)
    }

    private fun matchArm(withSubject: Boolean): MatchArm {
        val start = peek()
        if (check(ELSE)) throw syntaxError("Use '_' for the branch that matches everything else", start.pos)

        var pattern: Pattern? = null
        var condition: Expr? = null
        when {
            withSubject -> pattern = pattern()
            check(IDENTIFIER) && peek().text == "_" -> { advance(); pattern = WildcardPattern(start.pos) }
            else -> condition = expression()
        }

        val guard = if (match(IF)) expression() else null
        consume(ARROW, "Expected '->' after the pattern")
        skipNewlines()
        val body = if (check(LBRACE)) {
            block()
        } else {
            // One statement: usually an expression, but `break`, `return` and `x = 1` work too
            if (check(LET) || check(VAR) || check(FN)) {
                throw syntaxError("Put declarations in a { } block after '->'", peek().pos)
            }
            val stmt = statement()
            Block(listOf(stmt), stmt.pos)
        }
        return MatchArm(pattern, condition, guard, body, start.pos)
    }

    private fun pattern(): Pattern {
        val token = peek()
        if (check(IDENTIFIER) && token.text == "_") {
            advance()
            return WildcardPattern(token.pos)
        }
        if (check(IDENTIFIER)) {
            val path = mutableListOf(advance().text)
            while (match(DOT)) path += consume(IDENTIFIER, "Expected a name after '.'").text
            if (match(LPAREN)) {
                val args = mutableListOf<Pattern>()
                if (!check(RPAREN)) {
                    do {
                        if (check(RPAREN)) break
                        args += pattern()
                    } while (match(COMMA))
                }
                consume(RPAREN, "Expected ')' to close the pattern")
                return ConstructorPattern(path, args, token.pos)
            }
            return if (path.size == 1) NamePattern(path[0], token.pos) else ConstructorPattern(path, null, token.pos)
        }

        val start = literalPattern()
        if (check(DOT_DOT) || check(DOT_DOT_LT)) {
            val op = advance()
            val end = literalPattern()
            return RangePattern(start.value, end.value, op.type == DOT_DOT, start.pos)
        }
        return start
    }

    private fun literalPattern(): LiteralPattern {
        val token = peek()
        val negative = match(MINUS)
        val value: Any = when (token.let { peek() }.type) {
            INT -> advance().literal as Long
            FLOAT -> advance().literal as Double
            STRING -> {
                val lit = stringLiteral(advance())
                (lit as? StringLit)?.value ?: throw syntaxError("Patterns can't contain {interpolation}", token.pos)
            }
            CHAR -> advance().literal as Char
            TRUE -> { advance(); true }
            FALSE -> { advance(); false }
            NULL -> { advance(); ZynNull }
            else -> throw syntaxError("Expected a pattern, but found ${peek().describe()}", peek().pos)
        }
        if (negative) {
            return when (value) {
                is Long -> LiteralPattern(-value, token.pos)
                is Double -> LiteralPattern(-value, token.pos)
                else -> throw syntaxError("Only numbers can be negative", token.pos)
            }
        }
        return LiteralPattern(value, token.pos)
    }

    private fun ifExpression(keyword: Token): Expr {
        val condition = header { expression() }
        val thenBlock = block()
        if (!skipNewlinesBefore(ELSE)) return IfExpr(condition, thenBlock, null, keyword.pos)

        val elseKeyword = advance()
        val elseBlock = if (check(IF)) {
            val nestedIf = advance()
            val nested = ifExpression(nestedIf)
            Block(listOf(ExprStmt(nested, nested.pos)), elseKeyword.pos)
        } else {
            block()
        }
        return IfExpr(condition, thenBlock, elseBlock, keyword.pos)
    }

    @Suppress("UNCHECKED_CAST")
    private fun stringLiteral(token: Token): Expr {
        val parts = token.literal as List<StringPart>
        if (parts.all { it is TextPart }) {
            return StringLit(parts.joinToString("") { (it as TextPart).text }, token.pos)
        }
        val exprParts = parts.map { part ->
            when (part) {
                is TextPart -> part.text
                is CodePart -> if (!tolerant) {
                    Parser(Lexer(part.source, part.pos.line, part.pos.col, part.pos.file).tokenize()).parseInterpolation()
                } else {
                    val lexer = Lexer(part.source, part.pos.line, part.pos.col, part.pos.file, tolerant = true)
                    val inner = Parser(lexer.tokenize(), tolerant = true)
                    val e = try { inner.parseInterpolation() } catch (e: ZynError) { inner.errors += e; Variable("", part.pos) }
                    errors += lexer.errors + inner.errors
                    e
                }
            }
        }
        return StringTemplate(exprParts, token.pos)
    }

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

    /** Lets `else` start on the line after `}`. Skips newlines only if [type] comes next. */
    private fun skipNewlinesBefore(type: TokenType): Boolean {
        var i = current
        while (tokens[i].type == NEWLINE) i++
        if (tokens[i].type != type) return false
        current = i
        return true
    }
}
