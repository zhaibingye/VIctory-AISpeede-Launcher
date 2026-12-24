VIctoryLauncher - bundled third-party components

PUBLIC PORTABLE ZIP — OFFLINE EE RUNTIME INCLUDED
tools/qbittorrent.exe is qBittorrent Enhanced Edition by Husky (c0re100), a
fork of qBittorrent, 5.3.1.10 Windows x64. This is the upstream Windows CI
libtorrent 1.2.20 build, NOT the static release asset of the same version.
There is no end-user preparation/download step. tools/private-qbit.dll is
the launcher's own JNI helper. Upstream job and exact application source:
https://github.com/c0re100/qBittorrent-Enhanced-Edition/actions/runs/46175642930/job/141073565854
https://codeload.github.com/c0re100/qBittorrent-Enhanced-Edition/tar.gz/07dd446f6a654187c5e24f6156bc934b4c6b8110

Setup artifact 15276558618 (raw NSIS, not shipped):
c5fec8d1a3c92d57a15f5d5b8d48bc53d868b54ccf0a7754c5537d6d9c8ede2b
Selected qbittorrent.exe:
c1411522640a119fab905d5c7415861db36a06a4205a61d40c6d81249c5bdaa9
Other upstream files: qt.conf, seven shared Qt 6.10.3 DLLs, fourteen Qt
plugins. No PDB, installer plugins or Qt catalogs from the static release.
The EE binary is GPL-3.0-or-later and the source is GPL-2.0-or-later,
with the OpenSSL linking exception: see qBittorrent-COPYING*.txt and
qBittorrent-AUTHORS.txt. See ee-ci/ee/ for embedded EE code/artwork
credits; ee-ci/qt/ for Qt's licenses and third-party notices;
ee-ci/libtorrent-boost/ for the libtorrent/Boost attribution; and
ee-ci/vcpkg/ for OpenSSL, zlib and build-dependency notices.
EE and all other third-party components retain their own licenses.

The portable package separately includes five x64 Microsoft v14 runtime
DLLs under Microsoft's terms, not under the GPL. See MSVC-NOTICE.txt,
MSVC-V14-LICENSE.txt and msvc-redist.sha256 alongside this notice.
Windows itself supplies its system APIs. No System32 DLLs were copied.

SOURCE DOWNLOADS: Get both *-launcher-source.zip and *-dependency-sources.zip
beside the Windows x64 ZIP. SOURCES.md gives exact filenames, verification,
source/build instructions and legacy build distinctions. The dependency ZIP
includes the Windows CI workflow, application/linked-library sources and
Qt-vendored materials, plus licenses and pinned build inputs.

Legacy local scripts/package.ps1: uses the distinct static same-tag release
installer; see ee-ci/LEGACY-STATIC.md. The static-build gaps there do not
describe the public CI executable. Do not distribute that local image as
the public release.

app/*.jar (other than launcher.jar): unmodified runtime libraries. Each jar
keeps its upstream metadata and resources. The original launcher is
Copyright (C) 烨染霜华, GPL-3.0-only; see ../NOTICE.txt and ../LICENSE.
Third-party copyrights, terms and attributions are not replaced by it.

- Compose Multiplatform for Desktop 1.13.0 and Material 3 Desktop 1.13.0:
  JetBrains s.r.o., The Android Open Source Project and contributors.
  Apache-2.0. Includes desktop, animation, foundation, UI, text/graphics,
  graphics shapes, tooling-preview and Material ripple support.
  https://github.com/JetBrains/compose-multiplatform/tree/v1.13.0
  https://github.com/JetBrains/compose-multiplatform-core/tree/v1.13.0
- AndroidX Compose Runtime (including saveable/annotations) 1.13.0,
  Lifecycle 2.11.0, SavedState 1.5.0, Collection 1.6.0, Annotation 1.9.1,
  Graphics Shapes 1.1.0, NavigationEvent 1.1.1, Arch Core common 2.2.0: The Android Open Source Project and contributors.
  Apache-2.0. Also includes JetBrains' lifecycle (2.9.6),
  navigationevent (1.1.0) and savedstate (1.3.6) bridges (Apache-2.0). https://android.googlesource.com/platform/frameworks/support/
- Skiko AWT and Windows x64 native runtime 0.156.1: JetBrains and
  contributors. Apache-2.0. See skiko-NOTICE.txt; the native jar also
  contains Skia and ICU data, with separate licenses listed in skia/README.txt.
  https://github.com/JetBrains/skiko/tree/v0.156.1
  Text uses fonts installed on Windows via DirectWrite (e.g. Microsoft
  YaHei for Chinese); no OS fonts are redistributed or downloaded.
- Kotlin stdlib 2.5.0, JetBrains and contributors. Apache-2.0.
  https://github.com/JetBrains/kotlin/tree/v2.5.0
  See kotlin-*.txt here for bundled-source acknowledgments and licenses.
- kotlinx.coroutines core and Swing dispatcher 1.11.0, atomicfu 0.28.0,
  kotlinx.serialization core 1.7.3 and kotlinx-datetime 0.7.1: JetBrains
  and contributors, Apache-2.0. See kotlinx-*-NOTICE.txt and the ThreeTen
  BSD license in kotlin-threetenbp_license.txt (also used by datetime).
  https://github.com/Kotlin/kotlinx.coroutines/tree/1.11.0
  https://github.com/Kotlin/kotlinx-atomicfu/tree/0.28.0
  https://github.com/Kotlin/kotlinx.serialization/tree/v1.7.3
  https://github.com/Kotlin/kotlinx-datetime/tree/v0.7.1
- JetBrains Java Annotations 23.0.0 and JetBrains Runtime API 1.9.0:
  JetBrains s.r.o. and contributors, Apache-2.0.
  https://github.com/JetBrains/java-annotations
  https://github.com/JetBrains/JetBrainsRuntimeApi
- JSpecify 1.0.0: JSpecify contributors, Apache-2.0.
  https://github.com/jspecify/jspecify/tree/v1.0.0
- Gson 2.15.0, Google and contributors. Apache-2.0.
  https://github.com/google/gson/tree/gson-parent-2.15.0
- Error Prone annotations 2.50.0, Google and contributors. Apache-2.0.
  https://github.com/google/error-prone/tree/v2.50.0
- Zip4j 2.12.0, Srikanth Reddy Lingala and contributors. Apache-2.0.
  https://github.com/srikanth-lingala/zip4j/tree/v2.12.0
See Apache-2.0.txt and any notices embedded in the respective jars.

runtime/: a jlink subset of the JDK used for packaging. The default is Eclipse
Temurin OpenJDK 25 Windows x64; its exact version is in runtime/release.
License and third-party notices are under runtime/legal/; see also JDK-NOTICE.
Release, build information and source archives for the pinned default build:
https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2
https://github.com/adoptium/jdk25u

Distribution checklist: Ship the entire image, including all notices and
runtime/legal, and attach the two source archives listed in SOURCES.md. Use
an OpenJDK distribution licensed for redistribution. Make
the complete corresponding source for the exact GPL binaries (including
linked dependencies, patches and build scripts as applicable) available to
recipients in accordance with their licenses, e.g. alongside the binary
download with clear instructions. Links to project home pages alone do not
fulfil that obligation. If you override the packaging JDK or update any
components, update the notices and source provision for what you ship.

Gradle, the full JDK, compilers, 7-Zip and the qBittorrent installer are
build tools and are not included in the app image. No signing is performed.
