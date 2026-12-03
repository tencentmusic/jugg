# 修复同目录 KMP 源集的增量编译分组

## 问题
#84：AGP 9 的 Android KMP 库新增同工程 KMP 依赖后，依赖排序把 `commonMain` 排到了 `commonTest` 后面。两者共享 Gradle 模块根目录，增量编译按目录分组、取排序中的第一个配置，误使用测试源集的依赖。

## 修复
对项目模型中仍存在、并且存在同根 `commonMain` 的 KMP 源集保留源集名称作为分组键的一部分。编译顺序仍按依赖确定；普通模块和已失效的模块引用保留原有目录回退，Android instrumentation test 保留既有独立分组。此 PR 不修改 Gradle 项目信息读取。

## 验证
- 回归测试：同根 `commonMain`、`androidMain` 与 `commonTest`，改变依赖顺序后生产源集各自使用正确的配置。旧分组失败，修复后通过。
- `BaseCompilerTest` 和 `ModuleApkBelongsUtilsAndroidTestTest` 共 15 项通过。
- 在隔离的官方 3.6.10 运行环境，仅替换修复后的编译分组类。使用 #84 同一份 Demo，先完整构建，再只改 `CommonPlatformHelper.kt` 调用 `ToyRoute`。增量部署只涉及该文件，模拟器显示 `/PUBLIC-DEMO`。未跑全量 CI。
