# Building and patching APKs on the phone

Notes from the research pass, plus the decision. Keep this file next to the code so the trade-offs
do not have to be rediscovered.

## What is shipped today

`build_apk` (framework-only, via Termux) + `install_apk` (system installer, user confirms).

Pipeline, every piece verified present in Termux packages except `zipalign`:

```
javac → d8 → aapt (manifest + res, -J for R.java) → zip classes.dex → apksigner
```

`android.jar` is fetched once from
`https://dl.google.com/android/repository/platform-34-ext7_r03.zip` (~60 MB) into
`~/android-sdk-lite`. `zipalign` is not needed for sideloading.

Limits: no AndroidX, no Compose, no Gradle/AGP, no AAR resources. `aapt2` is absent from Termux, so
resource linking of library APKs is impossible. Plain jars (OkHttp, Gson) are fine.

## How the two reference apps do it

**Morphe Manager** (11k★, GPL-3.0) patches existing APKs:

- Ships **BellSoft Liberica JRE 25** (Linux build) as xz assets, ~31.5 MB of a 49.4 MB APK,
  ~86 MB unpacked on device. Needs a patched **glibc** (termux-pacman) shipped as a native lib and
  exec'd through its loader, because Android forbids executing app files except `lib*.so`.
- Tools inside the JVM, all as Maven deps compiled into one shrunk jar: **smali/dexlib2** for dex,
  **ARSCLib** (pure Java) for `resources.arsc` and binary XML, **apksig/apkzlib** for signing and
  alignment. BouncyCastle for keys.
- **No apktool. No aapt2.** Resources are decoded, mutated and re-encoded by ARSCLib against
  per-API framework stubs shipped in the APK (`frameworks/android-23..37.apk`, ~2.5 MB).
- Signing happens in the app process (v2/v3), install through PackageInstaller, Shizuku or root.

**ReVanced Manager** (the older approach) *does* ship `libaapt2.so` per ABI (~2 MB compressed,
~4.9 MB raw) and runs apktool-lib inside the app.

## Three postures for us

| | APK cost | What it unlocks | Cost elsewhere |
|---|---|---|---|
| **A. Bundle a JVM** (Morphe) | +17 MB per ABI split, ~86 MB on disk | any Java tooling, apktool, big apps | glibc shim, exec tricks, JVM startup, heap/ABI failures |
| **B. In-process on ART** (ARSCLib + smali, no JVM) | ~6-12 MB of dex | **patching** existing APKs: dex + resources | no compiler, no arbitrary Java, ART heap ~200-512 MB |
| **C. Termux** (current) | 0 MB | build from source; apktool via its jar; python/git | user installs Termux + 2 settings; no Play distribution |

Morphe's own source proves B is viable: their pipeline falls back to ART when the JVM cannot start
(`PatcherService.startArt`), just slower and with less heap.

## Decision

1. **Stay with C for building.** Zero APK bloat, real compiler, and the user already has to accept
   a toolchain to get Python. Documented limits stand.
2. **B is the right way to add patching**, if we add it: bundle ARSCLib + smali + apksig (~10 MB),
   no JVM, no glibc, no exec tricks. Works on the `resources.arsc` + dex of an existing APK, which
   is what "patch an app" means.
3. **Do not take A.** 17-31 MB of runtime plus a glibc shim, for a feature only power users touch,
   is the wrong trade for an app whose core is a phone agent.

## Bundling aapt2 inside our own APK

Android lets an app execute files from its own native library directory, and a file there may be
named `lib*.so`. That is exactly how ReVanced ships `aapt2`: `lib/arm64-v8a/libaapt2.so`, ~2 MB
compressed, run as a process. Nothing about aapt2 needs a JVM, a shell or Termux — it is a native
binary that links resources.

So the plan for real resource linking without Termux:

1. Ship (or fetch once, with a checksum) an arm64 build of **aapt2** as `jniLibs/arm64-v8a/libaapt2.so`.
   aapt2 is Apache-2.0; the binary comes from AOSP or a community arm64 build.
2. Run it from `applicationInfo.nativeLibraryDir`, with `--dir` for resources and `-I android.jar`,
   exactly like the desktop tool.
3. That removes the `aapt` v1 ceiling: styles, attrs, and library resources become linkable.

What it does not solve: `javac`/`kotlinc`, `d8` and `apksigner` are Java. Either they run in Termux
(where a JVM already exists), or we bundle a JRE like Morphe does (17-31 MB, glibc shim). A mixed
pipeline is reasonable: Termux compiles and dexes, our bundled aapt2 links resources, `install_apk`
installs.

That is the cheap path to AndroidX-capable builds: **~2 MB** for aapt2 versus **+17-31 MB** for a JVM.

## If patching is added later
- Bundle `ARSCLib`, `smali/dexlib2`, `apksig`, `apkzlib` as Maven deps; expose
  `patch_apk { apk, patches[] }` to the agent; sign with a generated keystore; install through the
  existing `install_apk`.
- Keep the patch format minimal to start: replace/insert files, edit strings/values, strip or add
  permissions, change package name. That covers most "mod my app" asks without a patch DSL.
- Verify against a small real APK on device before promising anything: resource round-trip is where
  these pipelines break (ARSCLib handles the common cases, not every OEM table).
