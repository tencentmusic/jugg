package com.sickworm.intellij.jugg.ai.mcp.probe

/**
 * Deterministic parser for `exec --at` breakpoint target expressions:
 * - Method target: `com.example.Foo#bar` or `com.example.Foo#bar(ILjava/lang/String;)V`
 * - Line target: `MainActivity.kt:42`, `com/example/MainActivity.kt:42`,
 *   or `app/src/main/kotlin/com/example/MainActivity.kt:42`
 */
object ProbeTargetParser {

    sealed class ProbeTarget {
        abstract val raw: String

        data class MethodTarget(
            override val raw: String,
            val className: String,
            val classSignature: String,
            val methodName: String,
            val methodDescriptor: String? = null,
        ) : ProbeTarget()

        data class LineTarget(
            override val raw: String,
            val sourceFile: String,
            val packagePrefix: String? = null,
            val lineNumber: Int,
        ) : ProbeTarget()
    }

    sealed class ParseResult {
        data class Success(val target: ProbeTarget) : ParseResult()
        data class Error(val message: String) : ParseResult()
    }

    private val CLASS_SEGMENT_REGEX = Regex("""^[A-Za-z_$][A-Za-z0-9_$-]*$""")
    private val PACKAGE_SEGMENT_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private val METHOD_NAME_REGEX = Regex("""^(<init>|<clinit>|[A-Za-z_$][A-Za-z0-9_$-]*)$""")
    private val JVM_METHOD_DESC_REGEX =
        Regex("""^\((?:\[*[ZBCSIJFD]|\[*L[A-Za-z0-9_$/-]+;)*\)(?:V|\[*[ZBCSIJFD]|\[*L[A-Za-z0-9_$/-]+;)$""")
    private val SOURCE_ROOT_REGEX =
        Regex("""^(?:.*/)?src/[^/]+/(?:java|kotlin)/(.+)$""")

    fun parse(rawInput: String?): ParseResult {
        val trimmed = rawInput?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return ParseResult.Error(
                "Breakpoint target 'at' must not be blank. " +
                    "Expected 'Class#method', 'Class#method(desc)', or 'File.kt:line'."
            )
        }

        val hashIdx = trimmed.indexOf('#')
        if (hashIdx >= 0) {
            return parseMethodTarget(trimmed, hashIdx)
        }

        val colonIdx = trimmed.lastIndexOf(':')
        if (colonIdx > 0) {
            return parseLineTarget(trimmed, colonIdx)
        }

        return ParseResult.Error(
            "Invalid breakpoint target '$trimmed'. " +
                "Expected 'Class#method', 'Class#method(desc)', or 'File.kt:line'."
        )
    }

    private fun parseMethodTarget(trimmed: String, hashIdx: Int): ParseResult {
        val rawClass = trimmed.substring(0, hashIdx).trim()
        val rawMember = trimmed.substring(hashIdx + 1).trim()
        if (rawClass.isEmpty() || rawMember.isEmpty()) {
            return ParseResult.Error(
                "Invalid method breakpoint target '$trimmed'. Expected 'com.example.Class#method[(desc)]'."
            )
        }

        val strippedClass = if (rawClass.startsWith("L") && rawClass.endsWith(";") && rawClass.length > 2) {
            rawClass.substring(1, rawClass.length - 1)
        } else {
            rawClass
        }
        val normalizedClass = strippedClass.replace('/', '.')
        val classSegments = normalizedClass.split('.')
        if (classSegments.any { !CLASS_SEGMENT_REGEX.matches(it) }) {
            return ParseResult.Error("Invalid class name '$rawClass' in breakpoint target '$trimmed'.")
        }

        val parenIdx = rawMember.indexOf('(')
        val methodName: String
        val descriptor: String?
        if (parenIdx >= 0) {
            methodName = rawMember.substring(0, parenIdx).trim()
            descriptor = rawMember.substring(parenIdx).trim()
            if (!JVM_METHOD_DESC_REGEX.matches(descriptor)) {
                return ParseResult.Error(
                    "Invalid JVM method descriptor '$descriptor' in breakpoint target '$trimmed'."
                )
            }
        } else {
            if (rawMember.contains(')') || rawMember.contains(':')) {
                return ParseResult.Error(
                    "Invalid method specifier '$rawMember' in breakpoint target '$trimmed'."
                )
            }
            methodName = rawMember
            descriptor = null
        }

        if (!METHOD_NAME_REGEX.matches(methodName)) {
            return ParseResult.Error("Invalid method name '$methodName' in breakpoint target '$trimmed'.")
        }

        val classSig = "L" + normalizedClass.replace('.', '/') + ";"
        return ParseResult.Success(
            ProbeTarget.MethodTarget(
                raw = trimmed,
                className = normalizedClass,
                classSignature = classSig,
                methodName = methodName,
                methodDescriptor = descriptor,
            )
        )
    }

    private fun parseLineTarget(trimmed: String, colonIdx: Int): ParseResult {
        val rawPath = trimmed.substring(0, colonIdx).trim().replace('\\', '/')
        val rawLine = trimmed.substring(colonIdx + 1).trim()
        val lineNumber = rawLine.toIntOrNull()
        if (lineNumber == null || lineNumber < 1) {
            return ParseResult.Error(
                "Invalid line number '$rawLine' in breakpoint target '$trimmed'. Line number must be >= 1."
            )
        }
        if (rawPath.isEmpty() || rawPath.contains("..")) {
            return ParseResult.Error("Invalid source file path '$rawPath' in breakpoint target '$trimmed'.")
        }

        val sourceRootMatch = SOURCE_ROOT_REGEX.matchEntire(rawPath)
        val sourceFile: String
        val packagePrefix: String?

        if (sourceRootMatch != null) {
            val relPath = sourceRootMatch.groupValues[1].trimStart('/')
            sourceFile = relPath.substringAfterLast('/')
            val dirPart = relPath.substringBeforeLast('/', "")
            packagePrefix = dirPart.takeIf { it.isNotEmpty() }?.let { "L$it/" }
        } else {
            val cleaned = rawPath.removePrefix("./")
            val isAbsoluteOrDrive = cleaned.startsWith("/") ||
                (cleaned.length >= 2 && cleaned[1] == ':')
            if (isAbsoluteOrDrive) {
                return ParseResult.Error(
                    "Cannot derive package prefix from source path '$rawPath' in breakpoint target '$trimmed'. " +
                        "Use a bare file name ('File.kt:line'), a package-relative path ('com/example/File.kt:line'), " +
                        "or a standard source root path ('.../src/<variant>/kotlin/com/example/File.kt:line')."
                )
            }
            sourceFile = cleaned.substringAfterLast('/')
            val dirPart = cleaned.substringBeforeLast('/', "")
            packagePrefix = if (dirPart.isEmpty()) {
                null
            } else {
                val segments = dirPart.split('/').filter { it.isNotEmpty() }
                if (segments.isNotEmpty() && segments.all { PACKAGE_SEGMENT_REGEX.matches(it) }) {
                    "L${segments.joinToString("/")}/"
                } else {
                    return ParseResult.Error(
                        "Cannot derive package prefix from directory '$dirPart' in breakpoint target '$trimmed'. " +
                            "Use a bare file name ('File.kt:line'), a package-relative path ('com/example/File.kt:line'), " +
                            "or a standard source root path ('.../src/<variant>/kotlin/com/example/File.kt:line')."
                    )
                }
            }
        }

        if (sourceFile.isEmpty() ||
            (!sourceFile.endsWith(".kt", ignoreCase = true) &&
                !sourceFile.endsWith(".java", ignoreCase = true))
        ) {
            return ParseResult.Error(
                "Invalid source file '$sourceFile' in breakpoint target '$trimmed'. " +
                    "Expected a .kt or .java file name."
            )
        }

        return ParseResult.Success(
            ProbeTarget.LineTarget(
                raw = trimmed,
                sourceFile = sourceFile,
                packagePrefix = packagePrefix,
                lineNumber = lineNumber,
            )
        )
    }
}
