package zyn

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Adding and tidying imports, and finding what can be imported. */
class ImportsTest {
    private fun add(text: String, module: String, name: String, java: Boolean = false) =
        applyChange(text.trimIndent(), ImportEditor.add(text.trimIndent(), module, name, java))

    @Test
    fun `adding an import`() {
        // No imports yet: at the top, with a blank line before the code
        assertEquals("jimport java.util.UUID\n\nprintln(1)", add("println(1)", "java.util", "UUID", java = true))
        // After a comment at the top
        assertEquals("// My app\nimport util.text.{shout}\n\nprintln(1)", add("// My app\nprintln(1)", "util.text", "shout"))
        // Among other imports, in order: Java's after Zyn's
        assertEquals(
            "import a.b\nimport z.y\njimport java.util.UUID\n\nprintln(1)",
            add("import a.b\nimport z.y\n\nprintln(1)", "java.util", "UUID", java = true),
        )
        assertEquals("jimport a.b\njimport b.c\n\nx", add("jimport b.c\n\nx", "a", "b", java = true))
        // Java classes go in a jimport, never into a Zyn import of the same path
        assertEquals("import a.{c}\njimport a.b\nx", add("import a.{c}\nx", "a", "b", java = true))
        // Renamed classes keep their names
        assertEquals("jimport java.util.{List as JList, UUID}\nx", add("jimport java.util.List as JList\nx", "java.util", "UUID", java = true))
        // Into an import of the same module that names things
        assertEquals("import util.text.{shout, whisper}\nx", add("import util.text.{whisper}\nx", "util.text", "shout"))
        // Java: a second class of a package goes on the same line
        assertEquals("jimport java.util.{Random, UUID}\nx", add("jimport java.util.Random\nx", "java.util", "UUID", java = true))
        assertEquals("jimport java.util.{Random, Scanner, UUID}\nx", add("jimport java.util.{Random, UUID}\nx", "java.util", "Scanner", java = true))
        // A module imported as a whole stays, and the name gets an import of its own
        assertEquals("import util.text\nimport util.text.{shout}\nx", add("import util.text\nx", "util.text", "shout"))
    }

    @Test
    fun `organizing imports`() {
        fun organize(text: String) = ImportEditor.organize(text.trimIndent())?.let { applyChange(text.trimIndent(), it) }
        assertEquals(
            """
            import geometry
            import util.text.{shout}
            jimport java.util.{Random, UUID}

            println(geometry.origin)
            println(shout("{UUID.randomUUID()} {Random().nextInt()}"))
            """.trimIndent(),
            organize("""
                import util.text.{whisper, shout}
                jimport java.util.UUID
                jimport java.io.File
                jimport java.util.Random
                import geometry
                import unused.module

                println(geometry.origin)
                println(shout("{UUID.randomUUID()} {Random().nextInt()}"))
            """),
        )
        // Already tidy: nothing to do
        assertNull(organize("jimport java.util.UUID\n\nprintln(UUID.randomUUID())"))
        // Nothing used: the imports go, with the blank line after them
        assertEquals("println(1)", organize("jimport java.util.UUID\n\nprintln(1)"))
        // Renamed classes: kept while the new name is used
        assertEquals(
            "jimport java.util.{List as JList, UUID}\n\nprintln(JList.of(UUID.randomUUID()))",
            organize("jimport java.util.List as JList\njimport java.util.UUID\njimport java.util.Map as JMap\n\nprintln(JList.of(UUID.randomUUID()))"),
        )
        // A comment between imports: left alone
        assertNull(organize("import a.b\n// keep\nimport c.d\nx"))
    }

    @Test
    fun `finding Java classes`() {
        assertTrue("java.util.UUID" in JavaClassIndex.named("UUID", emptyList()))
        assertTrue(JavaClassIndex.named("Unsafe", emptyList()).none { it.startsWith("sun.") || it.startsWith("jdk.") })
        val lists = JavaClassIndex.named("List", emptyList()).sortedBy { JavaClassIndex.rank(it) }
        assertEquals("java.util.List", lists.first())
        assertTrue(JavaClassIndex.startingWith("LocalDa", emptyList()).containsAll(listOf("java.time.LocalDate", "java.time.LocalDateTime")))
    }

    @Test
    fun `what a Zyn file offers`() {
        val decls = ZynDeclarations.of("shapes.geometry", """
            data Point(x: Float, y: Float)
            enum Shape { Circle(r: Float), Empty }
            fn area(s: Shape): Float = 0.0
            fn String.shout(): String = uppercase()
            let origin = Point(0.0, 0.0)
            class Canvas
        """.trimIndent())
        assertEquals(
            listOf("Point DATA", "Shape ENUM", "Circle VARIANT Shape", "Empty VARIANT Shape", "area FUNCTION", "shout EXTENSION", "origin VALUE", "Canvas CLASS"),
            decls.map { listOfNotNull(it.name, it.kind.name, it.enumName).joinToString(" ") },
        )
        assertEquals("String", decls.single { it.name == "shout" }.receiver)
    }
}
