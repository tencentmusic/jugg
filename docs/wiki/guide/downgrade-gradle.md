---
title: Fall back to Gradle compilation
description: Learn when to make Jugg use Gradle compilation after a no-change run, through the fallback button, from the dependency-change dialog, or from the too-many-changes dialog.
status: active
tags:
  - guide
  - gradle
  - fallback
---

# Fall back to Gradle compilation

Jugg tries incremental compilation first by default. When the current changes need verification through the complete Gradle pipeline, or when you want to refresh the full-build baseline, you can make the current run use Gradle compilation. It is slower, but the result is closer to a native Android Studio Run.

## Run when no files have changed

When you click Jugg Run again without any newly saved changes, Jugg may ask whether to continue with Gradle compilation.

| Choice | Result |
|---|---|
| Yes | Use Gradle compilation for this run, then install and launch the app |
| No | Cancel this run |
| Just clean reinstall APK | Clear app data and reinstall the APK |
| Export incremental APK | Export the incremental APK that has already been compiled |

This usually means either that you intentionally want to refresh the baseline or that you clicked Run by mistake. Select No if it was accidental.

## Use the fallback button

When you know you need a full Gradle build, click `(Jugg) Fallback to Gradle compile` in the IDE. From a terminal or an agent, run:

```bash
jugg gradle-build
```

Use an explicit fallback when:

- You just switched branches or pulled many changes (if you saved a cache snapshot for the target branch or sibling worktree, normal Jugg Run can restore it automatically; see [Branch and worktree cache snapshots](./cache-snapshots.md)).
- You changed the Gradle plugin, dependencies, source sets, or Manifest placeholders.
- You suspect the incremental result is incorrect and need a Gradle comparison.
- You deleted a class, resource, or Manifest node and need to confirm that the old content is gone.

After Gradle succeeds, Jugg reloads the APK, classpath, mapping, and resource baseline. Subsequent small changes can still use Jugg Run.

In the fallback confirmation for no file changes and the manual fallback confirmation, you can select `Clean Gradle cache on fallback`. This run executes Gradle `clean` before the original build tasks, disables the Gradle build cache, and forces tasks to execute again. The selection applies only to this run and does not change the saved run configuration.

The project’s `clean` task determines what is removed. Generator caches outside that scope require the cleanup provided by the project. Rebuild time depends on the intermediate outputs each tool can reuse.

## Cancel an ongoing Gradle build

If the confirmation dialog is still open, select `No` or close the dialog to cancel the current run.

If Gradle has already started, click Stop in the Run tool window. Stopping affects only the current build. The next Jugg Run evaluates incremental compilation again. An incomplete Gradle result is not used as the new full-build baseline, so Jugg runs Gradle again later when a complete baseline is required.

## The build-file change dialog

After you modify `build.gradle`, `settings.gradle`, or dependency declarations, Jugg may display a dependency-change dialog. If the same run also contains too many source changes, Jugg first asks whether to continue the large incremental compilation. The build-file changes appear only after you select `Continue incremental compile`.

| Choice | When to choose it |
|---|---|
| Fallback to Gradle | You are unsure how the dependency change affects the build, or you changed a plugin, variant, or source set |
| Find out changed Libraries | You changed only a library version and want Jugg to try incremental compilation for the changed library |
| Ignore build changes | You know the build-file change is unrelated to the current APK |
| Close the dialog | Cancel this run |

When in doubt, choose Fallback to Gradle. Spending more time here is usually easier than continuing with an inaccurate baseline.

## The too-many-changes dialog

When one change covers too many source files or modules, or when the current change requires compiling too many additional affected files, Jugg may show a confirmation dialog. Incremental compilation of that set is usually slower than a full Gradle build, so Gradle remains the default.

| Choice | Result |
|---|---|
| Fallback to Gradle | Use a full build for this run. The button is available immediately |
| Continue incremental compile | Keep incremental compilation for this run only. The button waits for a 2-second countdown |
| Close the dialog | Cancel this run |

MCP, CLI, and status queries do not show this dialog and fall back to Gradle directly.

## Related pages

- [Run an app](./run.md)
- [Branch and worktree cache snapshots](./cache-snapshots.md)
- [Export an incremental APK](./export-incremental-apk.md)
- [Clear app data](./clean-data.md)
- [Gradle fallback and baseline rebuilding](../concepts/gradle-fallback-baseline.md)
- [Gradle fallback](../capabilities/compile/gradle-fallback.md)
- [Compilation failed](../troubleshooting/compile-failed.md)
- [Changes did not take effect](../troubleshooting/changes-not-applied.md)
