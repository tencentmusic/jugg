# Jugg `exec` 运行时按需探针方案

**Purpose**: Add an on-demand in-process runtime probe capability (`exec` MCP tool / `jugg exec` CLI) so AI agents can inspect live heap state (Activity/Fragment/ViewModel/singletons/views) or inject edge-case state in Jugg-deployed Debuggable Android apps without restarting the process or polluting source code.  
**Decision**: Expose only one new tool (`exec`, dropping `runtime-context`); compile probe snippets in strict isolation using Jugg's existing `KotlinCompilerInvoker`/`JavaCompilerInvoker` + `DexFileMaker` over the merged non-test project classpath (`applicationModule` first, `R.jar` kept single-source, non-test business modules' `kotlinClassPath` added to `-Xfriend-paths`, output redirected to `isolatedOutputDir` skipping `KmModuleMergerForCompilation`); load the compiled single DEX via ephemeral `InMemoryDexClassLoader(dex, appClassLoader)` inside `ViewHierarchyServer` (`exec_dex` action) gated by `FLAG_DEBUGGABLE` and `SO_PEERCRED` UID validation, with slim `ProbeContext` and bounded JSON serialization.  
**Impact**: Touches `jvmti_agent/` (Java runtime only, bumping `agentVersion` to `1.0.97` and ViewHierarchy protocol to `1.2`, no C++ changes), `main/`, `idea/`, `cmd_line/`, `docs/skills/jugg-android-dev-loop/`, and `docs/ai/` MCP/CLI/layout-verify docs. Requires rebuilding `jugg-runtime.jar` and reinstalling the target APK once to embed protocol `1.2`.

---

## 1. 范围与边界（已批准）

1. **单一工具定位**：仅新增 1 个 MCP 工具与 CLI 命令：`exec`（`jugg exec`），不新增 `runtime-context`，不做被动自动 Diff 覆盖率插桩或常驻观测窗口。
2. **运行范围**：首版仅支持 Jugg 已部署 App（扩展 `ViewHierarchyServer` 新增 `"exec_dex"` action，不改 C++、不做非 Jugg App `am attach-agent` 引导）。
3. **隔离态全非测试 Classpath 编译（不暴露 `--module`）**：
   - 以 `applicationModule` 依赖优先，去重合并其余业务模块与 `dynamic-feature` 模块的 classpath（排除 `androidTest` 模块，`R.jar` 保持 `applicationModule` 单源顺序防遮蔽）；
   - 将参与打包的非测试业务模块 `kotlinClassPath` 一并加入 `-Xfriend-paths`，支持跨模块访问 `internal`；
   - 输出严格隔离到 `build/jugg/temp_compile/probe/<probeId>/`，跳过 `KmModuleMergerForCompilation`，不修改任何模块基线目录、增量历史或 `compile_context.db`。
4. **极薄 `ProbeContext`**：
   - 入口：`app`（`Application`）、`topActivity`（`Activity?`）、`viewModels()`（`Map<String, Any>`）、`rootViews()`（`List<View>`）；
   - 私有反射糖：`field(target, name)`、`setField(target, name, value)`、`call(target, name, vararg args)`（自动沿父类链查找 + `setAccessible(true)`，并支持 `target` 传入 `Class<?>` 访问静态成员）。
5. **安全、隔离与副作用契约**：
   - 端侧 `exec_dex` 强制校验 `ApplicationInfo.FLAG_DEBUGGABLE != 0` 与 `LocalSocket.getPeerCredentials().getUid()`（仅放行 `Process.myUid()`、`2000 (SHELL_UID)`、`0 (ROOT_UID)`），限制 DEX 大小上限 `1 MiB`；
   - 每次执行创建短生命周期 `InMemoryDexClassLoader(ByteBuffer.wrap(dexBytes), appContext.getClassLoader())`，执行后丢弃，不污染 `DexPathList`；
   - `--allow-write` 默认 `false`（显式意图声明 + `ProbeContext.setField` 写闸门 + 进程级 `processMutated` 脏状态标记）；
   - `exec` 端侧调用**禁止自动重试**（防止带副作用代码重复执行）。

---

## 2. 模块改动清单

### 2.1 `jvmti_agent/`（纯 Java 运行时壳，不改 C++）
- 修改 [build.gradle](../../../build.gradle)：`agentVersion` `1.0.96` -> `1.0.97`。
- 修改 `jvmti_agent/src/main/java/com/sickworm/intellij/jugg/viewhierarchy/ViewHierarchyServer.java`：
  - `PROTOCOL_VERSION` 升至 `"1.2"`；
  - `handleClient` 提取 peer UID，对 `exec_dex` 校验 `FLAG_DEBUGGABLE` 与 UID 白名单；
  - 新增 `exec_dex` 分发（支持 `thread=main|background`、`timeoutMs` 上限 `10000`、`allowWrite`、`maxDepth`），维护 `volatile boolean processMutated`。
- 新增 `jvmti_agent/src/main/java/com/sickworm/intellij/jugg/viewhierarchy/probe/`（自动被 `buildAgentBundle.gradle` 排除出 `jugg-instruments.jar`，仅打入 `jugg-runtime.jar`）：
  - `JuggProbeEntry.java`：探针统一入口接口 `Object run(ProbeContext ctx) throws Throwable`。
  - `ProbeContext.java`：极薄上下文（`getApp()`、`getTopActivity()`、`viewModels()`、`rootViews()`、`field(...)`、`setField(...)`、`call(...)`）。
  - `ProbeDexExecutor.java`：校验 DEX、创建 `InMemoryDexClassLoader`、加载实例化并执行、捕获所有 `Throwable` 保护现场不崩溃。
  - `ProbeValueSerializer.java`：有界防爆序列化器（深度/集合/字段/字节上限、循环引用检测、`StateFlow`/`LiveData`/已初始化 `Lazy` 解包、系统重对象摘要）。

### 2.2 `main/`
- 修改 `main/src/main/java/com/sickworm/intellij/jugg/compiler/source/kotlin/KotlinCompilerInvoker.kt`：
  - `Options` 新增 `isolatedOutputDir: File? = null`、`extraFriendPaths: List<String> = emptyList()`、`overrideDependencies: List<String>? = null`；
  - 隔离模式下 `-d` 写 `isolatedOutputDir`、跳过 `KmModuleMergerForCompilation`。
- 修改 `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/IMcpRuntime.kt`：
  - 新增只读属性 `val compileContext: ICompileContext? get() = null`。
- 修改 `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/viewhierarchy/ViewHierarchyClient.kt`：
  - `VIEW_HIERARCHY_PROTOCOL_VERSION` 升至 `"1.2"`；
  - 新增 `execDex(...)` 与响应模型，识别旧版 `Unsupported action` 并给出明确重装提示。
- 修改 `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/McpToolActionRegistry.kt`：
  - 注册 `ToolNames.EXEC = "exec"` 及 `ExecMcpToolAction()`。
- 新增 `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/probe/RuntimeProbeCompiler.kt`：
  - 提取缓存轻量 `jugg-probe-api.jar`、构建合并后的全非测试 classpath 与 friend paths、包装模板并反映射编译错误行号、调用隔离态 `KotlinCompilerInvoker`/`JavaCompilerInvoker` + `DexFileMaker(isFilePerClass = false)` 生成单 `classes.dex`、`finally` 清理临时目录。
- 新增 `main/src/main/java/com/sickworm/intellij/jugg/ai/mcp/actions/ExecMcpToolAction.kt`：
  - 参数校验、隔离编译、设备解析与 App 就绪检查、无自动重试调用 `execDex`、`16 KiB` inline 阈值与 artifact 溢出落盘。

### 2.3 `idea/` & `cmd_line/`
- 修改 `idea/src/main/java/com/sickworm/intellij/jugg/ai/mcp/IdeaMcpRuntime.kt` 与 `idea/src/main/java/com/sickworm/intellij/jugg/JuggManager.kt`：暴露 `compileContext`。
- 修改 `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/standalone/StandaloneProjectServices.kt`、`StandaloneProjectRuntime.kt`、`StandaloneProjectRegistry.kt`：暴露 `compileContext` 并在 `standaloneCapabilities` 追加 `ToolNames.EXEC`。

### 2.4 CLI 与文档
- 新增 `docs/skills/jugg-android-dev-loop/scripts/py/cmd/cmd_exec.py`。
- 修改 `jugg.py`、`jugglib.py`、`help_registry.py`、`cmd_version.py`、`SKILL.md` 及 `references/*.md`。
- 同步 `docs/ai/08_mcp_tools_list.md`、`docs/ai/08_cli_tools_list.md`、`docs/ai/08_mcp_layout_verify_design.md`。

---

## 3. 验证计划

- L1 单测：`ProbeValueSerializerTest`、`ProbeContextTest`、`ViewHierarchyServerTest`、`KotlinCompilerInvokerArgsTest`、`RuntimeProbeCompilerTest`、`ExecMcpToolActionTest`、`StandaloneRuntimeTest`。
- 产物与兼容性检查：`:jvmti_agent:buildRuntimeJar` / `:jvmti_agent:buildInstrumentJar` / `:jvmti_agent:buildAgentBundle`、`:idea:compileKotlin`、`:cmd_line:compileKotlin`、`python3 tools/check_python_compat.py --target jugg_cli`、`python3 tools/check_ai_docs.py`。
- 完成后委派只读子 Agent 审查实现 diff 对齐 `AGENTS.md` 与本方案。
