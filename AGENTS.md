# KernelSU / YuSU Agent Guide

## Agent Quick Start

- For significant features or refactors, sketch a plan first; keep it updated as you work.
- Use Context7 to pull library/API docs when you touch unfamiliar crates, Android APIs, or JS deps.
- Default to `rg` for searching and keep edits ASCII unless the file already uses non-ASCII.
- Run the component-specific checks below before handing work off; do not skip failing steps.
- When unsure which path to take, favor minimal risk changes that keep kernel/userspace contracts intact.

## Project Overview

This repository is the YuSU fork of KernelSU: a kernel-based root solution for Android with a C kernel module, Rust userspace binaries (`ksud` and `ksuinit`), a Kotlin/Compose Manager app (`YuSU`, default package `com.vorthas`, PR `com.vorthas.pr`), and docs/web assets.

## Repository Structure

```bash
/uapi/                        # Shared kernel/userspace UAPI headers (supercall, app_profile, feature, selinux, sulog)
/kernel/                      # Kernel module - C code (core/, feature/, hook/, infra/, manager/, policy/, preinit/, runtime/, selinux/, sulog/, supercall/)
/userspace/ksud/              # Userspace daemon & CLI - Rust binary (packaged in APK as libysd.so)
/userspace/ksuinit/           # Ramdisk init loader - Rust binary for LKM loading and kallsyms relocation
/manager/                     # Android manager app (YuSU) - Kotlin/Jetpack Compose UI + C++ JNI
/website/                     # Documentation website - VitePress
/js/                          # JavaScript library for module WebUI
/.github/workflows/           # CI/CD workflows for building and testing
/scripts/                     # Build helpers, release bot, and verification scripts
```

## Core Concepts

- **supercall**: Kernel-side IOCTL interface defined in `uapi/supercall.h`, exposed by the `[yusu_drv]` / `[yusu_drv_su]` anon-inode, and installed via the reboot kprobe hook in `kernel/supercall/supercall.c` with handlers in `kernel/supercall/dispatch.c`. It maps commands like allowlist/app-profile management, feature toggles, and sepolicy changes. Rust userspace reaches it through `userspace/ksud/src/ksucalls.rs` (scans or installs the FD, wraps IOCTLs), while the Manager JNI bridge mirrors the same IOCTLs in `manager/app/src/main/cpp/ksu.cc`.
- **module**: A flashable ZIP unpacked by `userspace/ksud/src/module.rs` into `/data/adb/modules/` (`userspace/ksud/src/defs.rs`), with lifecycle scripts (`post-fs-data.sh`, `service.sh`, etc.) executed by ksud init events (`userspace/ksud/src/init_event.rs`). The Android Manager surfaces module state from ksud in `manager/app/src/main/java/com/vorthas/yusu/ui/viewmodel/ModuleViewModel.kt`.
- **metamodule**: A special module marked by `metamodule=1` in `module.prop`. ksud enforces a single active metamodule, creates the `/data/adb/metamodule -> /data/adb/modules/<id>` symlink, and delegates mounting/meta install hooks via `userspace/ksud/src/metamodule.rs`; metamodule scripts run before regular modules in `userspace/ksud/src/init_event.rs`. The Manager UI highlights metamodules and warns on uninstall (`manager/app/src/main/java/com/vorthas/yusu/ui/screen/module/ModuleScreen.kt`).
- **app profile**: Per-app policy struct defined in `uapi/app_profile.h`, applied in `kernel/policy/app_profile.c`, and validated/persisted in `kernel/policy/allowlist.c` to control root grants and non-root behavior (e.g., cumulative umount policy). Supercall IOCTLs `KSU_IOCTL_GET/SET_APP_PROFILE` live in `kernel/supercall/dispatch.c` and are consumed by ksud/Manager via the JNI bridge (`manager/app/src/main/cpp/ksu.cc`) and Kotlin model `Natives.Profile` (`manager/app/src/main/java/com/vorthas/yusu/Natives.kt`).
- **sucompat**: Exec/FS compatibility layer that reroutes `/system/bin/su` to ksud for allowed UIDs, keeping legacy "call su to root" flows working. The hooks live in `kernel/feature/sucompat.c` and are registered by `kernel/hook/syscall_hook_manager.c`; feature toggle `KSU_FEATURE_SU_COMPAT` (`uapi/feature.h`) is exposed through supercalls and surfaced to the Manager via `manager/app/src/main/cpp/ksu.cc` (`is_su_enabled` / `set_su_enabled`).
- **allowlist**: Kernel-managed list of UIDs permitted for root, persisted at `/data/adb/ksu/.allowlist` with default root/non-root profiles. Core logic is in `kernel/policy/allowlist.c` and initialized from `kernel/core/init.c`; supercall handlers in `kernel/supercall/dispatch.c` expose getters, deny-list checks, and "should umount modules" decisions. Manager reads and edits it through the JNI calls in `manager/app/src/main/cpp/ksu.cc` and the Kotlin `Natives` facade.

## Component Workflows

### Kernel (`kernel/`)

- Kernel changes are C-only; keep interfaces aligned with `uapi/`, supercall, and allowlist expectations in userspace/Manager.
- If you alter `uapi/` headers, IOCTLs, or profiles, update the corresponding wrappers in ksud (`userspace/ksud/src/ksucalls.rs`) and Manager JNI (`manager/app/src/main/cpp/ksu.cc` and `manager/app/src/main/java/com/vorthas/yusu/Natives.kt`).

### Userspace Rust (`userspace/ksud`, `userspace/ksuinit`)

The root `Cargo.toml` workspace contains `userspace/ksud` and `userspace/ksuinit`. After Rust changes, validate Android targets (matching `.github/workflows/clippy.yml` and `.github/workflows/rustfmt.yml`):

1. Configure NDK cross-compile env with `.github/scripts/setup-rust-build.sh <triple> 26` (or `cargo ndk`) for `aarch64-linux-android` and `x86_64-linux-android`.
2. Run `RUSTFLAGS='-Dwarnings' cargo clippy --target <triple> --release` (or `cargo ndk -t arm64-v8a clippy`).
3. Run `cargo fmt --all --check` (or `cargo fmt` to format).
4. Fix any errors or warnings before considering the task complete.

### Android Manager App (`manager/`)

```bash
# Build ksud and yscore first (workspace outputs live under root target/)
# Stage libysd.so and libyscore.so into jniLibs before local Gradle builds:
mkdir -p manager/app/src/main/jniLibs/arm64-v8a
cp target/aarch64-linux-android/release/ksud manager/app/src/main/jniLibs/arm64-v8a/libysd.so
cp target/aarch64-linux-android/release/libyscore.so manager/app/src/main/jniLibs/arm64-v8a/libyscore.so

# Then build Manager
cd manager
./gradlew clean assembleRelease
```

CI and multi-arch release packaging inject `target/<triple>/release/ksud` as `libysd.so` and `target/<triple>/release/libyscore.so` as `libyscore.so` and re-sign the APK using `repack_apk.py` (see `repack-config.example.json` and `.github/workflows/build-manager.yml`).

### Website (`website/`)

```bash
cd website
# CI uses yarn with website/yarn.lock
yarn install --frozen-lockfile
yarn docs:build  # Production build
```

### JavaScript Web UI (`js/`)

- JS packages back module WebUI pieces; follow existing package manager lockfile and run the relevant lint/test scripts before publishing changes.

## Common Pitfalls

- Only one metamodule can be active; keep meta hooks in sync with ksud expectations.
- Manager JNI mirrors every supercall; kernel or `uapi/` changes must be reflected in both `ksud` and `manager/app/src/main/cpp/ksu.cc` to avoid runtime drift.
- Do not rely on plain host `cargo check` alone; validate Android targets (`aarch64-linux-android` and `x86_64-linux-android`).
- Manager builds and runtime expect the embedded daemon binary as `libysd.so` (staged in `jniLibs` or repacked via `repack_apk.py`); builds fail if it is missing.
- `website/` CI builds with `yarn` (`website/yarn.lock`); keep lockfile updates aligned with `yarn`.
- Manager `versionCode` uses `32500 + git rev-list --count HEAD` (`manager/build.gradle.kts`) so every commit increments monotonically above `35300` without rigid multiples of 100, while `managerBaseVersionName` tracks semantic changes (exact git tag on releases, `-g<sha>` suffix on dev builds). If `kernel/` is untouched, only Manager needs to be built.

## Git Commit

- Mirror existing history style: `<scope>: <summary>` with a short lowercase scope tied to the touched area (e.g., `kernel`, `ksud`, `ksuinit`, `manager`, `ci`, `docs`, `scripts`). Keep the summary concise, sentence case, and avoid trailing period.
- Prefer one scope; if multiple areas change, pick the primary one rather than chaining scopes. For doc-only changes use `docs:`; for multi-lang string updates use `translations:` if that matches log history.
- Keep subject lines brief (target <=72 chars), no body unless necessary. If referencing a PR/issue, append `(#1234)` at the end as seen in history.
- Before committing, glance at recent `git log --oneline` to stay consistent with current prefixes and capitalization used in this repo.
