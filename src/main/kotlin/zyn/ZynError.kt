package zyn

/** Any error Zyn reports to the user: syntax errors, runtime errors, and later type errors. */
class ZynError(
    val kind: String,
    override val message: String,
    val pos: Pos?,
) : RuntimeException(message)

fun syntaxError(message: String, pos: Pos) = ZynError("Syntax error", message, pos)
fun runtimeError(message: String, pos: Pos) = ZynError("Runtime error", message, pos)

/**
 * Formats an error like this:
 *
 *     Runtime error: Cannot assign to 'x' because it was declared with 'let'
 *      --> main.zyn:3:1
 *       |
 *     3 | x = 5
 *       | ^
 */
fun formatError(error: ZynError, source: String, file: String): String =
    formatError(error, mapOf(file to source), file)

/** Formats an error from any of several files. [sources] maps file names to their text. */
fun formatError(error: ZynError, sources: Map<String, String>, mainFile: String): String {
    val pos = error.pos ?: return "${error.kind}: ${error.message}"
    val file = pos.file.ifEmpty { mainFile }
    val source = sources[file] ?: sources[mainFile] ?: ""
    val lines = source.lines()
    val lineText = lines.getOrNull(pos.line - 1) ?: ""
    val gutter = " ".repeat(pos.line.toString().length)
    val caretPad = lineText.take((pos.col - 1).coerceAtLeast(0)).map { if (it == '\t') '\t' else ' ' }.joinToString("")
    return buildString {
        appendLine("${error.kind}: ${error.message}")
        appendLine("$gutter --> $file:${pos.line}:${pos.col}")
        appendLine("$gutter |")
        appendLine("${pos.line} | $lineText")
        append("$gutter | $caretPad^")
    }
}
