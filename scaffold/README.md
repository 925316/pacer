# Pacer LocationSpoofer port — scaffolds

Reference scaffolding for the two Android/native-only pieces of the port (items ① and ②).
The pure logic for both already lives in `core-motion` and is unit-tested; these files are the
device-specific plumbing that needs NDK / root / a real phone, so they are kept **outside the
Gradle source sets** (not built, cannot break the app) until deliberately wired.

## native/ — item ① native global sensor injector

- `pacer_sensor.cpp` — dlopen `libshadowhook`, inline-hook `SensorService::SensorEventConnection::sendEvents`,
  rewrite managed `ASensorEvent`s. Values come from `NativeSensorPlan` via the `SystemAccelNative` JNI bridge.
- `elf_inspect.cpp` — produce a `FirmwareSignature` (functions / struct fields / code hash) for `NativeSensorCompat`.
- `CMakeLists.txt` — to enable, add `externalNativeBuild { cmake { path = ... } }` to `xposed/build.gradle.kts`
  and provide per-ABI `libshadowhook.so`.

Design rules (from the competitor, enforced by core): never guess offsets from the OS version name;
only patch after a structural `NativeSensorCompat.match` returns MATCH; unknown firmware stays off;
gate on `config.active` and keep a rollback (unhook) path.

## root/ — item ② standalone root runtime

- `RootRuntime.kt` — app_process entry + `RootSession` authority (start/pause/resume/stop, survives UI
  death via snapshot/restore, no double charge). `launchCommand()` prints the exact root command.
- `RootMessage.kt` — the self-hosted message entry (placeholder pending a real backend).

Launch shape (root): `nohup /system/bin/app_process /system/bin --nice-name=pacer.runtime <path> org.pacer.hook.runtime.RootRuntime`.

## Validation that runs locally

```powershell
# core logic for the whole port (StartupReadiness / NativeSensorCompat / NativeSensorPlan /
# RemoteConfig / RootSession / RadioEnvironment dataset) — expected OK (487 tests)
powershell -NoProfile -ExecutionPolicy Bypass -File "D:\Workspace\Android\pacer\out\ktool\run-core-tests.ps1"

# structural check of scaffold / hook Kotlin that has no local Android SDK to compile
python out\ktool\balance.py scaffold\root\RootRuntime.kt
```

No `git commit`/`push`.
