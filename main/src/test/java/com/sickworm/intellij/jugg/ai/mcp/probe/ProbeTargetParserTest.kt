package com.sickworm.intellij.jugg.ai.mcp.probe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeTargetParserTest {

    @Test
    fun `parses method targets with and without JVM descriptors`() {
        val simple = ProbeTargetParser.parse("com.example.PayViewModel#submit")
        assertTrue(simple is ProbeTargetParser.ParseResult.Success)
        val methodTarget = (simple as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.MethodTarget
        assertEquals("com.example.PayViewModel", methodTarget.className)
        assertEquals("Lcom/example/PayViewModel;", methodTarget.classSignature)
        assertEquals("submit", methodTarget.methodName)
        assertNull(methodTarget.methodDescriptor)

        val exact = ProbeTargetParser.parse("com.example.Outer\$Inner#onClick(Landroid/view/View;I)Z")
        val exactTarget = (exact as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.MethodTarget
        assertEquals("Lcom/example/Outer\$Inner;", exactTarget.classSignature)
        assertEquals("onClick", exactTarget.methodName)
        assertEquals("(Landroid/view/View;I)Z", exactTarget.methodDescriptor)

        val ctor = ProbeTargetParser.parse("com.example.Foo#<init>(Ljava/lang/String;)V")
        val ctorTarget = (ctor as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.MethodTarget
        assertEquals("<init>", ctorTarget.methodName)
        assertEquals("(Ljava/lang/String;)V", ctorTarget.methodDescriptor)

        val defaultMethod = ProbeTargetParser.parse("com.example.Foo#bar\$default")
        val defaultTarget = (defaultMethod as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.MethodTarget
        assertEquals("bar\$default", defaultTarget.methodName)

        // Class name starting with 'L' must NOT have its leading 'L' stripped unless it's a full L...; descriptor.
        val startsWithL = ProbeTargetParser.parse("Login#submit")
        val lTarget = (startsWithL as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.MethodTarget
        assertEquals("Login", lTarget.className)
        assertEquals("LLogin;", lTarget.classSignature)

        val descriptorForm = ProbeTargetParser.parse("Lcom/example/Login;#submit")
        val descTarget = (descriptorForm as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.MethodTarget
        assertEquals("com.example.Login", descTarget.className)
        assertEquals("Lcom/example/Login;", descTarget.classSignature)
    }

    @Test
    fun `parses line targets across basename package relative and full source root paths`() {
        val basename = ProbeTargetParser.parse("MainActivity.kt:42")
        val baseTarget = (basename as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.LineTarget
        assertEquals("MainActivity.kt", baseTarget.sourceFile)
        assertNull(baseTarget.packagePrefix)
        assertEquals(42, baseTarget.lineNumber)

        val pkgRel = ProbeTargetParser.parse("com/example/ui/MainActivity.kt:128")
        val pkgTarget = (pkgRel as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.LineTarget
        assertEquals("MainActivity.kt", pkgTarget.sourceFile)
        assertEquals("Lcom/example/ui/", pkgTarget.packagePrefix)
        assertEquals(128, pkgTarget.lineNumber)

        val gradleSrcRoot = ProbeTargetParser.parse("/repo/app/src/debug/kotlin/com/example/PayScreen.kt:99")
        val gradleTarget = (gradleSrcRoot as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.LineTarget
        assertEquals("PayScreen.kt", gradleTarget.sourceFile)
        assertEquals("Lcom/example/", gradleTarget.packagePrefix)
        assertEquals(99, gradleTarget.lineNumber)

        val winSrcRoot = ProbeTargetParser.parse("""C:\work\app\src\main\java\com\example\Helper.java:15""")
        val winTarget = (winSrcRoot as ProbeTargetParser.ParseResult.Success).target as ProbeTargetParser.ProbeTarget.LineTarget
        assertEquals("Helper.java", winTarget.sourceFile)
        assertEquals("Lcom/example/", winTarget.packagePrefix)
        assertEquals(15, winTarget.lineNumber)
    }

    @Test
    fun `rejects invalid targets descriptors line numbers and path traversal`() {
        val invalidInputs = listOf(
            "",
            "   ",
            "com.example.NoDelimiter",
            "com.example.Foo#",
            "#bar",
            "com.example.Foo#bar(INVALID)",
            "com.example.Foo#bar(I)",
            "MainActivity.kt:0",
            "MainActivity.kt:-5",
            "MainActivity.kt:abc",
            "../secret/MainActivity.kt:10",
            "/custom/dir/MainActivity.kt:10",
            """C:\custom\dir\MainActivity.kt:10""",
            "my-module/custom/MainActivity.kt:10",
            "README.md:12",
        )
        for (input in invalidInputs) {
            val result = ProbeTargetParser.parse(input)
            assertTrue("Expected error for '$input'", result is ProbeTargetParser.ParseResult.Error)
        }
    }
}
