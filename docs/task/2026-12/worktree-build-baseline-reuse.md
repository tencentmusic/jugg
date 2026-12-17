# Jugg 编译缓存管理：跨 worktree 复制与原目录切分支（已确认实施范围）

**Purpose** — Reuse current Jugg compilation state across worktrees and branch switches.
**Decision** — Save explicitly, copy to a new worktree through the skill, and automatically try one compatible snapshot before a baseline-related Gradle fallback. Retain bounded, independently restorable snapshots.
**Impact** — No snapshots are created during normal builds. Restoring reuses completed incremental work and keeps unfinished inputs pending. The approved scope includes configurable quotas through existing settings.

## 1. 用户操作

### 1.1 两个目录同时存在

在 B 中执行，或通过已有的全局参数指定 B。以下均为拟议用法。

```sh
jugg cache copy --from /projects/app-main
jugg --project-dir /projects/app-feature --console=json cache copy --from /projects/app-main
```

`--from` 是源 Gradle 工程根 A，当前工程是目标 B。允许显式选择另一个兼容的本地 checkout，不限于主 worktree。CLI 只搬运一次当前可恢复的编译状态并修正路径，成功后 B 能独立使用它。源选择、是否编译、何时部署交给 Agent。普通 Run、状态查询、Git 操作和后台任务都不触发跨工程复制或自动保存。跨目录复制不在全局留副本。没有每次全量发布、自动分支监听、Git hook 或独立设置页面。

`cache copy` 只初始化缺少可用基线的 B。已有可用缓存时保持原状并明确返回 `targetReady`，不增加覆盖选项。损坏或与本次请求冲突的本地状态单独报告，不擅自删除。复制不执行 Gradle、Sync、安装或启动应用，也不改变 A 的分支、文件、选择的配置和部署历史。成功仅表示缓存已导入，后续编译和部署有各自的结果。

### 1.2 同一目录临时切换分支

在原分支显式执行一次 save，切回后照常 Run。IDEA 和 Standalone 在即将因缓存问题降级时自动尝试恢复。只看代码或当前缓存仍能增量时，无需额外复制。Git 操作由用户或已获授权的 Agent 完成。

```sh
jugg cache save
git switch hotfix
# Work and build normally on hotfix.
git switch feature/player
jugg compile
```

| 操作 | 语义 |
| --- | --- |
| `jugg cache save` | 按当前工程、分支、模块、变体及 BuildTarget 保存当前可恢复状态。成功后活动缓存仍可用。没有可用状态就说明原因，不自动编译。 |
| `jugg cache save --name before-rebase` | 显式命名，保护该快照免受容量淘汰。分支含斜杠按完整名称处理。detached HEAD 保存时要求命名。 |
| `jugg cache restore` | 手动立即恢复当前分支的默认快照，即使活动缓存仍然可用。允许明确替换当前活动缓存，保留快照。 |
| `jugg cache restore --name before-rebase` | 手动选取命名快照，允许分支改名，仍需检查实际兼容性。手动恢复失败不启动 Gradle。 |
| `jugg cache list` | 只读本工程摘要。展示不可变快照 ID、名称或分支、模块、变体、保存时 HEAD、保存时间、最近使用时间、逻辑大小、保护状态和额度。 |
| `jugg cache list --all` | 按工程列出当前全局目录的快照和用量，包括原目录已删除的记录。 |
| `jugg cache drop <id>` | 删除一份指定快照，包括显式指定的受保护快照。保留活动缓存、源码、配置和其他快照。 |

### 1.3 谁决定保存和恢复

- **新 worktree** 由 Skill 自动找兼容工程并复制，主工程也需要降级时按第 2 节先编译主工程。没有用户请求不创建持久快照。
- **同目录切分支** 仅当用户明确要求保留当前缓存，或已指定一套保存策略时，Agent 才在切走前执行 save 并检查结果。普通 checkout、Run、Sync、降级、自动恢复和退出都不隐式 save。若两个分支都想保留，分别在离开前保存一次。当前状态已被改写且没有快照，不能追溯重建旧版本。
- **普通编译需要降级** 由共享 Runtime 在编译预检时自动找回快照，覆盖手动 IDE Run 和 CLI。Agent 不解析日志猜测降级，不为每次构建启动额外的 list 或 restore 进程。显式要求 Gradle、取消和用户禁止降级的约束仍然有效。手动 restore 用于主动切换、指定名称和排查问题。
- **删除** 由用户按 ID 明确操作或由已授权的 Agent 代办。Skill 不为让一次 save 成功而擅自 drop。默认快照的容量淘汰规则见第 4 节，save 的帮助和结果需说明它与命名快照的区别。

### 1.4 降级前自动恢复

1. **触发点。** 在 JuggCompilerHelper 的首次增量预检内，处理完初始化和文件变化后，按明确的内部原因进入。候选原因是缺少基线、模型缺失、切换目标或命令、当前基线与构建输入不兼容，或相对当前基线改动过多。仅在新的快照可消除该原因时采用。涉及大改动或依赖确认时在弹窗前判定，不能在用户已选 Gradle 后再替换决定。Standalone 尚无配置时沿用原初始化和必要的模型探测。自动恢复不替用户猜测配置。
2. **跳过条件。** 普通增量预检通过、Force Gradle、显式清理或设置失效、设备或安装问题、无改动重建、Git 查询失败、上次 Gradle 失败后的强制修复、已开始增量编译后的错误或重试均不触发。status 只读预测，needFallback 不能独自触发恢复。若本次输入自身必须全量，不能用旧快照掩盖。
3. **快速筛选。** 复用 list 的元数据读取方法，先按工程、当前分支、模块、变体、目标、命令、模型版本和设置修订筛选。自动候选限本工程、本分支，包含与该分支关联的命名快照。detached HEAD 不猜。元数据中优先选保存时 HEAD 与当前一致的快照，同等条件按保存时间由新到旧。实际补编范围在选中后计算。分支名和 HEAD 只用于筛选，不作为内容一致的证据。无元数据候选时不打开 APK、不遍历 classpath、不运行 Gradle 探测，不持锁执行外部命令。只对选中的一个候选读取大文件并复核依赖、输入、路径和产物完整性。
4. **一次尝试。** 在工程写事务中暂存候选，保留原状态，重载后重新计算变化并重跑一次预检。先停止或隔离上一代的 Git 检查和文件事件，避免重复对话框及旧结果污染。同一用户 Run 最多一次自动导入，递归重试不重复扫描。预检通过才提交替换并更新最近使用时间。失败或仍需降级则回滚并沿用原决策，禁止 Gradle 时报告未命中，取消直接结束。后续普通源码编译失败不反复换缓存。日志给出原降级原因、命中 ID、待编译数量和耗时，未命中时保留原原因。

## 2. Jugg skill 的跨 worktree 决策顺序

把判断放在首次 `compile` / `deploy` 前，覆盖普通和 auto-run 流程。等第一次调用自动降级后再判断会错过节省全量构建的机会。复用已有可信状态，只有需要时才查询。

1. **先看 B。** 用户指定强制全量、清理重建，或 B 的改动按现有增量限制必须全量时，直接按 B 的原流程处理。B 有可用缓存时先走正常 Run。缺少基线的新 worktree 先检查 A，不要求 Agent 手动 restore 或根据 list 猜测可用性。复制不可用时，B 仍可在正常预检中自动恢复。用户禁止 Gradle 时，只能复用已有缓存，遵守现有禁降级策略，不在 A 偷跑全量。安装、查询、纯代码阅读不触发这套操作。
2. **找 A。** 用户指定来源时优先使用它。否则只对新 linked worktree 自动选择同一 Git 仓库的主工作区。用 `git rev-parse --show-toplevel`、`git worktree list --porcelain` 和规范化 common dir 核对主工作区。读取首个 worktree 记录的完整路径，保留空格，遇到转义或歧义时先核实。把 B 的 Gradle 根相对 Git 根的路径映射到 A，支持仓库内多工程。裸仓库、缺失或歧义、A 与 B 为同一路径时不猜测。Agent 通过 CLI 操作，禁止直接复制整个 build 目录。
3. **检查 A 是否值得复用。** 核对构建目标、模块、变体和影响构建的配置。A、B 有独立源码改动是正常情况。若 B 修改了构建逻辑、依赖或存在无法增量表达的删除，且 A 的构建无法覆盖，就不要为 B 先编译 A。A 忙时等同一项目正在进行的构建完成再查，不能中断它。并行 Agent 在准备 A 前重新检查，已有可用结果直接使用。
4. **A 已有有效缓存就直接复制。** `status.data.hasBeenFullCompiled` 仅表明有完成标记和有效 Git 历史，复制命令检查实际文件。单独的 `needFallback=true` 可能由设备、待处理文件数量或部署状态引起，不能据此给 A 重编。若 A 的有效基线仍适用于 B，优先复制。
5. **若 B 是新 worktree，且主工程 A 也需要因编译基线问题降级，优先在 A 编译一次，再复制给 B。** 前提是两边目标相同、A 的构建可供 B 复用，且这次任务允许 Gradle。A 缺基线，或复制报告源基线不完整且 A 自身也需刷新时，先在 A 执行一次不部署的 `jugg compile`，由缺基线等已有预检触发 Gradle。检查终态、编译成功和可用基线，再从 A 复制到 B。这样后续 C、D 直接从 A 取。若预检自动恢复后已能增量，直接复用该结果，如实报告没有全量刷新。禁止以准备缓存为由自动在 A 执行会安装并启动应用的 `gradle-build`。若 A 仅能通过强制全量修复且普通 compile 不会触发它，报告原因，按 B 原流程处理。
6. **回到 B 完成任务。** 用 B 的配置执行用户原本要求的 compile、deploy 或验证，所有设备操作都在 B 上。若 A 已经失败，保留其真实原因。共享的源码、配置或环境错误先处理，A 独有的阻塞不能阻止可独立完成的 B。复制不兼容时只在 B 执行允许的原有流程，不反复编译 A 或在两端来回复制。用户禁止降级且不能保证增量时，停止并说明原因。

示例中 A 和 B 都没有基线，且本次需求只验证编译。Agent 逐条检查结果后再执行下一条。

```sh
jugg --project-dir "$B" --console=json status --refresh-changes false
jugg --project-dir "$A" --console=json status --refresh-changes false
# Only when A also needs a compatible full build and Gradle is allowed.
jugg --project-dir "$A" --console=json compile
jugg --project-dir "$B" --console=json cache copy --from "$A"
jugg --project-dir "$B" --console=json compile
```

编译类命令要检查顶层 status 和 data.status 的终态，检查 isCompileSuccess 及可用的 data.runResult.isGradleCompile。IDEA 的全量初始化可能晚于编译返回，不能据此直接再触发一次全量。等待初始化完成并复查，最终以复制结果为准。若用户要部署，最后一条直接换成 B 的 deploy。显式传工程根，避免当前目录和 Runtime 路由误选。Agent 最终分别报告 A 是否执行了全量、复制结果、B 实际编译方式与用户请求的验证结果。

## 3. 最小实现

### 调用与并发

沿用 Python CLI → 目标项目 MCP → IDEA / Standalone。新增一个项目级工具 `cache`。必填 projectDir 和 action（copy、save、restore、list、drop）。仅 copy 需要 sourceProjectDir，仅 save 和 restore 支持可选 name，仅 drop 要求不可变 id，支持 list --all 查看当前全局目录中的跨工程用量和孤立记录。拒绝不属于当前操作的参数。前一稿的 copy-cache 尚未发布，统一为 cache copy，无需保留别名。客户端只负责参数、绝对路径和展示，Runtime 必须确认解析后的项目就是指定的 B，不能因父目录匹配写错工程。无设备参数，无编译中断语义。长复制使用适合文件操作的超时，超时或连接中断先查询 B，禁止盲目重发写请求。

返回结构沿用 MCP。copy 成功返回 outcome（copied 或 targetReady）、源基准 commit、文件数、字节数和耗时。save、restore 和 drop 返回对应 outcome、快照身份和结果，list 返回元数据数组。区分快照缺失、目标不明、不可兼容与写入失败。失败给稳定的原因，例如 sourceBusy、sourceMissing、sourceInvalid、targetBusy、targetConflict、incompatible 和 copyFailed，CLI 对失败返回非零。忙与失败不能伪装成无缓存。只输出必要路径和诊断，不输出配置正文、凭据或原始命令。

读取 A 前校验真实根路径、Gradle 工程身份和可解析的基准提交。显式来源也要能映射模块和 Git 根。禁止源目标相同、缓存目录相互包含或符号链接逃逸。B 在导入前持项目写事务复查状态。A 离线读取时非阻塞获取 A 的独立租约，排除同 JVM 写入，忙则释放并返回。禁止持有 B 的锁等待 A。不得为读取切换 A 的 Runtime owner。A 已有所属 Host 时，优先由该 Host 导出一致状态并释放 A，再在 B 写事务内导入。A 离线时只在可以证明磁盘状态完整时读取。复制前后校验源的完成、失败、代次和关键文件一致性，外部 Gradle 改写导致状态不确定时丢弃临时结果。源文件按只读方式解析，不能使用会在读取失败时删除源文件或标记的恢复入口。

### 复制内容与路径修正

| 对象 | 处理 |
| --- | --- |
| Gradle 模型及 included builds | 读取源模型，按目标根重建模块、源码、资源、Manifest、依赖及工具路径，重新序列化到 B。included build 清单按文件名定位并写成 B 的路径。保留 B 的 IDEA 模型、配置和选择。目标没有配置时沿用现有从模型生成配置的流程，不从 A 复制 SSH、安装脚本或签名凭据。对含凭据的模型先剔除敏感值，缺失签名能力时明确报告。 |
| 编译上下文和产物 | 按同一时刻的编译上下文收集当前 APK / split、已写入增量结果的实际 classpath、生成源、R、必要的生成依赖和模块构建路径。已备份路径按 Jugg 根迁移。未开启备份时用 ModuleBuildPathInfo.allBuildPaths 从真实模块输出收集到 B 私有 classpath，禁止覆盖 B 的 Gradle 输出。仓库内依赖映射到 B，外部 SDK 和依赖仅在可用且匹配时沿用。 |
| 增量历史与产物 | 连同当前 classpath 保存匹配的 FullBuildInfo、Git 根与历史 changedFiles、构建文件差异基准、可重放的 DEX / 资源表 / Manifest / assets / native 增量以及必要的生成状态。写目标 history_project_dir.txt。按逻辑 APK 归属重建路径派生的目录和引用，不能把旧绝对路径当键。 |
| 未完成状态 | 记录待编译、已编译未部署的输入路径和需要重做的工作。不能单独复制正在写入的 staging，不能把待部署状态当成已安装。 |
| 设备和进程 | 不携带 runtime 锁、owner、设备序列号、部署缓存、overlay ID、日志、临时文件和活动 SQLite。源文件索引和影响分析可由目标重建。恢复后核实设备实际 APK 和补丁，必要时重新安装并重放当前快照的有效增量。 |

CI 的 `CmdLineContextManager.createCompileContext()` 已区分 convertSourceBaseDir 和 convertBuildBaseDir。抽取纯路径转换到 main，CI 与复制入口共用。CI 的 `loadCiProjectInfo` 已按清单旁的文件名找 included build。保留 CI 的一次性副本、版本策略和输入语义，不调用 CI 命令。尤其注意现有 isChild 只匹配后代，根目录本身也要映射。CI 在内存里转换，CLI 必须持久化 B 的模型、模块构建路径、APK 和 Git 根，重启后也不能访问 A。

### 保存的是当前增量编译状态

普通 Kotlin 输出直接写入 kotlinClassPath，Java 成功后也会写回 javaClassPath。classpath 会随增量更新，无法从保存时的文件倒推出某次全量构建的原始字节。copy 和 save 使用相同语义。无需预先为每次全量留存旧产物，也不把已迭代的 classpath 配给一份清空的部署历史。

- **已成功部署。** 按现有磁盘恢复契约一起保存当前 APK、classpath、已提交的增量产物和对应内容记录。CompileContextDb.getDeployedData 会恢复 DEX、资源、资产和 native 文件，ArscCompiler 还会用已部署资源表。它们是后续编译和安装重放所需的本地产物。设备上是否已应用它们是另一件事，恢复时必须重查。APK 经增量改写不必一律拒绝，只有无法与历史及剩余增量配对时才拒绝。
- **只编译未部署。** classpath 可能已经更新，但 DeployHistoryDb 的下一轮 CRC 尚未提交。恢复时优先复用现有 Git 刷新。仅在快照边界利用已有的 compiled/undeployed 状态补齐 Git 无法推断的待补编路径，不能额外维护全局编译历史或改变正常部署的提交时机。不能因源码与 Git 或旧 CRC 相同就过滤这批路径。例如编译 v2 后又改回已部署的 v1，classpath 仍可能为 v2。未编译编辑也应重新发现。不可只读磁盘历史推断没有未部署文件，copy 时源 Host 有内存状态须在其事务内取得，跨进程无法取得时从可信记录重建或明确拒绝。
- **一致性。** 正在写入、失败或取消留下的部分产物不能冒充有效快照。已知部分输出只有在能完整识别且可补编时才保留，否则拒绝保存或导入，保留旧快照。解决源目录与目标目录差异时还要检查删除和重命名的旧端，无法清除的残留类或资源使候选不兼容。跨 worktree 若 A 增量中新添了 B 没有的类，同样不能把它漏进 B。
- **差异算法。** 记录历史中的全量提交 C1 供 Git 枚举候选，保存时 HEAD C5 用于展示和排序。候选取全量提交到当前 HEAD 的变更、历史已记录路径、当前暂存与工作区差异、未跟踪和参与构建的忽略文件以及强制补编路径的并集。逐路径优先与快照中对应产物的内容记录比较，未被增量覆盖的输入才沿用原 Git 内容。不能以保存时的源码为所有产物背书。C1 到 C5 的 Player.kt 已成功增量部署且内容不变，恢复时不重编它。若 C5 另有未编译的 Ui.kt，或之后 C8 改了 Player.kt，只补编实际待处理项及受影响文件。保留原历史，不在目标调用 resetHistoryAfterFullCompiled。

**提交与恢复。** 直接从 A 复制到 B 同盘独立临时目录，支持时用 CoW，否则普通独立复制。只写一次大文件，校验与普通复制合并，不做第二次全量遍历。拒绝可写硬链接和指向 A 的链接。校验通过后在 B 锁内提交，完成标记最后生效，使用现有 Host 恢复入口强制重载模型、编译器、APK、文件监听与变化集合。若 B 已由 status 初始化，也必须立即可用。用导入标记处理进程中断，失败清除本次创建的文件和内存状态、恢复原模型，不动源码或原配置。复制成功后删除 A 的缓存也不影响 B。后续原有 Run 预检继续生效。

### 同目录保存与恢复的额外约束

共用上述按白名单导出、路径修正、校验与导入。copy 是工程到工程，save 是工程到快照，restore 是快照到工程。仅 save 需要持久化额外的产物副本。正常增量命中时不复制大文件，list 只读元数据。即使工程路径没变，模块 build 也可能已被新分支的 Gradle clean 清空，因此保存前必须收齐所需的真实构建产物，禁止仅记绝对路径。保存的模型使用逻辑根，恢复时绑定回当前工程，不信任快照中的任意绝对路径。

- 快照放在 `<globalRoot>/cache-snapshots/<projectKey>/<slotKey>/<generation>/`，独立于源码和 build 目录，保留必要的只读元数据和可独立恢复的产物。项目键含规范化仓库 common dir 与工程真实根，默认槽按分支、模块、变体和 BuildTarget 区分，命名槽按工程内唯一名称区分。配置身份用于验证兼容性，不能因每次改配置产生新槽。名称经散列后作为路径组件，避免分支中的斜杠、大小写冲突和越界。只允许当前用户访问，禁止明文保存凭据。切换项目配置时不暗中替换用户选择，不匹配则列出原因。
- 使用当前工程写事务协调 save、restore，drop 与恢复通过快照使用标记互斥，复制和校验不持全局锁。先写临时代次，验证完整后原子切换指针，失败保留上一份。restore 在目标同盘暂存新代，记录原活动代和导入进度，切换前复查 HEAD、工作区及设置失效标记，遇到并发切换则放弃。重载时清除旧编译器、待编译及已部署增量、设备和内存缓存，重新发现当前输入，保留源码、配置、锁和 owner。已打开的 IDEA 或 daemon 必须立刻可用。重载失败或进程中断时恢复原代并在启动时处理未完成事务。任何阶段不得原地覆盖旧基线后才尝试验证。
- 即使使用 CoW，保存和恢复依然各有一次文件树操作。普通复制按两次独立复制估算，恢复期间旧活动代、快照和新活动代可能同时占空间。检查可用空间，失败不得删除用户已有快照腾空间。快照容量与临时磁盘空间分开检查，见第 4 节。首版提供 CLI 和 Skill，不新增 IDE 按钮，不接管 Git 操作。

## 4. 手动删除与容量限制（默认值可配置）

首版不加定时清理、按天过期或新的配置页面。普通 Run、list、自动恢复和 copy 不增加快照数量，也不触发淘汰。通过已有全局设置 `maxCacheSnapshotsPerProject` 和 `maxCacheSnapshotSizeGiB` 调整两项额度，均要求正整数，支持 settings get/set/reset。调低额度不立即删除已有文件，下次 save 按新额度评估。不得触发基线清理或强制重装。

- **同一位置只保留一份。** 同一分支和构建目标反复 save，成功后替换该槽的上一份。同名 save 也明确替换该名称，不生成无限历史。新内容发布后获得新 ID。仅当产物和历史代次、待补编集合及输入记录均可证明未变时才直接复用原 ID，不能只比较 HEAD。
- **两道上限。** 默认每工程最多 3 份，所有工程合计最多 10 GiB。前者覆盖主线、开发分支和临时修复，后者限制不同工程及已删除 worktree 留下的快照。两项均含命名快照，按独立恢复所需文件的逻辑字节数计算，即使 CoW 暂时共享磁盘块也计入。额度仅覆盖快照，不承诺限制活动缓存、临时文件或整个磁盘的物理占用。
- **有限淘汰。** 显式 save 按替换后的总量计算，扣除被替换的旧代。超限时只在本工程未命名、未使用中的其他快照中，按最近一次保存或成功恢复时间从早到晚淘汰，直到同时满足两个上限。查询、预检未命中和失败恢复不更新时间。命名保护只防自动淘汰，仍允许同名替换和按 ID 删除。新快照本身过大，或可淘汰项不足时，整次保存失败，列出所差容量或数量和可手动清理的 ID，保留所有旧快照。不得自动删除其他工程的快照。
- **手动删除。** 先 `jugg cache list`，再 `jugg cache drop <id>`。ID 全局唯一，精确对应已列出的那一代。通过 `list --all` 取得的 ID 也可从当前工程删除，无需重新打开原工程。只从受管清单解析 ID，不接收任意路径、前缀、分支通配或批量删除。过期 ID 返回未找到，正在保存或恢复的记录返回忙。删除后不影响已恢复的活动缓存，下一次预检不能再命中该 ID。
- **提交与清理。** 写前预估大小和剩余磁盘空间，保存到临时目录。全局短锁内按实际大小复核额度、代次和使用状态，一次发布新索引及移除清单。复制、校验和删除大文件都在锁外，发布前绝不预删旧数据。失败、中断或并发冲突保留已发布状态。发布后回收旧代，残留临时目录和未删完的旧代列为待清理，后续写入前重试回收，仍无法清理时计入占用并报告，防止垃圾无限累积。save 结果列出替换和淘汰的 ID 以及剩余额度。

例如已保存 main、feature 和命名的 release，再成功恢复一次 main。此时保存 hotfix 且容量足够，淘汰 feature。若三份都已命名，第四份会被拒绝，用户可以更新已有名称或明确删除一份。

## 5. 评审范围

下表使用 M = `main/src/main/java/com/sickworm/intellij/jugg/`，I = `idea/src/main/java/com/sickworm/intellij/jugg/`，C = `cmd_line/src/main/java/com/sickworm/intellij/jugg/cmdline/`，D = `docs/skills/jugg-android-dev-loop/`。

| 所有者 | 文件与职责 |
| --- | --- |
| Python CLI | D/scripts/jugg.py 注册和路由，D/scripts/py/help_registry.py 提供帮助，新增 D/scripts/py/cmd/cmd_cache.py 解析五个操作及参数，复用 raw_call 和 JSON 输出，D/scripts/py/cmd/cmd_version.py 更新 CLI_VERSION。 |
| Agent | D/SKILL.md 在选择首次构建前引导检查，更新版本、日期和能力数。D/references/flow_compile_deploy.md 集中写上述决策，D/references/flow_with_auto_run.md 引用同一段。D/references/cli_manual.md 和 D/references/error_patterns.md 记录调用、结果与恢复。 |
| MCP | 新增 M/ai/mcp/actions/CacheMcpToolAction.kt 定义输入、输出及错误处理，M/ai/mcp/actions/McpToolActionRegistry.kt 注册项目工具，M/ai/mcp/IMcpRuntime.kt 提供目标恢复入口，C/standalone/StandaloneProjectRegistry.kt 放行。 |
| 复制与恢复 | 新增 M/project/runtime/CompileCacheCopier.kt 执行检查、复制、重建和回滚。M/deploy/DeployHistoryDb.kt 与 M/deploy/DeployHistoryManager.kt 导出当前历史和内容记录，M/deploy/CompileContextDb.kt 重建已提交的增量产物及 APK 映射。M/deploy/DeployFileManager.kt 和 M/deploy/DeployFileStateTracker.kt 重建待补编集合并阻止错误过滤。 |
| 容量设置 | M/ide/bean/JuggSettings.kt 定义全局默认值，M/ide/bean/JuggSettingDefinition.kt 注册和验证两项正整数，复用现有 settings CLI 和编辑器。 |
| 自动恢复 | M/compiler/JuggCompilerHelper.kt 在首次预检中区分降级原因、选择候选并仅重试一次，沿用原有确认、取消与禁降级规则。 |
| 快照管理 | 新增 M/project/runtime/CompileCacheSnapshotStore.kt 管理命名、元数据筛选、额度、淘汰、发布与按 ID 删除。M/project/runtime/JuggPathManager.kt 提供存储路径，M/project/runtime/CompileCacheCopier.kt 复用导入和回滚，两个 Host 在原有启动恢复前检查未完成事务。 |
| CI 复用 | 把 C/incremental/CmdLineContextManager.kt 的路径转换抽到新增 M/project/info/ProjectInfoRelocator.kt。C/CiProjectInfo.kt 与 M/project/info/ProjectModelSource.kt 复用 included build 解析，保留 CI 合并策略。 |
| Host | I/ai/mcp/IdeaMcpRuntime.kt 与 I/JuggManager.kt、C/standalone/StandaloneProjectRuntime.kt 与 C/standalone/StandaloneProjectServices.kt 接入项目写事务和提交后的磁盘恢复。 |
| 回归验证 | D/tests/test_cmd.py 覆盖操作参数和返回码。新增 `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheSnapshotStoreTest.kt` 验证命名、隔离与发布。新增 `main/src/test/java/com/sickworm/intellij/jugg/project/runtime/CompileCacheCopierTest.kt` 验证复制和重启。复用 `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/CiProjectInfoTest.kt` 和 `cmd_line/src/test/java/com/sickworm/intellij/jugg/cmdline/incremental/CmdLineIncrementalContractTest.kt` 保证 CI 路径不退化。扩展 `tools/e2e/suites/tier1_no_device/test_compile_and_cli.py`、`tools/e2e/suites/tier2_device_core/test_git_recovery_flow.py`。 |
| 实施时同步 | `docs/ai/02_compile_core.md`、`docs/ai/03_deploy_complete.md`、`docs/ai/08_cli_tools_list.md`、`docs/ai/08_mcp_tools_list.md`、`docs/ai/08_mcp_design.md`、`docs/ai/04_engineering_project.md`、`docs/ai/05_utilities.md`、`docs/ai/98_code_map.md`、`docs/ai/99_index.md`，以及 `docs/wiki/guide/cli.md`、`docs/wiki/zh/guide/cli.md`、`docs/wiki/concepts/gradle-fallback-baseline.md`、`docs/wiki/zh/concepts/gradle-fallback-baseline.md`。 |

## 6. 验收

- 先复现无缓存 B 首次 compile 触发 Gradle，记录实际执行模式。L1 验证路径根相等、相似前缀、不同工程目录名、included builds、非标准 buildDir、APK 相对路径、越界和缺失输入。确认目标落盘后无对 A 的工程路径依赖。
- L1 验证默认和命名槽替换、同 HEAD 不同内容、额度默认值、编辑、重置和调低不主动删除、按使用时间淘汰、命名保护、过期 ID、单份过大、跨工程总量、孤立工程删除。L2 验证并发保存不能穿透额度，使用中拒删，失败不淘汰，发布后清理失败可恢复。
- L2 验证 C1 全量后到 C5 已成功部署的输入不重复编译，未编译和已编译未部署的输入仍能补编，包括 v1 → v2 → v1。检查 split、资源表和增量 DEX 的内容，覆盖源独有新增类和删除路径。针对自动恢复验证命中只导入一次，未命中或重载失败保留原决策，禁止降级时仍允许恢复但绝不运行 Gradle，Force Gradle、status 和普通增量命中不触发恢复。
- L2 验证源有过增量部署、APK 被改写、脏全量、暂存修改、同进程和跨进程争锁、反向复制、失败回滚、目标已有配置、目标 Host 已初始化及重启。源历史与文件不被改写。不能只断言文件存在。
- L3 在临时仓库让 A、B、C 都没有基线。执行技能流程，断言只有 A 一次 Gradle 全量，B、C 各一次显式复制，随后 B、C 修改不同 Kotlin 文件并各自增量，A 不安装应用。B 使用后移除临时 A 缓存，再重启 B 增量。分别覆盖已有有效 A、A 只有设备问题、B 独有构建脚本变化、禁止 Gradle、目标已有基线和两个 Host。设备验证以 B 实际内容为准。
- 同目录 L3 先验证原有分支切回且没有新构建时不额外复制。再验证 A 保存 → B 全量覆盖并部署 → A 切回后直接 Run 自动恢复 → 修改源码后增量 → 进程重启 → 再次增量。校验 A 内容、B 补丁不残留、实际无 Gradle 全量。补充两个分支都保存、同名更新失败、分支名含斜杠、detached HEAD、同名分支重建、rebase、目标变体切换、磁盘不足、损坏快照、drop 后活动缓存独立可用。
- 性能分别记录仅准备 A 的开销、单次 A 到 B 复制、目标重载、首次增量编译和部署。确认普通工程不新增大文件副本，成功复制不启动 Gradle 模型读取。此前本机 JOOX 样本中 APFS 克隆 classpath 中位约 2.26 秒，普通逐文件复制约 22.25 秒，历史三次模型 dry-run 中位约 52.73 秒。这些是分项参考，不能作为新命令端到端承诺。

首版采用一个 cache 命令组。copy 只填补缺失基线，用户可主动 restore，运行时仅在可避免降级时自动替换当前活动基线。优先打通跨目录复制和保存恢复共用的导入路径。按已确认范围实施，由 Neon 实现、Sol 独立评审，清除 P0/P1 后由主 Agent 验收。

## 7. 2026-12-17 验收记录

Neon 实现后，Sol 两轮评审提出的 P1 已逐项修复。第二轮剩余的中断事务接管和分离式 Gradle 属性检查均先复现再修复。对热 Standalone 进程模拟移走原编译上下文后中断，下一次禁降级编译恢复了原目录并编入修改后的 Java 字节码。IDEA 在同一写锁边界接入恢复，已验证定向测试，尚未实测两台宿主进程相互接管。

- 真实 linked worktree 验证了 A 建立全量基线，B、C 分别复制和增量编译，移除 A 的 build 目录并重启后 B 仍可用。另测已暂存源码、禁止降级的恢复命中和未命中、命名快照超限保留、空编译后保存，以及 v1 → 仅编译 v2 → 源码还原 v1 后复制与恢复，检查了实际 class 内容。
- 设备 RF8M82H39HD 上，A 保存后 B 全量覆盖并部署，切回 A 后直接增量部署。日志确认自动恢复，设备探针验证 Java 来自 A、Kotlin 为当次修改，未残留 B 内容。
- macOS 本机 demo 单次样本为 524 个文件、逻辑大小 14.5 MiB。准备 A 全量编译的 CLI 墙钟耗时 46.4 秒，复制至 B 的服务端耗时 3.22 秒（含校验、重定位、重载），B 首次增量编译 CLI 耗时 0.6 秒。保存快照耗时 0.75 至 0.81 秒，显式恢复耗时 1.97 秒，删除耗时 0.09 至 0.39 秒，后三项均取服务端计时。移除 A 的 build 后重启、自动恢复并编译合计 10.9 秒。期间并行运行了独立设备用例。这些是操作耗时，未分离磁盘 I/O、宿主重载或设备部署耗时，不能外推至大型工程或 Windows。
- 待部署输入只依赖 Git 和已部署 CRC 会漏掉源码已还原的文件。保留当前宿主已编译路径，未编译的普通修改仍通过 Git 刷新。一旦宿主重启或切换，无法确认完整输入时拒绝导出。正常编译不自动保存快照。
- 后续评审收敛了 MCP/CLI 协议面：移除 `compile`/`deploy` 的 `noGradleFallback`（`--no-gradle-fallback`）参数及透传逻辑，保持公开协议仅新增 `cache` 工具；Skill 在用户禁止 Gradle 降级时继续通过 `status.needFallback` 判断，并在需要时显式尝试 `jugg cache restore`。
- E2E 专项扩展与实测修复：新增 Tier 1 [test_cache_reuse.py](../../tools/e2e/suites/tier1_no_device/test_cache_reuse.py)（6 项：干净/脏主干切 worktree 字节码校验、同目录自动恢复与热事务接管、脏主干往返切分支区分可增量 vs 需降级、命名快照/detached HEAD/配额淘汰、拒绝边界）、Tier 2 [test_cache_reuse_device.py](../../tools/e2e/suites/tier2_device_core/test_cache_reuse_device.py)（2 项：A 仅编译不装机复制到 B 首次真机部署、双 worktree 交替部署同一真机，加既有 T2-01 共 3 项真机用例）及 IDE E2E [test_ide_cache_recovery.py](../../tools/e2e/ide/test_ide_cache_recovery.py)（1 项：隔离 Android Studio Rabbit 2 + 真机自动恢复）。实测中发现并修复两处缺陷：（1）`CliRunConfigurationGenerator.generateForModule()` 按 `module.projectRootDir` 推导 `outputApkName` 导致缓存复制后的 worktree 首次降级 Gradle 时误拼接 `build/jugg/classpath/root/` 找不到 APK；（2）`CompileCacheCopier.resolveSourceForcedRecompilePaths()` 误扫描磁盘残留 `stagingDir` 导致增量部署成功后无法再执行 `cache copy`/`cache save`。上述 10 项 E2E（6 Tier 1 + 3 Tier 2 + 1 IDE）与新增 L1 回归均全部实测通过。
- 多 variant / 编译命令切换复用支持（Issue #74）：默认快照槽位纳入 `compileCommand` 并增加 `quickStateKey` 轻量去重跳过；无参 `restore` 优先匹配当前选中运行配置；`JuggCompilerHelper` 在 IDE 非 RPC 模式的 `Compile command changed` 路径接入切换前备份（支持 `cacheBackupOnCompileCommandChange` 三态 `ask`/`auto`/`never`，CLI/MCP 永不隐式备份，`BuildTarget` 切换不触发），确认弹窗展示新旧命令及配额替换提示，备份/恢复过程通过 `Task.Modal` 显示 IDE 浮窗进度条并支持取消，且切出备份绝不淘汰即将恢复的目标快照；同步修复 `JuggProjectInfoMerger` 在多 variant 切换时跨 flavor 目录串味，并在 Control Panel Settings 暴露三项缓存快照配置。
- 多 variant / 编译命令切换 E2E 实测验证（Issue #74）：补齐 Standalone Tier 1（`T1-07` 同分支不同参数槽位隔离 + 无参 `restore` 精准命中 + CLI 禁隐式备份、`T1-08` `freeDebug`/`proDebug` 无设备往返自动恢复）、Tier 2（`T2-04` 同 `applicationId` 多 flavor 真机往返复用基线）、IDE E2E（`IDE-02` Control Panel 设置 + `auto` 乒乓切换 + 浮窗进度 + 快速去重跳过 + 双模型防串味、`IDE-03` `ask` 弹窗取消/配额 2/2 替换提示/目标快照防淘汰/记住选择写回 `auto`），并为 `IdeE2eServer` 增加仅在 E2E 端口启用时生效的异步一次弹窗队列。E2E 设计与实跑中同步修正了两处细节：（1）`JuggCompileUiHandler.confirmBackupOnCompileCommandChange` 改用 `CommonConfirmDialog.doNotAskAction` 以便“继续但不备份 + 记住选择”在 `NEGATIVE` 分支也能持久化 `never`；（2）`CompileCacheCopier.computeQuickStateKey` 排除每次零改动启动都会自增的 `incDeployTimes`，确保恢复后零改动启动再切走仍能命中快速去重跳过。上述 5 项新增 E2E（2 Tier 1 + 1 Tier 2 真机 + 2 IDE 真机）全部实测通过。
