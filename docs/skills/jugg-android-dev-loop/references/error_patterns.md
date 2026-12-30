# Error Pattern Library

## Suspected Jugg Problem

If comparable Gradle builds succeed but Jugg fails, or evidence points to
a Jugg internal failure, offer a dedicated investigation. Explain that it
may take time and download source; start only with user agreement.
Ordinary failures or crashes alone do not trigger it. Reuse explicit
investigation requests or ASK AI prompts as existing authorization.
If selected, follow the investigation guide:
https://raw.githubusercontent.com/tencentmusic/jugg/main/.agents/skills/issue-handler/references/local-agent-investigation-guide.md

Auto-fix policy: known pattern + `scope=low` + `confidence ≥ 0.8` → apply. Otherwise: stop and ask user.

Schema: `id, stage(compile|deploy|runtime|observe), signature{includes,regex}, diagnosis, fix_strategy, fix_scope(low|med|high), confidence_hint(0-1), auto_apply(bool)`

## Global settings errors

`CONFIRMATION_REQUIRED`: display the returned IDE title/message/buttons and review the proposed change before retrying with `--confirm true`. Missing or false confirmation changes nothing. `INVALID_PARAMS`: use the exact key from `settings list` and correct the reported type/field path; booleans do not accept yes/1. A Runtime missing settings capability must be updated or explicitly replaced through `--runtime`; do not edit its JSON file as a fallback. Malformed/inaccessible settings storage returns an error and is preserved.

## Patterns

```yaml
- id: PROJECT_NOT_INITIALIZED
  stage: compile|deploy|runtime|observe
  signature: {includes: ["PROJECT_NOT_INITIALIZED"]}
  diagnosis: requested projectDir is not initialized in the current Jugg Runtime; read message Requested/Initialized projects or data.projects
  fix_strategy: open the target project in the IDE, or pass --project-dir of an initialized project
  fix_scope: low
  confidence_hint: 0.98
  auto_apply: false

- id: UI_HIERARCHY_INCOMPLETE
  stage: observe
  signature: {includes: ["UI_HIERARCHY_INCOMPLETE", "incomplete hierarchy"]}
  diagnosis: part of the UI hierarchy could not be extracted; missing nodes do not prove that the element is absent
  fix_strategy: preserve available artifacts and warnings; after a plugin upgrade, use a full Jugg Gradle build and install to update the app runtime; otherwise inspect the reported Compose tooling error
  fix_scope: low
  confidence_hint: 0.95
  auto_apply: false

- id: NO_DEVICE
  stage: deploy
  signature: {includes: ["NO_DEVICE", "no device"]}
  diagnosis: no online target device
  fix_strategy: ask_user_prepare_device_or_use_compile_only
  fix_scope: low
  confidence_hint: 0.99
  auto_apply: false

- id: gradle_unresolved_symbol
  stage: compile
  signature: {includes: ["cannot find symbol", "unresolved reference"]}
  diagnosis: source-level compile error
  fix_strategy: patch_source_import_or_symbol
  fix_scope: low
  confidence_hint: 0.90
  auto_apply: true

- id: manifest_merge_failed
  stage: compile
  signature: {includes: ["Manifest merger failed"]}
  diagnosis: manifest conflict
  fix_strategy: apply_manifest_merge_rule
  fix_scope: medium
  confidence_hint: 0.82
  auto_apply: false

- id: aapt_resource_not_found
  stage: compile
  signature: {includes: ["AAPT", "resource", "not found"]}
  diagnosis: missing or renamed resource
  fix_strategy: verify_resource_reference_chain
  fix_scope: low
  confidence_hint: 0.88
  auto_apply: true

- id: cross_process_resource_not_found
  stage: runtime
  signature: {includes: ["Bad notification", "Couldn't create icon StatusBarIcon"], regex: 'Resources\$NotFoundException.*0x[0-9a-fA-F]+'}
  diagnosis: possible resource ID absent from installed base/split APKs after resource-overlay deployment; confirm the referenced ID and changed resource before attributing the failure
  fix_strategy: confirm_overlay_only_resource_then_use_jugg_gradle_build_and_verify_system_rendering
  fix_scope: low
  confidence_hint: 0.75
  auto_apply: false

- id: runtime_fatal_exception
  stage: runtime
  signature: {includes: ["FATAL EXCEPTION"]}
  diagnosis: app crash after launch or interaction
  fix_strategy: extract_top_stack_and_patch
  fix_scope: medium
  confidence_hint: 0.80
  auto_apply: false

- id: incremental_annotation_not_effective
  stage: runtime
  signature: {includes: ["annotation", "not effective", "inject null", "ViewModel not found", "table missing"], regex: "@Inject.*null|@HiltViewModel.*not found|@Entity.*table|@Dao.*not found|@GlideModule"}
  diagnosis: unsupported annotation processor skipped in incremental compile (Dagger/Hilt/Room/Glide)
  fix_strategy: use_jugg_gradle_build_to_regenerate
  fix_scope: low
  confidence_hint: 0.92
  auto_apply: true

- id: incremental_transform_not_effective
  stage: runtime
  signature: {includes: ["instrumentation", "transform", "bytecode", "hook not triggered", "init not called"], regex: "ASM|Transform|bytecode.*inject|aspect.*not.*trigger"}
  diagnosis: incremental chain does not reapply general Gradle Transform instrumentation to affected recompiled classes
  fix_strategy: use_jugg_gradle_build_to_run_transforms
  fix_scope: low
  confidence_hint: 0.90
  auto_apply: true

- id: obfuscated_incremental_linkage_error
  stage: runtime
  signature: {includes: ["NoClassDefFoundError", "NoSuchMethodError", "IllegalAccessError", "AbstractMethodError"]}
  diagnosis: on minified/release incremental deploy, linkage or reflection failures may reflect DEX remapping, R8 removal, or _jugg_fix bridge boundaries rather than a source error; see special_build_environments.md
  fix_strategy: confirm_minified_variant_then_use_jugg_gradle_build
  fix_scope: low
  confidence_hint: 0.80
  auto_apply: false

- id: install_signature_mismatch
  stage: deploy
  signature: {includes: ["INSTALL_FAILED_UPDATE_INCOMPATIBLE"]}
  diagnosis: APK signing certificate differs from the installed package (including system-app baseline); not a compile failure
  fix_strategy: align_signing_config_or_reinstall_cleanly
  fix_scope: low
  confidence_hint: 0.95
  auto_apply: false

- id: custom_install_or_sign_script_failed
  stage: deploy
  signature: {includes: ["custom install script", "custom sign script", "CustomApkInstallScriptRunner", "CustomApkSignScriptRunner"]}
  diagnosis: configured project install or APK sign script failed; Jugg does not fall back to default installer, local keystore, or Gradle
  fix_strategy: fix_script_or_signing_environment_without_gradle_fallback
  fix_scope: medium
  confidence_hint: 0.92
  auto_apply: false

- id: flutter_debug_stale_dart_code
  stage: runtime
  signature: {includes: ["app_flutter", "res_timestamp", "flutter_assets"]}
  diagnosis: Flutter Debug overlay may coexist with previously extracted app_flutter assets if timestamp invalidation or process restart did not complete
  fix_strategy: inspect_deploy_restart_and_timestamp_invalidation_before_blaming_compile
  fix_scope: low
  confidence_hint: 0.78
  auto_apply: false

- id: NO_DEPLOY_BASELINE
  stage: observe
  signature: {includes: ["NO_DEPLOY_BASELINE", "No deploy baseline found"]}
  diagnosis: wait-logs has no recorded deploy or restart timestamp baseline for this project and device
  fix_strategy: run_deploy_or_restart_then_retry_wait_logs
  fix_scope: low
  confidence_hint: 0.98
  auto_apply: true

- id: export_apk_no_baseline
  stage: compile
  signature: {includes: ["NO_DEPLOY_BASELINE"], regex: "noBaseline|baseApkMissing|completed full Gradle build baseline"}
  diagnosis: export-apk has no completed full Gradle build baseline or baseline APK file on disk
  fix_strategy: run_gradle_build_then_retry_export_apk
  fix_scope: low
  confidence_hint: 0.98
  auto_apply: false

- id: export_apk_uncompiled_files
  stage: compile
  signature: {includes: ["uncompiledFiles", "Not all files are compiled"]}
  diagnosis: export-apk only writes already-compiled incremental outputs and refuses to export while uncompiled changes remain
  fix_strategy: run_jugg_compile_first_then_retry_export_apk
  fix_scope: low
  confidence_hint: 0.98
  auto_apply: true

- id: cache_source_or_target_busy
  stage: compile
  signature: {includes: ["sourceBusy", "targetBusy", "snapshotBusy"]}
  diagnosis: source checkout, target checkout, or snapshot is actively compiling or locked by another Jugg operation
  fix_strategy: wait_for_active_operation_to_finish_then_recheck_status_before_retrying
  fix_scope: low
  confidence_hint: 0.95
  auto_apply: false

- id: cache_target_conflict_or_incompatible
  stage: compile
  signature: {includes: ["targetConflict", "incompatible", "sourceInvalid", "sourceMissing"]}
  diagnosis: target has partial/damaged Jugg state or source cache is incompatible (missing commit, deleted/renamed inputs, missing dependencies, or invalidated by global settings)
  fix_strategy: do_not_delete_target_cache_blindly; fall_back_to_target_normal_compile_or_rebuild_source_baseline
  fix_scope: low
  confidence_hint: 0.93
  auto_apply: false

- id: cache_quota_exceeded
  stage: compile
  signature: {includes: ["quotaExceeded", "insufficientDiskSpace"]}
  diagnosis: snapshot save exceeds maxCacheSnapshotsPerProject, maxCacheSnapshotSizeGiB, or free disk space; existing snapshots were preserved
  fix_strategy: report_deficit_and_droppable_ids_to_user; do_not_auto_drop_without_authorization
  fix_scope: low
  confidence_hint: 0.98
  auto_apply: false

- id: cache_snapshot_not_found
  stage: compile
  signature: {includes: ["snapshotNotFound"]}
  diagnosis: no matching compilation cache snapshot exists for the current branch/detached HEAD, requested --name, or --id within the current checkout and trusted sibling worktrees
  fix_strategy: inspect_jugg_cache_list_and_pass_explicit_name_or_id_or_run_cache_copy
  fix_scope: low
  confidence_hint: 0.96
  auto_apply: false

```
