package com.sickworm.intellij.jugg.deploy.data

import com.googlecode.d2j.DexConstants
import com.googlecode.d2j.Method
import com.googlecode.d2j.dex.writer.DexFileWriter
import com.googlecode.d2j.reader.Op
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.MethodNode
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class IncrementalDeployDataDatabaseTest {

    @Test
    fun `init indexes subclassRefs so base method change finds caller invoking inherited method on subclass`() {
        val db = IncrementalDeployDataDatabase(Mockito.mock(Logger::class.java))
        db.init(buildHierarchyDeployItems())

        val changedBaseMethod = MethodNode(
            owner = BASE_CLASS,
            access = DexConstants.ACC_PUBLIC,
            name = "greet",
            desc = "()V",
        )
        val effected = db.getEffectedSourceAndClass(
            changedMethodRefs = listOf(changedBaseMethod),
            changedFieldRefs = emptyList(),
            changedAbstractClasses = emptyList(),
            changedGenericSignatureClasses = emptyList(),
        )

        val callerNode = effected.find { it.className == CALLER_CLASS }
        assertTrue(
            "Expected $CALLER_CLASS to be effected via subclass inheritance, actual=$effected",
            callerNode != null,
        )
        assertEquals("Caller.kt", callerNode!!.sourceFileName)
        assertTrue(callerNode.effectedByClasses.contains(CHILD_CLASS))
    }

    @Test
    fun `init indexes subclassRefs so changed abstract base class finds concrete subclass`() {
        val db = IncrementalDeployDataDatabase(Mockito.mock(Logger::class.java))
        db.init(buildHierarchyDeployItems())

        val baseClassNode = db.deployedClasses.getValue(BASE_CLASS)
        val effected = db.getEffectedSourceAndClass(
            changedMethodRefs = emptyList(),
            changedFieldRefs = emptyList(),
            changedAbstractClasses = listOf(baseClassNode),
            changedGenericSignatureClasses = emptyList(),
        )

        val childNode = effected.find { it.className == CHILD_CLASS }
        assertTrue(
            "Expected concrete subclass $CHILD_CLASS to be effected by abstract base class change, actual=$effected",
            childNode != null,
        )
        assertEquals("Child.kt", childNode!!.sourceFileName)
        assertTrue(childNode.effectedByClasses.contains(BASE_CLASS))
    }

    @Test
    fun `commitDeployedData indexes subclassRefs identically to init`() {
        val deployItems = buildHierarchyDeployItems()
        val parsedDex = ApkParser().parseDex(deployItems)

        val db = IncrementalDeployDataDatabase(Mockito.mock(Logger::class.java))
        db.commitDeployedData(
            JuggDeployData(
                apks = emptyList(),
                newClasses = emptyList(),
                hotFixModifiedClasses = emptyList(),
                hotReloadModifiedClasses = emptyList(),
                effectedClassNodes = emptyList(),
                overlays = emptyList(),
                parsedDex = parsedDex,
                isFullRes = false,
                isWarmUp = false,
            )
        )

        val changedBaseMethod = MethodNode(
            owner = BASE_CLASS,
            access = DexConstants.ACC_PUBLIC,
            name = "greet",
            desc = "()V",
        )
        val methodEffected = db.getEffectedSourceAndClass(
            changedMethodRefs = listOf(changedBaseMethod),
            changedFieldRefs = emptyList(),
            changedAbstractClasses = emptyList(),
            changedGenericSignatureClasses = emptyList(),
        )
        assertEquals(listOf(CALLER_CLASS), methodEffected.map { it.className })

        val baseClassNode = db.deployedClasses.getValue(BASE_CLASS)
        val abstractEffected = db.getEffectedSourceAndClass(
            changedMethodRefs = emptyList(),
            changedFieldRefs = emptyList(),
            changedAbstractClasses = listOf(baseClassNode),
            changedGenericSignatureClasses = emptyList(),
        )
        assertEquals(listOf(CHILD_CLASS), abstractEffected.map { it.className })
    }

    private fun buildHierarchyDeployItems(): List<DeployItem> {
        val baseDex = buildDexBytes { writer ->
            val cv = writer.visit(
                DexConstants.ACC_PUBLIC or DexConstants.ACC_ABSTRACT,
                BASE_CLASS,
                "Ljava/lang/Object;",
                null,
            )
            cv.visitSource("Base.kt")
            val mv = cv.visitMethod(
                DexConstants.ACC_PUBLIC,
                Method(BASE_CLASS, "greet", emptyArray(), "V"),
            )
            val code = mv.visitCode()
            code.visitRegister(1)
            code.visitStmt0R(Op.RETURN_VOID)
            code.visitEnd()
            mv.visitEnd()
            cv.visitEnd()
        }

        val childDex = buildDexBytes { writer ->
            val cv = writer.visit(
                DexConstants.ACC_PUBLIC,
                CHILD_CLASS,
                BASE_CLASS,
                null,
            )
            cv.visitSource("Child.kt")
            cv.visitEnd()
        }

        val callerDex = buildDexBytes { writer ->
            val cv = writer.visit(
                DexConstants.ACC_PUBLIC,
                CALLER_CLASS,
                "Ljava/lang/Object;",
                null,
            )
            cv.visitSource("Caller.kt")
            val mv = cv.visitMethod(
                DexConstants.ACC_PUBLIC,
                Method(CALLER_CLASS, "invokeChild", arrayOf(CHILD_CLASS), "V"),
            )
            val code = mv.visitCode()
            code.visitRegister(2)
            code.visitMethodStmt(
                Op.INVOKE_VIRTUAL,
                intArrayOf(1),
                Method(CHILD_CLASS, "greet", emptyArray(), "V"),
            )
            code.visitStmt0R(Op.RETURN_VOID)
            code.visitEnd()
            mv.visitEnd()
            cv.visitEnd()
        }

        return listOf(
            DeployItem("Base.dex", CompileOutput.Type.Dex, 1L, baseDex, DeployItem.FLAG_CLASS),
            DeployItem("Child.dex", CompileOutput.Type.Dex, 2L, childDex, DeployItem.FLAG_CLASS),
            DeployItem("Caller.dex", CompileOutput.Type.Dex, 3L, callerDex, DeployItem.FLAG_CLASS),
        )
    }

    private fun buildDexBytes(block: (DexFileWriter) -> Unit): ByteArray {
        val writer = DexFileWriter()
        block(writer)
        return writer.toByteArray()
    }

    companion object {
        private const val BASE_CLASS = "Lcom/example/Base;"
        private const val CHILD_CLASS = "Lcom/example/Child;"
        private const val CALLER_CLASS = "Lcom/example/Caller;"
    }
}
