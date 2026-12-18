# Building AAPT2 inclink Host Binaries

> Last verified: 2026-12-19
> Consistency rule: If documentation conflicts with code, code takes precedence.

## 1. Scope & Entry Points

Owns standalone macOS, Linux, and Windows builds, pinned Android 14 deps, compatibility gates, smoke tests, and LLDB debugging under `aapt2-inclink/` (paths relative to it). Native algorithm: `02_compile_aapt2_inclink.md`.

Entry points:
- `CMakeLists.txt`, `scripts/dependencies.json`, `scripts/host_compatibility.json`
- `scripts/build_macos.py`, `scripts/build_host.py`, `scripts/check_release_candidate.py`, `scripts/check_host_candidate.py`, `scripts/smoke.py`, `scripts/test_retained_resources.py`

## 2. Dependency, Build, and Compatibility Constraints

- **android-14.0.0_r75 ABI lock**: required because `BinaryResourceParser`/`TableFlattener` use `ResTable_entry.full` (absent in Android 11; import history never sets ABI). `dependencies.json` pins full commits from GitHub Release archives, protobuf 3.20.3 compiler+runtime (`.proto` generated into build dir only, import prefixes rewritten in copies), and compression libs.
- Zero external fallback & Gitiles dual-hash: no `/Volumes/android`, AOSP `out/soong`, Homebrew, or system-lib fallback exists. Because Gitiles tar metadata varies per request, `dependencies.json` locks archive SHA-256 + canonical content SHA-256 (changed archive bytes pass only if content hash matches). Archives unpack to `build/deps14/` with `.inclink-ready`.
- `CMakeLists.txt` & C++ compat: `IncLink.cpp` `#include`s `Link.cpp` (never compile both separately). Android 14 headers need C++20 (`std::span`), `FMT_CONSTEVAL=` (Apple Clang), `FMT_HEADER_ONLY`; host libs keep AOSP `NDEBUG` while inclink keeps Debug assertions. `util/Files.h`/`.cpp` use `vector<StringPiece>` (not `const StringPiece`) for libc++ (only source patch). Gradle packages `src/main/resources/tools/` and never runs this build.
- `scripts/build_macos.py`: `--mode` is mandatory (`debug`: `-O0 -g -gdwarf-4` + dSYM in `build/macos-debug/`; `release`: `-O2 -g -DNDEBUG -UDEBUG` + `strip -u -r`, no dSYM in `build/macos-release/`); `--architecture` supports `x86_64`, `arm64`, `universal` (`lipo`, mode applied post-lipo); accepts `--deps-root`/`--build-root`. Verified on macOS 26.6.2 Apple Silicon, Xcode 27.2 (27B52), CMake 4.3, Python 3.14.
- `scripts/check_release_candidate.py`: required before replacing macOS prebuilts; enforces `x86_64 arm64`, no adjacent dSYM, and only `libSystem` + platform `libc++`.
- `scripts/build_host.py` (Linux & Windows x86-64 only): requires `--target linux|windows`, `--mode debug|release`, host `protoc` (never target `protoc`), and `--strip` for cross releases. Optional `--zig` requires Zig **0.16.0** and pins `x86_64-linux-gnu.2.14` / `x86_64-windows.vista-gnu` with `-mcpu=baseline`. Use clean build dirs across target switches (never retarget wrappers over an existing CMake cache).
- `scripts/host_compatibility.json` (baseline `39669cb164147e5912b3732b69a2fce3e0911feb`): Linux must stay <= **GLIBC 2.14** with no extra shared libs. Windows must keep PE system/subsystem 6.0, existing system/UCRT DLLs, and dynamic `GetSystemTimePreciseAsFileTime` fallback (Vista target avoids mandatory precise-time import; PE version alone never proves oldest Windows without UCRT).
- Zig target pitfall: unqualified Zig 0.16.0 defaults pick glibc 2.31 (`pow@GLIBC_2.29`) and Windows 10; macros on AAPT2 alone cannot change Zig's separately built `libc++`. Windows CMake omits `cmsg.cpp`, selects `errors_windows.cpp`/`utf8.cpp`, uses MinGW thread-safe time + `-mno-ms-bitfields`, and links statically (still importing system/UCRT DLLs).
- `check_host_candidate.py` vs runtime smoke: compatibility inspection (arch, deps, GLIBC/Windows imports, PE version, optional `--build-number`) and runtime correctness are separate evidence. Run `smoke.py` on each native host; macOS smoke never proves Linux/Windows runtime behavior (record pending native-host verification with candidate SHA-256 hashes).
- `aapt2_link_tests`: reuses GoogleTest/GoogleMock from pinned protobuf (C++17 libs; C++20 tests enable libc++ removed type-traits switch; Android 14 `inputFieldPad0`). Filter with `ctest -R '^aapt2_link_tests$'` to skip third-party tests. `test_retained_resources.py` verifies patched APK references + daemon reload (proves reuse contract, not user APK provenance).
- Historical AOSP route: `lunch sdk-trunk_staging-eng` -> `make aapt2 -j8` (`out/host/darwin-x86/bin/aapt2`) and legacy SDK whitelist/Info.plist workarounds are provenance only, never needed by standalone builds.

## 3. Essential Commands & LLDB

```bash
# macOS build, gate, smoke
python3 aapt2-inclink/scripts/build_macos.py --mode release --architecture universal --jobs 8
python3 aapt2-inclink/scripts/check_release_candidate.py aapt2-inclink/build/macos-release/aapt2-inclink
python3 aapt2-inclink/scripts/smoke.py aapt2-inclink/build/macos-debug/aapt2-inclink "$HOME/Library/Android/sdk/platforms/android-34/android.jar"

# Linux / Windows cross release + candidate gate (substitute --target windows)
python3 aapt2-inclink/scripts/build_host.py --target linux --mode release --zig /path/to/zig \
  --protoc /path/to/host/protoc --strip /path/to/llvm-strip --objdump /path/to/llvm-objdump --build-number eng.wormch.20260126.211344
python3 aapt2-inclink/scripts/check_host_candidate.py /path/to/aapt2-inclink --target linux

# Native unit + retained-resource daemon regressions
cmake -S aapt2-inclink -B aapt2-inclink/build/macos-debug -DAAPT2_BUILD_TESTS=ON -DCMAKE_POLICY_VERSION_MINIMUM=3.5
cmake --build aapt2-inclink/build/macos-debug --target aapt2_link_tests aapt2-inclink -j 8
ctest --test-dir aapt2-inclink/build/macos-debug -R '^aapt2_link_tests$' --output-on-failure
python3 aapt2-inclink/scripts/test_retained_resources.py aapt2-inclink/build/macos-debug/aapt2-inclink "$HOME/Library/Android/sdk/platforms/android-34/android.jar"
```

- LLDB: verify UUIDs via `dwarfdump --uuid <bin> <bin>.dSYM`, break on `aapt::IncLinkCommand::Action` (`IncLinker::LoadFromApk` / `IncLinkAdv`), and feed daemon protocol input via `settings set target.input-path /absolute/commands.txt` (`02_compile_aapt2_inclink.md`).
