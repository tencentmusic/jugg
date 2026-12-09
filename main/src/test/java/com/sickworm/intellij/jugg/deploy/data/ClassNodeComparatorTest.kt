package com.sickworm.intellij.jugg.deploy.data

import com.googlecode.d2j.DexConstants
import com.sickworm.intellij.jugg.JuggInternalException
import com.sickworm.intellij.jugg.compiler.ClassNode
import com.sickworm.intellij.jugg.compiler.FieldNode
import com.sickworm.intellij.jugg.compiler.MethodNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.test.assertFailsWith

class ClassNodeComparatorTest {

    @Test
    fun `comparing different class names throws JuggInternalException`() {
        val oldClass = classNode(className = "Lcom/example/A;")
        val newClass = classNode(className = "Lcom/example/B;")

        assertFailsWith<JuggInternalException> {
            ClassNodeComparator(oldClass, newClass).compare()
        }
    }

    @Test
    fun `adding instance fields or static primitive fields remains hot-reloadable while static reference fields do not`() {
        val base = classNode()
        val withInstanceRefField = classNode(
            fields = listOf(FieldNode("Lcom/example/Demo;", DexConstants.ACC_PRIVATE, "name", "Ljava/lang/String;")),
        )
        val instanceDiff = ClassNodeComparator(base, withInstanceRefField).compare()
        assertFalse(instanceDiff.isSameStructure)
        assertTrue(instanceDiff.isCanHotReload)

        val primitiveDescriptors = listOf("Z", "B", "C", "S", "I", "J", "F", "D")
        val withStaticPrimitives = classNode(
            fields = primitiveDescriptors.mapIndexed { idx, desc ->
                FieldNode("Lcom/example/Demo;", DexConstants.ACC_STATIC or DexConstants.ACC_PUBLIC, "p$idx", desc)
            },
        )
        val primitiveDiff = ClassNodeComparator(base, withStaticPrimitives).compare()
        assertFalse(primitiveDiff.isSameStructure)
        assertTrue("All 8 static primitive types should remain hot-reloadable", primitiveDiff.isCanHotReload)

        val withStaticReference = classNode(
            fields = listOf(FieldNode("Lcom/example/Demo;", DexConstants.ACC_STATIC, "ref", "Ljava/lang/String;")),
        )
        val staticRefDiff = ClassNodeComparator(base, withStaticReference).compare()
        assertFalse(staticRefDiff.isSameStructure)
        assertFalse("Adding a static reference field must disallow hot reload", staticRefDiff.isCanHotReload)
    }

    @Test
    fun `superclass, interface, member deletion, and generic signature changes disable hot reload`() {
        val existingField = FieldNode("Lcom/example/Demo;", DexConstants.ACC_PRIVATE, "items", "Ljava/util/List;", "Ljava/util/List<Ljava/lang/String;>;")
        val existingMethod = MethodNode("Lcom/example/Demo;", DexConstants.ACC_PUBLIC, "run", "(Ljava/util/List;)V", "(Ljava/util/List<Ljava/lang/String;>;)V")
        val base = classNode(
            superClass = "Ljava/lang/Object;",
            interfaces = listOf("Ljava/lang/Runnable;"),
            fields = listOf(existingField),
            methods = listOf(existingMethod),
            genericSignature = "<T:Ljava/lang/Object;>Ljava/lang/Object;",
        )

        assertTrue(ClassNodeComparator(base, base).compare().let { it.isSameStructure && it.isCanHotReload })

        val parentChanged = ClassNodeComparator(base, classNode(
            superClass = "Lcom/example/Base;",
            interfaces = base.interfaceNames, fields = base.fields, methods = base.methods,
            genericSignature = base.genericSignature,
        )).compare()
        assertFalse(parentChanged.isCanHotReload)
        assertEquals(listOf("Ljava/lang/Object;" to "Lcom/example/Base;"), parentChanged.modifiedParentClass)

        val interfaceAdded = ClassNodeComparator(base, classNode(
            interfaces = listOf("Ljava/lang/Runnable;", "Ljava/io/Serializable;"),
            fields = base.fields, methods = base.methods, genericSignature = base.genericSignature,
        )).compare()
        assertFalse(interfaceAdded.isCanHotReload)
        assertEquals(listOf("Ljava/io/Serializable;"), interfaceAdded.addedInterfaces)

        val interfaceDeleted = ClassNodeComparator(base, classNode(
            interfaces = emptyList(),
            fields = base.fields, methods = base.methods, genericSignature = base.genericSignature,
        )).compare()
        assertFalse(interfaceDeleted.isCanHotReload)
        assertEquals(listOf("Ljava/lang/Runnable;"), interfaceDeleted.deletedInterfaces)

        val fieldDeleted = ClassNodeComparator(base, classNode(
            interfaces = base.interfaceNames, fields = emptyList(), methods = base.methods,
            genericSignature = base.genericSignature,
        )).compare()
        assertFalse(fieldDeleted.isCanHotReload)
        assertEquals(1, fieldDeleted.deletedFields.size)

        val methodDeleted = ClassNodeComparator(base, classNode(
            interfaces = base.interfaceNames, fields = base.fields, methods = emptyList(),
            genericSignature = base.genericSignature,
        )).compare()
        assertFalse(methodDeleted.isCanHotReload)
        assertEquals(1, methodDeleted.deletedMethods.size)

        val classSigChanged = ClassNodeComparator(base, classNode(
            interfaces = base.interfaceNames, fields = base.fields, methods = base.methods,
            genericSignature = "<T:Ljava/lang/Number;>Ljava/lang/Object;",
        )).compare()
        assertFalse(classSigChanged.isCanHotReload)
        assertEquals(
            "<T:Ljava/lang/Object;>Ljava/lang/Object;" to "<T:Ljava/lang/Number;>Ljava/lang/Object;",
            classSigChanged.modifiedGenericSignature,
        )

        val methodSigChanged = ClassNodeComparator(base, classNode(
            interfaces = base.interfaceNames,
            fields = base.fields,
            methods = listOf(MethodNode("Lcom/example/Demo;", DexConstants.ACC_PUBLIC, "run", "(Ljava/util/List;)V", "(Ljava/util/List<Ljava/lang/Integer;>;)V")),
            genericSignature = base.genericSignature,
        )).compare()
        assertFalse(methodSigChanged.isCanHotReload)
        assertEquals(1, methodSigChanged.modifiedGenericSignatureMethods.size)

        val fieldSigChanged = ClassNodeComparator(base, classNode(
            interfaces = base.interfaceNames,
            fields = listOf(FieldNode("Lcom/example/Demo;", DexConstants.ACC_PRIVATE, "items", "Ljava/util/List;", "Ljava/util/List<Ljava/lang/Integer;>;")),
            methods = base.methods,
            genericSignature = base.genericSignature,
        )).compare()
        assertFalse(fieldSigChanged.isCanHotReload)
        assertEquals(1, fieldSigChanged.modifiedGenericSignatureFields.size)
    }

    @Test
    fun `effectMethods excludes abstract-flag-only change and flags newly added abstract method on abstract class`() {
        val oldAbstractMethod = MethodNode(
            "Lcom/example/Base;", DexConstants.ACC_PUBLIC or DexConstants.ACC_ABSTRACT, "compute", "()V",
        )
        val newConcreteMethod = MethodNode(
            "Lcom/example/Base;", DexConstants.ACC_PUBLIC, "compute", "()V",
        )
        val newExtraAbstractMethod = MethodNode(
            "Lcom/example/Base;", DexConstants.ACC_PUBLIC or DexConstants.ACC_ABSTRACT, "render", "()V",
        )
        val oldClass = classNode(
            className = "Lcom/example/Base;",
            access = DexConstants.ACC_PUBLIC or DexConstants.ACC_ABSTRACT,
            methods = listOf(oldAbstractMethod),
        )
        val newClass = classNode(
            className = "Lcom/example/Base;",
            access = DexConstants.ACC_PUBLIC or DexConstants.ACC_ABSTRACT,
            methods = listOf(newConcreteMethod, newExtraAbstractMethod),
        )

        val diff = ClassNodeComparator(oldClass, newClass).compare()

        assertTrue("compute() only dropped ACC_ABSTRACT so it should not be in effectMethods", diff.effectMethods.isEmpty())
        assertTrue(diff.isAddedAbstractMethodForNonAbstractClass)
    }

    private fun classNode(
        className: String = "Lcom/example/Demo;",
        access: Int = DexConstants.ACC_PUBLIC,
        superClass: String = "Ljava/lang/Object;",
        interfaces: List<String> = emptyList(),
        fields: List<FieldNode> = emptyList(),
        methods: List<MethodNode> = emptyList(),
        genericSignature: String? = null,
    ): ClassNode {
        return ClassNode(
            dexFileName = "classes.dex",
            className = className,
            access = access,
            methods = methods,
            fields = fields,
            interfaceNames = interfaces,
            superClass = superClass,
            sourceArg = "Demo.kt",
            genericSignature = genericSignature,
        )
    }
}
