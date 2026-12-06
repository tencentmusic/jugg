package com.sickworm.intellij.jugg.deploy.data

import com.googlecode.d2j.DexConstants
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.writer.DexFileWriter
import com.googlecode.d2j.reader.Op
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

class InlineMethodDetectorTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `multiple methods of same class inlined into same target deduplicate into one EffectedClassNode`() {
        val mappingFile = tempFolder.newFile("mapping_same_class.txt").apply {
            writeText(
                """
                # compiler: R8
                com.example.ClassA -> com.example.ClassA:
                    1:1:void methodOne():10:10 -> methodOne
                    2:2:void methodTwo():20:20 -> methodTwo
                com.example.Target -> com.example.Target:
                    1:1:void com.example.ClassA.methodOne():10:10 -> run
                    1:1:void run():30 -> run
                    2:2:void com.example.ClassA.methodTwo():20:20 -> run
                    2:2:void run():31 -> run
                """.trimIndent()
            )
        }

        val parsedDex = ApkParser().parseDex(
            listOf(
                buildClassDeployItem("Lcom/example/ClassA;", listOf("methodOne", "methodTwo"))
            )
        )

        val detector = InlineMethodDetector(mappingFile, Mockito.mock(Logger::class.java))
        val effected = detector.findInlineEffectedClasses(parsedDex)

        assertEquals(1, effected.size)
        val target = effected.single()
        assertEquals("Lcom/example/Target;", target.className)
        assertEquals(EffectedClassNode.EffectedType.INLINE_IMPL_CHANGE, target.effectedType)
        assertEquals(listOf("Lcom/example/ClassA;"), target.effectedByClasses)
    }

    @Test
    fun `methods from multiple classes inlined into same target merge effectedByClasses into one EffectedClassNode`() {
        val mappingFile = tempFolder.newFile("mapping_multi_class.txt").apply {
            writeText(
                """
                # compiler: R8
                com.example.ClassA -> com.example.ClassA:
                    1:1:void methodOne():10:10 -> methodOne
                com.example.ClassB -> com.example.ClassB:
                    1:1:void methodTwo():20:20 -> methodTwo
                com.example.Target -> com.example.Target:
                    1:1:void com.example.ClassA.methodOne():10:10 -> run
                    1:1:void run():30 -> run
                    2:2:void com.example.ClassB.methodTwo():20:20 -> run
                    2:2:void run():31 -> run
                com.example.OtherTarget -> com.example.OtherTarget:
                    1:1:void com.example.ClassB.methodTwo():20:20 -> execute
                    1:1:void execute():40 -> execute
                """.trimIndent()
            )
        }

        val parsedDex = ApkParser().parseDex(
            listOf(
                buildClassDeployItem("Lcom/example/ClassA;", listOf("methodOne")),
                buildClassDeployItem("Lcom/example/ClassB;", listOf("methodTwo")),
            )
        )

        val detector = InlineMethodDetector(mappingFile, Mockito.mock(Logger::class.java))
        val effected = detector.findInlineEffectedClasses(parsedDex)

        assertEquals(listOf("Lcom/example/Target;", "Lcom/example/OtherTarget;"), effected.map { it.className })
        val target = effected[0]
        assertEquals(EffectedClassNode.EffectedType.INLINE_IMPL_CHANGE, target.effectedType)
        assertEquals(listOf("Lcom/example/ClassA;", "Lcom/example/ClassB;"), target.effectedByClasses)

        val otherTarget = effected[1]
        assertEquals(EffectedClassNode.EffectedType.INLINE_IMPL_CHANGE, otherTarget.effectedType)
        assertEquals(listOf("Lcom/example/ClassB;"), otherTarget.effectedByClasses)
    }

    private fun buildClassDeployItem(classSig: String, methodNames: List<String>): DeployItem {
        val writer = DexFileWriter()
        val cv = writer.visit(DexConstants.ACC_PUBLIC, classSig, "Ljava/lang/Object;", null)
        methodNames.forEach { methodName ->
            val mv = cv.visitMethod(
                DexConstants.ACC_PUBLIC,
                Method(classSig, methodName, emptyArray(), "V"),
            )
            val code = mv.visitCode()
            code.visitRegister(1)
            code.visitStmt0R(Op.RETURN_VOID)
            code.visitEnd()
            mv.visitEnd()
        }
        cv.visitEnd()
        val bytes = writer.toByteArray()
        return DeployItem("$classSig.dex", CompileOutput.Type.Dex, bytes.size.toLong(), bytes, DeployItem.FLAG_CLASS)
    }
}
