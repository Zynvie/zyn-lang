package zyn

import zyn.TokenType.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class LexerTest {
    private fun types(source: String) = Lexer(source).tokenize().map { it.type }

    @Test
    fun `numbers and operators`() {
        assertEquals(listOf(INT, PLUS, FLOAT, STAR, INT, NEWLINE, EOF), types("1 + 2.5 * 3"))
    }

    @Test
    fun `underscores in numbers`() {
        val token = Lexer("1_000_000").tokenize().first()
        assertEquals(1_000_000L, token.literal)
    }

    @Test
    fun `ranges are not floats`() {
        assertEquals(listOf(INT, DOT_DOT, INT, NEWLINE, EOF), types("0..10"))
        assertEquals(listOf(INT, DOT_DOT_LT, INT, NEWLINE, EOF), types("0..<10"))
    }

    @Test
    fun `keywords and identifiers`() {
        assertEquals(listOf(LET, IDENTIFIER, EQ, TRUE, NEWLINE, EOF), types("let done = true"))
    }

    @Test
    fun `multi-character operators`() {
        assertEquals(
            listOf(PIPE, QUESTION_DOT, QUESTION_QUESTION, ARROW, EQ_EQ, BANG_EQ, LT_EQ, GT_EQ, AND_AND, OR_OR, PLUS_EQ, NEWLINE, EOF),
            types("|> ?. ?? -> == != <= >= && || +="),
        )
    }

    @Test
    fun `comments are skipped`() {
        assertEquals(listOf(INT, NEWLINE, INT, NEWLINE, EOF), types("1 // one\n/* two /* nested */ */ 2"))
    }

    @Test
    fun `strings with escapes`() {
        val token = Lexer("\"a\\n\\\"b\\{\"").tokenize().first()
        assertEquals(listOf(TextPart("a\n\"b{")), token.literal)
    }

    @Test
    fun `string interpolation is split into parts`() {
        val token = Lexer("\"Hi {name}!\"").tokenize().first()
        assertEquals(listOf(TextPart("Hi "), CodePart("name", Pos(1, 6)), TextPart("!")), token.literal)
    }

    @Test
    fun `interpolations can contain strings and braces`() {
        val token = Lexer("\"a {f(\"}\")} b\"").tokenize().first()
        assertEquals(listOf(TextPart("a "), CodePart("f(\"}\")", Pos(1, 5)), TextPart(" b")), token.literal)
    }

    @Test
    fun `multi-line strings remove shared indentation`() {
        val source = "let s = \"\"\"\n    one\n      two\n    \"\"\""
        val token = Lexer(source).tokenize().first { it.type == STRING }
        assertEquals(listOf(TextPart("one\n  two")), token.literal)
    }

    @Test
    fun `newlines end statements but blank lines collapse`() {
        assertEquals(listOf(INT, NEWLINE, INT, NEWLINE, EOF), types("1\n\n\n2"))
    }

    @Test
    fun `no newline inside parentheses or after an operator`() {
        assertEquals(listOf(LPAREN, INT, PLUS, INT, RPAREN, NEWLINE, EOF), types("(1\n+\n2)"))
        assertEquals(listOf(INT, PLUS, INT, NEWLINE, EOF), types("1 +\n2"))
    }

    @Test
    fun `a line starting with a pipe continues the previous line`() {
        assertEquals(listOf(INT, PIPE, IDENTIFIER, PIPE, IDENTIFIER, NEWLINE, EOF), types("5\n  |> double\n  |> println"))
    }

    @Test
    fun `positions are tracked`() {
        val tokens = Lexer("let x = 1\n  x").tokenize()
        assertEquals(Pos(2, 3), tokens.first { it.type == IDENTIFIER && it.pos.line == 2 }.pos)
    }

    @Test
    fun `unterminated string is an error`() {
        assertFailsWith<ZynError> { Lexer("\"oops").tokenize() }
    }
}
