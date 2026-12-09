package com.sickworm.intellij.jugg.compiler.overlay

import com.intellij.openapi.diagnostic.Logger
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import java.io.File
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** L1 regressions for splitting large R.java inner classes without overlap or broken inheritance. */
class RJavaFixerTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val logger = mock<Logger>()

    @Test
    fun `does not split when field count equals 30000 boundary`() {
        val rFile = writeRJava("r_30000", 30_000)
        val before = rFile.readText()

        RJavaFixer(logger).fixIfNeeded(rFile)

        val after = rFile.readText()
        assertEquals(before, after)
        assertFalse(after.contains("public static class id1"))
    }

    @Test
    fun `splits 30001 fields into exact disjoint partition across id and id1`() {
        val fieldCount = 30_001
        val rFile = writeRJava("r_30001", fieldCount)

        RJavaFixer(logger).fixIfNeeded(rFile)

        val parsed = parseIdClasses(rFile)
        assertEquals(setOf("id", "id1"), parsed.keys)
        assertExactDisjointPartition(parsed, fieldCount)
        assertReachableInheritanceChain(parsed, expectedChain = listOf("id", "id1"))
    }

    @Test
    fun `splits 65000 fields into two split classes with all fields reachable and compilable`() {
        val fieldCount = 65_000
        val srcRoot = folder.newFolder("src_65000")
        val rFile = writeRJavaInRoot(srcRoot, fieldCount)

        RJavaFixer(logger).fixIfNeeded(rFile)

        val parsed = parseIdClasses(rFile)
        assertEquals(setOf("id", "id1", "id2"), parsed.keys)
        assertExactDisjointPartition(parsed, fieldCount)
        assertReachableInheritanceChain(parsed, expectedChain = listOf("id", "id1", "id2"))
        assertCompilesWithAllClassesReferenced(srcRoot, rFile, parsed)
    }

    @Test
    fun `splits 95000 fields into three split classes with full inheritance chain and compilable`() {
        val fieldCount = 95_000
        val srcRoot = folder.newFolder("src_95000")
        val rFile = writeRJavaInRoot(srcRoot, fieldCount)

        RJavaFixer(logger).fixIfNeeded(rFile)

        val parsed = parseIdClasses(rFile)
        assertEquals(setOf("id", "id1", "id2", "id3"), parsed.keys)
        assertExactDisjointPartition(parsed, fieldCount)
        assertReachableInheritanceChain(parsed, expectedChain = listOf("id", "id1", "id2", "id3"))
        assertCompilesWithAllClassesReferenced(srcRoot, rFile, parsed)
    }

    @Test
    fun `reusing same fixer instance still splits large R java after small R java`() {
        val fixer = RJavaFixer(logger)
        val smallRFile = writeRJava("r_small", 10)
        val largeRFile = writeRJava("r_large", 30_001)

        fixer.fixIfNeeded(smallRFile)
        fixer.fixIfNeeded(largeRFile)

        val parsed = parseIdClasses(largeRFile)
        assertEquals(setOf("id", "id1"), parsed.keys)
        assertExactDisjointPartition(parsed, 30_001)
        assertReachableInheritanceChain(parsed, expectedChain = listOf("id", "id1"))
    }

    private fun writeRJava(dirName: String, fieldCount: Int): File {
        val srcRoot = folder.newFolder(dirName)
        return writeRJavaInRoot(srcRoot, fieldCount)
    }

    private fun writeRJavaInRoot(srcRoot: File, fieldCount: Int): File {
        val pkgDir = File(srcRoot, "com/example/test").apply { mkdirs() }
        val rFile = File(pkgDir, "R.java")
        rFile.bufferedWriter().use { writer ->
            writer.write("package com.example.test;\n\n")
            writer.write("public final class R {\n")
            writer.write("  public static final class id {\n")
            for (i in 0 until fieldCount) {
                writer.write("    public static final int field_$i = 0x${(0x7f080000 + i).toString(16)};\n")
            }
            writer.write("  }\n")
            writer.write("}\n")
        }
        return rFile
    }

    private data class ParsedClass(
        val name: String,
        val superClass: String?,
        val fields: List<String>,
    )

    private fun parseIdClasses(rFile: File): Map<String, ParsedClass> {
        val classHeaderRegex = Regex("""^\s*public static (?:final )?class (\w+)(?: extends (\w+))? \{""")
        val fieldRegex = Regex("""^\s*public static final int (\w+)\s*=""")

        val result = linkedMapOf<String, ParsedClass>()
        var currentName: String? = null
        var currentSuper: String? = null
        var currentFields = mutableListOf<String>()

        fun flush() {
            val name = currentName ?: return
            assertFalse(result.containsKey(name), "Duplicate class declaration: $name")
            result[name] = ParsedClass(name, currentSuper, currentFields)
            currentName = null
            currentSuper = null
            currentFields = mutableListOf()
        }

        rFile.forEachLine { line ->
            val headerMatch = classHeaderRegex.find(line)
            if (headerMatch != null) {
                flush()
                currentName = headerMatch.groupValues[1]
                currentSuper = headerMatch.groupValues[2].takeIf { it.isNotEmpty() }
            } else if (currentName != null) {
                val fieldMatch = fieldRegex.find(line)
                if (fieldMatch != null) {
                    currentFields.add(fieldMatch.groupValues[1])
                } else if (line.trim() == "}") {
                    flush()
                }
            }
        }
        flush()
        return result
    }

    private fun assertExactDisjointPartition(parsed: Map<String, ParsedClass>, expectedFieldCount: Int) {
        val seenFields = mutableSetOf<String>()
        val duplicateFields = mutableListOf<String>()
        for ((className, parsedClass) in parsed) {
            assertTrue(
                parsedClass.fields.size <= 30_000,
                "Class $className has ${parsedClass.fields.size} fields (> 30000)",
            )
            for (field in parsedClass.fields) {
                if (!seenFields.add(field)) {
                    duplicateFields.add(field)
                }
            }
        }
        assertTrue(
            duplicateFields.isEmpty(),
            "Found ${duplicateFields.size} duplicate fields across split classes, sample=${duplicateFields.take(5)}",
        )
        assertEquals(expectedFieldCount, seenFields.size, "Total unique fields mismatch")
        val expectedFields = (0 until expectedFieldCount).mapTo(HashSet(expectedFieldCount)) { "field_$it" }
        assertEquals(expectedFields, seenFields, "Partition does not match original field set")
    }

    private fun assertReachableInheritanceChain(
        parsed: Map<String, ParsedClass>,
        expectedChain: List<String>,
    ) {
        val actualChain = mutableListOf<String>()
        var current: String? = "id"
        val visited = mutableSetOf<String>()
        while (current != null) {
            assertTrue(visited.add(current), "Cycle detected in inheritance chain at $current")
            actualChain.add(current)
            val parsedClass = assertNotNull(parsed[current], "Missing superclass $current in R.java")
            current = parsedClass.superClass
        }
        assertEquals(expectedChain, actualChain)
    }

    private fun assertCompilesWithAllClassesReferenced(
        srcRoot: File,
        rFile: File,
        parsed: Map<String, ParsedClass>,
    ) {
        val compiler = assertNotNull(ToolProvider.getSystemJavaCompiler(), "JDK system JavaCompiler is required")
        val consumerFile = File(srcRoot, "com/example/test/RConsumer.java")
        val sampleFields = parsed.values.flatMap { listOf(it.fields.first(), it.fields.last()) }.distinct()
        consumerFile.writeText(buildString {
            appendLine("package com.example.test;")
            appendLine("public class RConsumer {")
            appendLine("  public static int sum() {")
            appendLine("    int acc = 0;")
            for (field in sampleFields) {
                appendLine("    acc += R.id.$field;")
            }
            appendLine("    return acc;")
            appendLine("  }")
            appendLine("}")
        })

        val outputDir = folder.newFolder("javac_out_${rFile.parentFile.parentFile.parentFile.parentFile.name}")
        val exitCode = compiler.run(
            null,
            null,
            null,
            "-d",
            outputDir.absolutePath,
            rFile.absolutePath,
            consumerFile.absolutePath,
        )
        assertEquals(0, exitCode, "Expected split R.java and RConsumer.java to compile cleanly")
    }
}
