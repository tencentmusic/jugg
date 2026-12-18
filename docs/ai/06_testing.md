# Testing and Verification Strategy (Authoritative Rules)

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

Sole knowledge-base authority for verification evidence, test-value gating, TDD, L0–L3 layers, behavior ownership, and existing-test maintenance. Historical `docs/task/YYYY-MM/` plans are context, not policy.

## 1. Risk-Evidence Decision Order

Every change needs evidence proportional to its risk; automated tests are one form of evidence, not mandatory for every change. Decide in strict order:

1. State the failure or regression risk and observable outcome to prove.
2. Apply the **test-value gate** (§2) before adding or keeping any test (overrides formal TDD, layer rules, file reuse, and coverage targets).
3. If a valuable assertion exists, locate its primary owner, obtain a failing test first (features/bug fixes), then implement and run targeted regression.
4. Otherwise preserve the failure reproduction, explain why automation is unsuitable, and verify at the real boundary (compile, artifact/bytecode inspection, logs, or IDE/device matrix). "No new test" never means "no verification."
5. Compare final output against both the original failure and an unaffected normal path.

JOOX Android follows its own no-unit-test rule; never override it with Jugg policy.

## 2. Evidence Boundaries and Test-Value Gate

| Evidence | Valid claim |
|---|---|
| Targeted automated test | Stable observable contract has a deterministic oracle. |
| Targeted compile / static analysis | API wiring, dependency direction, type compatibility. |
| Artifact / bytecode inspection | Generated script, plugin ZIP, APK/DEX, or binary ABI contains expected output. |
| Logs + stable reproduction | External IDE, device, process, or toolchain failure and trigger. |
| L3 Flow / real-device matrix | User-visible end-to-end Run -> compile -> deploy outcome. |

Compile never proves runtime; source-string checks never prove user behavior; logs may prove a branch without proving the user outcome.

- **Test-value gate (all required)**: Protects an independent, stable contract a real edit can break (behavior, protocol, serialization, naming, compatibility, recovery, concurrency, critical ordering); breaks fail a deterministic adjudicable assertion; has a clear non-duplicate owner; asserts observable outcome, not private structure.
- **Forbidden tests (do not add/keep by default)**:
  - Fields, defaults, or path constants (including carrier-only `DeployOptions*Test`).
  - Simple forwarding or mock call counts without a business outcome.
  - Coverage-only tests, private methods/constructors/delegates, ordinary log wording, reflective shape, or manual-inspection printouts.
  - Benchmarks without a baseline, threshold, or regression decision. (If "does not throw" is genuinely the contract, assert it explicitly.)
- **Architecture / source guards**: Allowed only when the contract itself is a module/public API boundary, forbidden dependency, or generated/mirror invariant. Separate into `*ArchitectureTest` / `*ContractTest`; prefer compile/dependency checks over source scans. Never use `readText().contains(...)` on private helpers as a TDD substitute.

## 3. L0–L3 Layers, Ownership, and Seam Ban

Select the layer **after** passing the value gate:

| Layer | Owner and scope |
|---|---|
| L0 | No valuable automation; use appropriate alternative evidence. |
| L1 | Deterministic rule, parser, serialization, generated artifact, DEX/APK transform, or narrow transport algorithm (`main/src/test` for IDE-independent logic). |
| L2 | Multi-class recovery, retry, compatibility, concurrent state, or IDE orchestration (`idea/src/test`; Mockito may isolate external boundaries while asserting a business result). |
| L3 | User-visible main Flow (Run -> compile -> deploy, Git recovery, instrumentation, runtime freshness): `tools/e2e/suites/` (Standalone CLI), `tools/e2e/ide/` (IDE-only), or a documented real-device matrix (`06_e2e_testing.md`). |

- **Single primary owner**: One owner protects each behavior; extend it for new states/branches instead of testing every forwarding class (factory/carrier/manager/action/HTTP). Create a new file only for independent behavior with no owner.
- **Existing-test maintenance**: Delete or merge tests lacking an adjudicable oracle, targeting unreachable paths, mirroring implementation, or duplicating another owner. Keep real offline retry, state wake-up, atomic replacement order, and module-boundary guards.
- **Strict seam ban**: Never add a test-only `provider`, `supplier`, `factory`, `override` lambda, function-type parameter, mutable closure, or default lambda to production code just to mock a dependency. Use business-meaningful interfaces and ordinary DI; never edit production code solely to enable a test.

### Workflow by Change Type

- **Feature / bug fix**: Obtain failure evidence first (failing test, stable repro, exception log, or external-API comparison). Confirm failing test at owner before editing production code when automation passes the gate; else verify at the real boundary.
- **Refactor / optimization**: Run existing owners first; add only uncovered stable contracts. Compile/deploy dispatch or recovery-order edits require L3 or an equivalent Flow regression (L1/L2 complement, never replace L3). Performance work requires baseline/threshold or L3 benchmark.
- **Docs only**: Run `git diff --check`, verify paths/symbols/index sync, and build docs when rendered output changes.

Report failure evidence, test-value judgment, owner/layer or alternative evidence, and final result via `AGENTS.md`'s execution checklist.

## 4. Demo Testcases and Primary Owners

- **Demo testcase layout**: `android_demo_project/app/src/main/java/com/sickworm/jugg/demo/testcase/<scenario>/` (one scenario/dir). `AssembleAndroidProjectOnce` supplies assembled demo artifacts to `DeployDataGeneratorTest` and `JuggCompilerTest`. After editing a testcase, delete `~/.jugg/test_flag/skip_assemble` (or assemble manually) and rerun owners so stale APKs do not mask regressions. If `~/.jugg` is unwritable, `JuggGlobalPathManager` uses a temp root.
- **Real D8/APK `ParsedDex` rule**: Deployment-effect L1 assertions must use real D8/APK `ParsedDex` shapes and compare affected source files—hand-built `MethodNode` graphs miss synthetic R8 details.
- **Speed flags**: Enable `~/.jugg/test_flag/enabled` + `skip_assemble` only to reuse a known-current demo artifact; `TestModeManager` reads the master flag once per JVM process (restart JVM after toggling).

| Behavior domain | Primary existing owner / layer |
|---|---|
| Run -> compile -> deploy, Git recovery, KMP/Hilt/splits | `tools/e2e/suites/tier2_device_core/` (`test_deploy_core_flow.py`, `test_git_recovery_flow.py`), `tier3_extended/`, `tools/e2e/ide/` (L3) |
| AndroidTest deploy & instrumentation | `tools/e2e/suites/tier2_device_core/test_instrument.py` (L3); `TestLauncherResultTest`, `LibraryTestApkBackfillHelperTest` (L2) |
| Class-effect propagation & affected sources | `DeployDataGeneratorTest` (L1) |
| Direct Overlay checkpoint & write order | `DirectOverlayStateCheckerTest`, `DirectOverlayWriterTest` (L1); `JuggDeployerHelperDeployFlowTest` w/ `VirtualDeployDevice` (L2) |
| Deploy recovery, retry, offline install | `JuggDeployerHelperRecoverTest`, `DeployRetryHandlerTest`, `JuggDeployerHelperDeployTest`, `JuggDeployerInstallTest` (L2) |
| Deploy-compat runtime-type boundary | `DeployCompatArchitectureTest` (static guard) |
| External AAR R namespace | `DependencyDiffResultTest`, `RDexForSubmoduleCompilerTest` (L1); `JuggCompilerTest` (L2). `NoSuchFieldError`: inspect `r_package_name`, host R, staged `R*.dex`. |
| Compose resources | `ComposeValueResourceConverterTest`, `ComposeResourceScannerTest`, `ComposeResourceGeneratorBridgeTest`, `FileChangesHandlerTest` (L1). |
| ROM framework classpath & KMP opt-in | `SourceCompileTest.romHiddenApi_shouldPrioritizeCompileOnlyFrameworkJarBeforeSdkAndroidJar` / `RomApiCompileTest`; `JuggCompilerTest.compileCommonSourceWithHiddenFromObjCRequiringOptIn` (keep fixture free of file-level opt-in). |

- **Compose device freshness matrix**: Gradle baseline -> key add (verify incremental accessor/compile) -> baseline read before value-only edit (confirm new runtime value, restart, target APK, no Gradle Compose task). Demo profiles: Kotlin 1.9 uses `src/commonMain/composeResources`; 2.1/2.3 use `composeResourcesExtended` + `src/androidMain/customComposeResources` (sync after switch & restore).

## 5. High-Risk Verification Pitfalls

- **ConstRef (`03_deploy_const_ref.md`)**: Owners `ConstRefEngineTest`, `ConstRefIntegrationTest`, `ConstRefCacheDatabaseTest`, `RepoSharedFingerprintStoreTest`. Whole-file delete differs from in-file removed-def query; verify affected-source output and post-deploy commit (cache hit alone != recompilation).
- **Gradle Init Script (`readProjectInfo.gradle.kts`) / Kotlin DSL 1.3–1.5**: Any change to `buildReadProjectInfoScript` inputs (`main/.../gradle/script/**`, embedded `project/data/**`, `DependencyDiffResult`, `buildReadProjectInfoScript.gradle`) requires independent **generated-script syntax** evidence—Gradle 7/9 success **cannot** prove Kotlin DSL 1.3/1.5 compatibility (`04_engineering_project.md`):
  - `ReadProjectInfoScriptContentTest` (L1/static, required by default, no Gradle): trailing commas, companion/inner-class limits, unavailable older APIs.
  - `ReadProjectInfoGradle5CompatTest` / `ReadProjectInfoGradle6CompatTest` (L2, compatible JDK): actual older script compilation.
  - `ReadProjectInfoGradle7CompatTest` / `ReadProjectInfoGradle9CompatTest` (L2): AGP behavior only, not older syntax proof.
- **JDK 17 vs JDK 21 D8 bundle build (`:jvmti_agent:buildInstrumentJar`)**: Bundled AGP 7.2.2 D8 can reject JDK 21 metadata. Compare JDK 17 vs 21 and read the D8 error: JDK 17 success diagnoses build-tool compatibility only, not device startup-agent correctness (verify relocated Dragonfly/private Kotlin artifacts and device runtime separately).
- **Evidence traps**: In-memory DB tests do not prove SQLite persistence; a source-string test freezing a helper is not failure evidence just because it predated the fix; manual logs/one-off runs are alternative evidence, not automated regression (record env & outcome).

## 6. Targeted Commands and Release Compliance

Never run unfiltered `:main:test` or `:idea:test`. Standard targeted commands:

```bash
./gradlew :main:test --tests 'com.sickworm.intellij.jugg.deploy.data.DeployDataGeneratorTest'
./gradlew :idea:test --tests 'com.sickworm.intellij.jugg.deploy.run.DeployRetryHandlerTest'
python3 tools/e2e/run_e2e.py --tier 2 --suite deploy_core_flow
./gradlew :idea:compileKotlin
```

- **`JUGG_TEST_SKIP_DEVICE=true`**: Skips `RequiresDeviceRule` tests before ADB/emulator probing in broader JVM runs. Never select a single real-device class via `--tests` in this mode (whole-class skip causes Gradle "No tests found"). Project/demo Gradle disables daemon (10s idle); fixtures pass `--no-daemon`.
- **Release third-party compliance**: Run `./gradlew :idea:verifyThirdPartyCompliance` against the built plugin ZIP (validates notices, licenses, source revision/checksums, non-Jugg JAR coverage across `jugg/lib/` and embedded `jugg/standalone/jugg-standalone-*.zip`, modification records, and SPDX SBOM **inside the distribution**). After editing `third_party/components.csv`, regenerate via `ruby tools/generate_third_party_compliance.rb` first.
- `:idea:compileKotlin` proves wiring only; `./gradlew :idea:buildPlugin` + artifact inspection proves packaging only.
