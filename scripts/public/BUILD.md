# Build the full Windows x64 public portable ZIP (maintainers)

End users only extract the full ZIP and launch the app; `PUBLIC-PACKAGE.txt` is their guide. Never ship `dist`, a used image, a `build/obsolete-*` ZIP or a former downloader-preparation helper.

## Build and test the launcher

Use the [Temurin 25 LTS archive](https://adoptium.net/installation/archives/) and the [Gradle Wrapper](https://docs.gradle.org/current/userguide/gradle_wrapper.html). From the checkout root in PowerShell, run the following in one session. Only the current shell uses this JDK. The scripts do not require a system Java installation.

```powershell
$env:JAVA_HOME = & .\scripts\prepare-jdk.ps1
.\gradlew.bat verifyPackageInput test
# After preparing the 7-Zip inputs below
.\scripts\build-native.ps1 -TestProfile
python -B -X utf8 scripts/public/checks/test-unpack.py
```

The build targets Java 25, Kotlin 2.5.0, Compose Desktop and Material 3 1.13.0. Use Skiko 0.156.1 with this Compose release. The 0.158 line removed classes used by the desktop dispatcher. The public packager checks the exact runtime JAR names and hashes in `third-party-notices/JVM-SOURCES.tsv`. When updating dependencies refresh that table, the companion sources and `scripts/ee-ci/dependency-members.tsv`. Regenerate `runtime-files.txt` from the pinned JDK with the shared module list and jlink options whenever the JDK changes.

## Prepare inputs once, before the offline build

The independent extraction tool uses [7-Zip 26.06](https://github.com/ip7z/7zip/releases/tag/26.06). Place the following upstream artifacts in `.build-tools/7zip/`, verify their SHA-256 hashes, then use an installed 7-Zip from that directory to extract files without running the installer.

- `7z2606-src.7z` — `e0364d39e8208557d939472c9a12d02ed1c12f45ca402e3b408bcaa63b36dd93`. Run `7z x 7z2606-src.7z -osrc` for the SDK headers.
- `7z2606-x64.exe` — `9b697f65ecc2d9b0152f5ee96d72dde522a7827690349d9307935dacf40f42ec`. Run `7z x 7z2606-x64.exe 7z.dll 7z.exe`. Only the pinned DLL is shipped. Include the original source archive with release dependency sources.

After compiling native helpers run `python -B -X utf8 scripts/public/checks/test-unpack.py` with Python 3.11+ on a writable local NTFS volume. It creates disposable archives under build and executes both modes. To check a packaged version, supply the absolute path to its `tools/unpack.exe` as the first argument.

Use a trusted source checkout of the release, 64-bit Windows, PowerShell 5.1+, Microsoft x64 C++ Build Tools + Windows SDK, and a writable `build` directory. Cache the exact Temurin JDK ZIP described in `scripts/prepare-jdk.ps1` under `.build-tools/downloads/`. Warm the repository's Gradle **9.9.4** wrapper and dependencies ahead of time (`gradlew.bat verifyPackageInput` with the pinned JDK). Keep `GRADLE_USER_HOME` consistent. `package.ps1` invokes the cached Gradle executable with `--offline`, not the wrapper. Run `python scripts/public/prepare-bundles.py` with Python 3.10+ and 7-Zip before packaging. Publisher inputs are cached in `.build-tools/offline/`. The script selects the files listed in `bundles.txt` and `vodka-runtimes.txt`, stages the distribution payload under `build/offline-bundles/`, and does not run any installer or translator. Refresh the WebView2 offline installer in the cache when preparing a new release. Keep these binaries out of the source tree. The full package includes only the six named payload files under `app/bundles`, leaving player data and installed copies outside this directory.

**Upstream EE**: c0re100/qBittorrent-Enhanced-Edition tag `release-5.3.1.10`, commit `07dd446f6a654187c5e24f6156bc934b4c6b8110`. [Workflow run 46175642930](https://github.com/c0re100/qBittorrent-Enhanced-Edition/actions/runs/46175642930), [artifact 15276558618](https://github.com/c0re100/qBittorrent-Enhanced-Edition/actions/runs/46175642930/artifacts/15276558618), x64, libtorrent 1.2, **setup artifact**. `upload-artifact` used `archive: false`: the 42,397,437 bytes are raw MZ/NSIS even when downloaded with a `.zip` name. Save the original bytes as `.build-tools/ee-ci/ee-ci-win64-lt12.zip` (or `-RawArtifact ABSOLUTE_PATH`). Never run the installer. Do not substitute the same-tag **static** installer from the Releases page.

- Raw SHA-256: `c5fec8d1a3c92d57a15f5d5b8d48bc53d868b54ccf0a7754c5537d6d9c8ede2b`.
- `tools/qbittorrent.exe`: `c1411522640a119fab905d5c7415861db36a06a4205a61d40c6d81249c5bdaa9`.
- The fixed list `src/main/resources/ee-ci-runtime.sha256` contains the 23 upstream files (EXE, qt.conf, seven Qt DLLs, fourteen plugins). No PDB, NSIS plugin, translations from a different build, or package manager installation. The packager reads only the named files from `.build-tools/ee-ci/runtime` when present and checks them individually **as well as the raw artifact**. If the cache is absent, the packager uses maintainer-side 7-Zip to extract only those names; pass `-SevenZip 'C:\Program Files\7-Zip\7z.exe'` to force a fresh selective extraction even with the cache present.

**Microsoft VC runtime**: this upstream runner used MSVC `14.52.37025`. A typical installed VS 2022 `14.44.*` Redist tree is older: do NOT copy from it, System32, a JRE, or a random DLL site. For licensed builders, download [Microsoft's exact Redist VSIX](https://download.visualstudio.microsoft.com/download/pr/aad09a18-fd5d-45d3-91e5-9fc87e932d9f/40d09d7e3ee369b84c7fb47cb76e773c54f2614e24d72fbcbf38a3821f67f86b/Microsoft.VC.14.52.CRT.Redist.X64.base.vsix) into `.build-tools/ee-ci/vs-crt-cache/Microsoft.VC.14.52.CRT.Redist.X64.base.vsix` (or use `-VSIX PATH`). Whole-archive SHA-256 `40d09d7e3ee369b84c7fb47cb76e773c54f2614e24d72fbcbf38a3821f67f86b`. No install: read exactly five listed retail entries from `Contents/VC/Redist/MSVC/14.52.37025/x64/Microsoft.VC145.CRT/`. `msvc-redist.sha256` pins the individual files (`14.52.37029.0`, Microsoft Corporation). All five were checked to have valid Microsoft Authenticode signatures when selected; build-time verification is by SHA-256 and requires no certificate network access.

The import audit runs MSVC `dumpbin /dependents` on **all** 22 EE/Qt PE files including plugins, then on all five CRTs. Names resolve to an app-local Qt/CRT DLL, a named Windows component or a Windows API set, never an arbitrary file on the builder's PATH. For example Qt6Gui imports `MSVCP140_2`, and `MSVCP140_1` / `_2` in turn import `MSVCP140` and `VCRUNTIME140`. Windows supplies UCRT/API sets, DirectX, `icuuc.dll` and `dbgeng.dll`; none are copied. This targets normal modern desktop Windows x64, not Wine, downlevel OSes or reduced/custom Windows images.

## Clean staging and tests

Set `src/main/resources/launcher-version.txt` before a new release. Gradle, both packagers, and the download page use this version. To make a new portable release visible to the in-app updater, publish a stable GitHub release tagged `v<version>` with `VIctoryLauncher-v<version>-windows-x64.zip`. The archive has the single `VIctoryLauncher/` root and its `app/launcher.jar` must embed the matching version. Do not include `launcher.properties` or per-user state.

Both packagers run `scripts/public/support/Launcher-Manifest.ps1` on the fresh `jpackage` EXE. The script uses the Windows SDK's x64 `mt.exe` to declare UTF-8 in the existing manifest before hashing or signing. It preserves the JDK's DPI, privilege and compatibility settings. [Windows 10 version 1903 and later](https://learn.microsoft.com/en-us/windows/apps/design/globalizing/use-utf8-code-page) honor the declaration. Keep this setting when switching JDKs so existing mixed-language installations remain supported. The offline check reads the declaration back from the packaged EXE.

From the source root (no account, publish, application or network access during packaging):

```powershell
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\public\package.ps1 -PreflightOnly
# Only when release inputs, code and notices have been approved:
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\public\package.ps1
powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\public\checks\test-offline.ps1
```

Preflight verifies pinned runtime inputs, staging inventory and PE dependencies; it never creates a release ZIP. The regular build uses a unique clean `build/public-*` directory for sources, Gradle project, the pinned JDK, native compilation, `jpackage` image and payload staging. It verifies the runtime manifest INSIDE `launcher.jar`, exact package inventory, and SHA-256 of every finished ZIP member, then moves the verified ZIP into `build/public-release/VIctoryLauncher-v<version>-windows-x64.zip` **without overwriting**. Existing releases must be moved aside manually. The offline regression uses only a disposable extract/isolated local state; it checks the launcher's own EE verification without launching EE, game or UI. This procedure reproduces the inputs and contents; timestamps, toolchain metadata and ZIP hash are not claimed to be byte-for-byte deterministic across builds.

## Surviving Actions retention (no downloader step for users)

Preserve the full approved public ZIP and record **its** SHA-256 in a trusted release receipt/checksum or signed tag outside the ZIP. After the upstream Actions artifact expires, fetch the matching release ZIP, verify that independent checksum, and use the following *maintainer* fallback. Do **not** compute a hash from an arbitrary download and treat it as trusted.

```powershell
# Substitute the actual recorded 64-hex SHA-256; the hash of a self-containing ZIP cannot live inside it.
.\scripts\public\package.ps1 -PreflightOnly -PortableZip D:\Archive\VIctoryLauncher-v1.0.0-windows-x64.zip -PortableSha256 '<approved-release-zip-sha256>'
# Use the same two options without -PreflightOnly to build in a checkout with an empty output slot.
```

Fallback never imports that app image, its jars, helpers or notices: it reads only the **23+5 exact pinned entries** under `VIctoryLauncher/tools/`, verifies every entry, and builds the launcher and its native helpers anew. No MSVC installer or 7-Zip is needed for extraction in this mode (the compilation toolchain is still required).

Alternatively archive the **exact** upstream raw artifact under its immutable digest with its complete corresponding source, licenses, build inputs/instructions, and provenance; use `-RawArtifact` and the independently verified Redist VSIX. Republishing the raw installer also distributes its extra components (e.g. NSIS plugins/PDB); review their permissions/sources too. Do not switch to another build with the same version or an unverified mirror. Consult `third-party-notices/SOURCES.md` for corresponding-source materials. Keep required source archives **and** notices available with the binary; a cached installer, artifact ID or expiring GitHub link alone is not corresponding source. Confirm the publisher's qualifying Visual Studio redistribution rights/conditions (`MSVC-NOTICE.txt`); the end-user runtime license alone grants no publisher rights. Packaging success is not publication approval.
