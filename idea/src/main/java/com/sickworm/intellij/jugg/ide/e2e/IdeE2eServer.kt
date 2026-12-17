package com.sickworm.intellij.jugg.ide.e2e

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import com.google.gson.JsonSerializer
import com.intellij.execution.ProgramRunnerUtil
import com.intellij.execution.RunManager
import com.intellij.execution.executors.DefaultDebugExecutor
import com.intellij.execution.executors.DefaultRunExecutor
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DataContext
import com.intellij.openapi.actionSystem.Presentation
import com.intellij.openapi.actionSystem.impl.SimpleDataContext
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.runtime.ProjectDirNormalizer
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.awt.Component
import java.awt.event.InputEvent
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Minimal loopback-only HTTP server for IDE end-to-end automation.
 * Activated exclusively when `-Djugg.ide.e2e.port` or `JUGG_IDE_E2E_PORT` is set.
 */
object IdeE2eServer {

    const val PORT_PROPERTY = "jugg.ide.e2e.port"
    const val PORT_ENV = "JUGG_IDE_E2E_PORT"

    private const val HEADER_HOST = "Host"
    private const val HEADER_ORIGIN = "Origin"
    private const val HEADER_CONTENT_TYPE = "Content-Type"

    private val IPV4_LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private val CONVERSION_FAILED = Any()

    private data class RegisteredProject(
        val project: Project,
        val manager: JuggManager,
        val panel: JuggControlPanelController,
    )

    private class BadRequestException(message: String) : IllegalArgumentException(message)

    data class DialogChoice(
        val result: ConfirmResult,
        val checkBoxSelected: Boolean = false,
    )

    data class CapturedDialog(
        val title: String,
        val content: String,
        val result: String,
        val checkBoxSelected: Boolean,
    )

    private val logger = JuggLogger.getGlobalLogger("IdeE2eServer")
    private val projects = ConcurrentHashMap<String, RegisteredProject>()
    private val pendingDialogResult = ThreadLocal<ConfirmResult?>()
    private val queuedDialogChoices = ConcurrentLinkedQueue<DialogChoice>()
    @Volatile
    private var lastCapturedDialog: CapturedDialog? = null

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var server: HttpServer? = null
    private var executor: ExecutorService? = null

    private val gson by lazy {
        GsonBuilder()
            .serializeNulls()
            .registerTypeAdapter(File::class.java, JsonSerializer<File> { src, _, _ -> JsonPrimitive(src.path) })
            .create()
    }

    fun isRunning(): Boolean = server != null

    fun consumeDialogResult(): ConfirmResult? {
        if (!enabled) return null
        val result = pendingDialogResult.get() ?: return null
        pendingDialogResult.remove()
        return result
    }

    /**
     * Enqueues a one-shot dialog choice consumed by the next [com.sickworm.intellij.jugg.ide.ui.CommonConfirmDialog]
     * even when raised asynchronously from a background Run task. Active only when IdeE2eServer is enabled.
     */
    fun queueDialogResult(result: String, checkBoxSelected: Boolean = false): Boolean {
        if (!enabled) return false
        val parsed = ConfirmResult.valueOf(result.trim().uppercase(Locale.ROOT))
        queuedDialogChoices.add(DialogChoice(parsed, checkBoxSelected))
        return true
    }

    fun clearQueuedDialogResults() {
        queuedDialogChoices.clear()
        lastCapturedDialog = null
    }

    fun lastInterceptedDialog(): CapturedDialog? = if (enabled) lastCapturedDialog else null

    fun consumeDialogChoice(title: String, content: String): DialogChoice? {
        if (!enabled) return null
        val threadChoice = pendingDialogResult.get()?.let {
            pendingDialogResult.remove()
            DialogChoice(it, checkBoxSelected = false)
        }
        val choice = threadChoice ?: queuedDialogChoices.poll() ?: return null
        lastCapturedDialog = CapturedDialog(
            title = title,
            content = content,
            result = choice.result.name,
            checkBoxSelected = choice.checkBoxSelected,
        )
        return choice
    }

    fun register(project: Project, manager: JuggManager, panel: JuggControlPanelController) {
        val port = resolvePort() ?: return
        val key = normalizeProjectKey(project)
        synchronized(this) {
            projects[key] = RegisteredProject(project, manager, panel)
            if (server == null) {
                startServer(port)
            }
        }
    }

    fun unregister(project: Project) {
        if (projects.isEmpty() && server == null) return
        val key = normalizeProjectKey(project)
        synchronized(this) {
            projects.remove(key)
            projects.entries.removeIf { it.value.project === project }
            if (projects.isEmpty() && server != null) {
                queuedDialogChoices.clear()
                lastCapturedDialog = null
                stopServer()
            }
        }
    }

    private fun resolvePort(): Int? {
        val propRaw = System.getProperty(PORT_PROPERTY)?.takeIf { it.isNotBlank() }
        val envRaw = System.getenv(PORT_ENV)?.takeIf { it.isNotBlank() }
        val (source, raw) = when {
            propRaw != null -> PORT_PROPERTY to propRaw
            envRaw != null -> PORT_ENV to envRaw
            else -> return null
        }
        val port = raw.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        if (port == null) {
            logger.warn("Ignoring invalid $source value '$raw': expected port in 1..65535")
        }
        return port
    }

    private fun canonicalizeAndNormalizeProjectDir(path: String): String {
        val canonical = runCatching { File(path).canonicalPath }.getOrElse { path }
        return ProjectDirNormalizer.normalizeProjectDir(canonical)
    }

    private fun normalizeProjectKey(project: Project): String {
        val basePath = project.basePath
        return if (!basePath.isNullOrBlank()) {
            canonicalizeAndNormalizeProjectDir(basePath)
        } else {
            "project@${System.identityHashCode(project)}"
        }
    }

    private fun startServer(port: Int) {
        var httpServer: HttpServer? = null
        var pool: ExecutorService? = null
        try {
            httpServer = HttpServer.create(InetSocketAddress(IPV4_LOOPBACK, port), 0)
            httpServer.createContext("/invoke", ::handleInvoke)
            pool = Executors.newCachedThreadPool { runnable ->
                Thread(runnable, "jugg-ide-e2e-http").apply { isDaemon = true }
            }
            httpServer.executor = pool
            httpServer.start()
            enabled = true
            server = httpServer
            executor = pool
            logger.info("IdeE2eServer listening on 127.0.0.1:$port")
        } catch (e: Exception) {
            enabled = false
            runCatching { httpServer?.stop(0) }
            runCatching { pool?.shutdownNow() }
            logger.warn("Failed to start IdeE2eServer on 127.0.0.1:$port", e)
        }
    }

    private fun stopServer() {
        enabled = false
        runCatching { server?.stop(0) }
        server = null
        runCatching { executor?.shutdownNow() }
        executor = null
        pendingDialogResult.remove()
        logger.debug("IdeE2eServer stopped")
    }

    private fun handleInvoke(exchange: HttpExchange) {
        try {
            if (!isHostAllowed(exchange)) {
                writeError(exchange, 403, "Forbidden host")
                return
            }
            if (hasOriginHeader(exchange)) {
                writeError(exchange, 403, "Forbidden: Origin header is not allowed")
                return
            }
            if (!exchange.requestMethod.equals("POST", ignoreCase = true)) {
                writeError(exchange, 405, "Method not allowed; use POST")
                return
            }
            if (!isJsonContentType(exchange)) {
                writeError(exchange, 415, "Unsupported Media Type: Content-Type must be application/json")
                return
            }
            val body = exchange.requestBody.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            val parsed = try {
                JsonParser.parseString(body)
            } catch (e: Exception) {
                throw BadRequestException("Invalid JSON request body: ${e.message}")
            }
            if (!parsed.isJsonObject) {
                throw BadRequestException("Invalid JSON request body: expected a JSON object")
            }
            val json = parsed.asJsonObject

            val projectDir = optionalStringField(json, "projectDir")
            val target = requiredStringField(json, "target")
            val method = requiredStringField(json, "method")
            val args = json.get("args")?.takeIf { !it.isJsonNull }?.let {
                if (it.isJsonArray) it.asJsonArray else throw BadRequestException("Field 'args' must be a JSON array")
            } ?: JsonArray()
            val edt = optionalBooleanField(json, "edt", default = true)
            val dialogOverride = optionalStringField(json, "dialogResult")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { raw ->
                    runCatching { ConfirmResult.valueOf(raw.uppercase(Locale.ROOT)) }
                        .getOrElse { throw BadRequestException("Invalid dialogResult '$raw'") }
                }

            val result = executeInvocation(projectDir, target, method, args, edt, dialogOverride)
            val response = JsonObject().apply {
                addProperty("ok", true)
                add("result", serializeResult(result))
            }
            writeJson(exchange, 200, response)
        } catch (e: BadRequestException) {
            writeError(exchange, 400, e.message ?: "Bad request")
        } catch (e: Throwable) {
            writeError(exchange, 500, e.message ?: e.javaClass.simpleName, stackTraceOf(e))
        } finally {
            exchange.close()
        }
    }

    private fun isHostAllowed(exchange: HttpExchange): Boolean {
        val hostHeaders = exchange.requestHeaders[HEADER_HOST] ?: return true
        if (hostHeaders.isEmpty()) return true
        if (hostHeaders.size != 1) return false
        return isAllowedHost(hostHeaders[0])
    }

    private fun hasOriginHeader(exchange: HttpExchange): Boolean {
        val originHeaders = exchange.requestHeaders[HEADER_ORIGIN] ?: return false
        return originHeaders.isNotEmpty()
    }

    private fun isJsonContentType(exchange: HttpExchange): Boolean {
        val contentTypeHeaders = exchange.requestHeaders[HEADER_CONTENT_TYPE] ?: return false
        if (contentTypeHeaders.size != 1) return false
        val mediaType = contentTypeHeaders[0].substringBefore(';').trim()
        return mediaType.equals("application/json", ignoreCase = true)
    }

    private fun isAllowedHost(host: String): Boolean {
        if (host.isEmpty()) return false
        if (host.startsWith("[")) {
            if (host == "[::1]") return true
            if (host.startsWith("[::1]:")) {
                return isValidPort(host.substring("[::1]:".length))
            }
            return false
        }
        val colonIndex = host.indexOf(':')
        val hostname = if (colonIndex == -1) {
            host
        } else {
            if (host.indexOf(':', colonIndex + 1) != -1) return false
            if (!isValidPort(host.substring(colonIndex + 1))) return false
            host.substring(0, colonIndex)
        }
        val normalizedHost = hostname.lowercase(Locale.ROOT)
        return normalizedHost == "localhost" || normalizedHost == "127.0.0.1"
    }

    private fun isValidPort(portStr: String): Boolean {
        if (portStr.isEmpty() || portStr.length > 5 || portStr[0] == '0' || !portStr.all { it in '0'..'9' }) {
            return false
        }
        val port = portStr.toIntOrNull() ?: return false
        return port in 1..65535
    }

    private fun requiredStringField(json: JsonObject, name: String): String {
        val value = optionalStringField(json, name)?.trim()
        if (value.isNullOrEmpty()) {
            throw BadRequestException("Missing required field '$name'")
        }
        return value
    }

    private fun optionalStringField(json: JsonObject, name: String): String? {
        val element = json.get(name) ?: return null
        if (element.isJsonNull) return null
        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw BadRequestException("Field '$name' must be a string")
        }
        return element.asString
    }

    private fun optionalBooleanField(json: JsonObject, name: String, default: Boolean): Boolean {
        val element = json.get(name) ?: return default
        if (element.isJsonNull) return default
        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isBoolean) {
            throw BadRequestException("Field '$name' must be a boolean")
        }
        return element.asBoolean
    }

    private fun executeInvocation(
        projectDir: String?,
        target: String,
        method: String,
        args: JsonArray,
        edt: Boolean,
        dialogOverride: ConfirmResult?,
    ): Any? {
        return runOnEdtIfRequested(edt) {
            if (dialogOverride != null) {
                pendingDialogResult.set(dialogOverride)
            }
            try {
                when (target) {
                    "panel" -> invokeChain(resolveProject(projectDir).panel, method, args)
                    "manager" -> invokeChain(resolveProject(projectDir).manager, method, args)
                    "action" -> invokeAction(resolveProject(projectDir).project, method)
                    "run" -> invokeRun(resolveProject(projectDir).project, method, args)
                    else -> invokeFqcn(target, method, args)
                }
            } finally {
                if (dialogOverride != null) {
                    pendingDialogResult.remove()
                }
            }
        }
    }

    private fun <T> runOnEdtIfRequested(edt: Boolean, block: () -> T): T {
        val app = if (edt) runCatching { ApplicationManager.getApplication() }.getOrNull() else null
        if (app == null || app.isDispatchThread) {
            return block()
        }
        var outcome: Result<T>? = null
        app.invokeAndWait({
            outcome = runCatching(block)
        }, ModalityState.any())
        return outcome!!.getOrThrow()
    }

    private fun resolveProject(projectDir: String?): RegisteredProject {
        if (!projectDir.isNullOrBlank()) {
            val normalized = canonicalizeAndNormalizeProjectDir(projectDir)
            return projects[normalized]
                ?: throw BadRequestException("Project not registered: $projectDir")
        }
        return when (projects.size) {
            1 -> projects.values.first()
            0 -> throw BadRequestException("No registered project")
            else -> throw BadRequestException("Multiple projects registered; specify 'projectDir'")
        }
    }

    private fun invokeAction(project: Project, actionId: String): Any? {
        val action = ActionManager.getInstance().getAction(actionId)
            ?: throw IllegalArgumentException("Action not found: $actionId")
        val dataContext = SimpleDataContext.getProjectContext(project)
        val event = createActionEvent(action, dataContext)
        action.actionPerformed(event)
        return null
    }

    private fun createActionEvent(action: AnAction, dataContext: DataContext): AnActionEvent {
        // Prefer the 242+ AnActionEvent.createEvent factory when available; fall back to createFromAnAction on older AS.
        val modernEvent = runCatching {
            val uiKindClass = Class.forName("com.intellij.openapi.actionSystem.ActionUiKind")
            val noneKind = uiKindClass.getField("NONE").get(null)
            val createEvent = AnActionEvent::class.java.getMethod(
                "createEvent",
                AnAction::class.java,
                DataContext::class.java,
                Presentation::class.java,
                String::class.java,
                uiKindClass,
                InputEvent::class.java,
            )
            createEvent.invoke(null, action, dataContext, null, ActionPlaces.UNKNOWN, noneKind, null) as AnActionEvent
        }.getOrNull()
        if (modernEvent != null) {
            return modernEvent
        }
        @Suppress("DEPRECATION")
        return AnActionEvent.createFromAnAction(
            action,
            null,
            ActionPlaces.UNKNOWN,
            dataContext,
        )
    }

    private fun invokeRun(project: Project, method: String, args: JsonArray): Any? {
        val runManager = RunManager.getInstance(project)
        val configName = if (args.size() > 0 && !args[0].isJsonNull) {
            val first = args[0]
            if (!first.isJsonPrimitive || !first.asJsonPrimitive.isString) {
                throw BadRequestException("Run configuration name argument must be a string")
            }
            first.asString.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val settings = if (configName != null) {
            runManager.allSettings.firstOrNull { it.name == configName }
                ?: throw BadRequestException("Run configuration not found: $configName")
        } else {
            runManager.selectedConfiguration
                ?: throw IllegalStateException("No selected run configuration")
        }
        val executor = when (method.lowercase(Locale.ROOT)) {
            "run" -> DefaultRunExecutor.getRunExecutorInstance()
            "debug" -> DefaultDebugExecutor.getDebugExecutorInstance()
            else -> throw BadRequestException("Unsupported run method '$method'; expected 'run' or 'debug'")
        }
        ProgramRunnerUtil.executeConfiguration(settings, executor)
        return settings.name
    }

    private fun invokeFqcn(className: String, methodPath: String, args: JsonArray): Any? {
        val clazz = Class.forName(className)
        val instance = runCatching { clazz.getField("INSTANCE").get(null) }.getOrNull()
        return invokeChain(instance, methodPath, args, staticClass = if (instance == null) clazz else null)
    }

    private fun invokeChain(
        initialReceiver: Any?,
        methodPath: String,
        args: JsonArray,
        staticClass: Class<*>? = null,
    ): Any? {
        val segments = methodPath.split('.')
        if (segments.any { it.isBlank() }) {
            throw BadRequestException("Invalid method path '$methodPath'")
        }
        var receiver = initialReceiver
        var ownerClass = initialReceiver?.javaClass ?: staticClass
            ?: throw IllegalStateException("Target receiver is null")

        for (segment in segments.dropLast(1)) {
            receiver = invokeMember(receiver, ownerClass, segment, JsonArray())
                ?: throw IllegalStateException("Null value at segment '$segment' in '$methodPath'")
            ownerClass = receiver.javaClass
        }
        val result = invokeMember(receiver, ownerClass, segments.last(), args)
        return if (result === Unit) null else result
    }

    private fun invokeMember(
        receiver: Any?,
        ownerClass: Class<*>,
        name: String,
        args: JsonArray,
    ): Any? {
        val isStatic = receiver == null
        findMatchingMethod(ownerClass, name, args, isStatic)?.let { (method, convertedArgs) ->
            return callMethod(method, receiver, convertedArgs)
        }
        if (args.size() == 0) {
            val capitalized = name.replaceFirstChar { it.uppercaseChar() }
            for (getter in listOf("get$capitalized", "is$capitalized")) {
                findMatchingMethod(ownerClass, getter, args, isStatic)?.let { (method, convertedArgs) ->
                    return callMethod(method, receiver, convertedArgs)
                }
            }
            val field = runCatching { ownerClass.getField(name) }.getOrNull()
            if (field != null && Modifier.isStatic(field.modifiers) == isStatic) {
                runCatching { field.isAccessible = true }
                return field.get(receiver)
            }
        }
        if (isStatic) {
            val companion = runCatching { ownerClass.getField("Companion").get(null) }.getOrNull()
            if (companion != null) {
                return invokeMember(companion, companion.javaClass, name, args)
            }
        }
        throw NoSuchMethodException("No matching method '$name' with ${args.size()} arg(s) on ${ownerClass.name}")
    }

    private fun findMatchingMethod(
        ownerClass: Class<*>,
        name: String,
        args: JsonArray,
        isStatic: Boolean,
    ): Pair<Method, Array<Any?>>? {
        val candidates = ownerClass.methods.filter { m ->
            m.name == name &&
                m.parameterCount == args.size() &&
                !m.isBridge &&
                !m.isSynthetic &&
                Modifier.isStatic(m.modifiers) == isStatic
        }
        for (method in candidates) {
            val converted = convertArgs(args, method.parameterTypes, method.genericParameterTypes)
            if (converted != null) {
                return method to converted
            }
        }
        return null
    }

    private fun callMethod(method: Method, receiver: Any?, args: Array<Any?>): Any? {
        runCatching { method.isAccessible = true }
        return try {
            method.invoke(receiver, *args)
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
    }

    private fun convertArgs(
        args: JsonArray,
        rawTypes: Array<Class<*>>,
        genericTypes: Array<Type>,
    ): Array<Any?>? {
        val result = arrayOfNulls<Any>(args.size())
        for (i in 0 until args.size()) {
            val converted = convertValue(args[i], rawTypes[i], genericTypes[i])
            if (converted === CONVERSION_FAILED) return null
            result[i] = converted
        }
        return result
    }

    private fun convertValue(element: JsonElement, rawType: Class<*>, genericType: Type): Any? {
        if (element.isJsonNull) {
            return if (rawType.isPrimitive) CONVERSION_FAILED else null
        }
        if (rawType == JsonElement::class.java) return element
        if (rawType == Any::class.java) return jsonToPlainObject(element)

        if (rawType == String::class.java || rawType == CharSequence::class.java) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isString) element.asString else CONVERSION_FAILED
        }
        if (rawType == Boolean::class.javaPrimitiveType || rawType == Boolean::class.javaObjectType) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isBoolean) element.asBoolean else CONVERSION_FAILED
        }
        if (rawType == Int::class.javaPrimitiveType || rawType == Int::class.javaObjectType) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) element.asInt else CONVERSION_FAILED
        }
        if (rawType == Long::class.javaPrimitiveType || rawType == Long::class.javaObjectType) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) element.asLong else CONVERSION_FAILED
        }
        if (rawType == Double::class.javaPrimitiveType || rawType == Double::class.javaObjectType) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) element.asDouble else CONVERSION_FAILED
        }
        if (rawType == Float::class.javaPrimitiveType || rawType == Float::class.javaObjectType) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isNumber) element.asFloat else CONVERSION_FAILED
        }
        if (rawType == File::class.java) {
            return if (element.isJsonPrimitive && element.asJsonPrimitive.isString) File(element.asString) else CONVERSION_FAILED
        }
        if (rawType.isEnum) {
            if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return CONVERSION_FAILED
            val targetName = element.asString
            return rawType.enumConstants.firstOrNull { (it as Enum<*>).name == targetName } ?: CONVERSION_FAILED
        }
        if (Set::class.java.isAssignableFrom(rawType) || List::class.java.isAssignableFrom(rawType) ||
            Collection::class.java.isAssignableFrom(rawType)
        ) {
            if (!element.isJsonArray) return CONVERSION_FAILED
            val itemType = (genericType as? ParameterizedType)?.actualTypeArguments?.firstOrNull() as? Class<*>
                ?: Any::class.java
            val convertedItems = element.asJsonArray.map { item ->
                val v = convertValue(item, itemType, itemType)
                if (v === CONVERSION_FAILED) return CONVERSION_FAILED
                v
            }
            return if (Set::class.java.isAssignableFrom(rawType)) LinkedHashSet(convertedItems) else convertedItems
        }
        return CONVERSION_FAILED
    }

    private fun jsonToPlainObject(element: JsonElement): Any? = when {
        element.isJsonNull -> null
        element.isJsonPrimitive -> {
            val p = element.asJsonPrimitive
            when {
                p.isBoolean -> p.asBoolean
                p.isNumber -> p.asNumber
                else -> p.asString
            }
        }
        element.isJsonArray -> element.asJsonArray.map(::jsonToPlainObject)
        element.isJsonObject -> element.asJsonObject.entrySet().associate { it.key to jsonToPlainObject(it.value) }
        else -> null
    }

    private fun serializeResult(value: Any?): JsonElement {
        if (value == null) return JsonNull.INSTANCE
        if (value is JsonElement) return value
        if (value is Component || value is Project || value is Class<*>) {
            return JsonPrimitive(value.toString())
        }
        return try {
            gson.toJsonTree(value)
        } catch (_: Throwable) {
            JsonPrimitive(value.toString())
        }
    }

    private fun writeError(exchange: HttpExchange, status: Int, message: String, stack: String? = null) {
        val response = JsonObject().apply {
            addProperty("ok", false)
            addProperty("error", message)
            if (stack != null) addProperty("stack", stack)
        }
        writeJson(exchange, status, response)
    }

    private fun writeJson(exchange: HttpExchange, status: Int, payload: JsonObject) {
        val bytes = gson.toJson(payload).toByteArray(StandardCharsets.UTF_8)
        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private fun stackTraceOf(error: Throwable): String {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        return sw.toString()
    }
}
