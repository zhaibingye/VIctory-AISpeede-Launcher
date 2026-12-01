# VIctoryLauncher v1.0.0 — Windows x64 launcher source

Original launcher © 烨染霜华. See `LICENSE` and `NOTICE.txt`. This ZIP contains the launcher sources/resources, tests, Gradle wrapper/build files, native helper sources, and the build and packaging scripts. Third-party materials have their own terms. This is a source download, not the runnable portable app.

**Build the public offline portable layout:** start at [scripts/public/BUILD.md](scripts/public/BUILD.md). Run `scripts/public/package.ps1` on a prepared Windows x64 build machine. The packager pins the exact Temurin SDK, Maven dependencies and EE files. The separate `scripts/package.ps1` path is for the legacy static local build, not the public binary. Do not run production download or upload steps to build the launcher.

**To build or modify EE and dependencies:** get the companion `VIctoryLauncher-v1.0.0-windows-x64-dependency-sources.zip` from the same release location. Its `README.md` indexes the application, Qt DLLs/plugins and their dependencies, as well as the Java/runtime libraries. See [third-party-notices/SOURCES.md](third-party-notices/SOURCES.md) for binary identities, exact versions and exceptions, and [Qt modification directions](third-party-notices/ee-ci/qt/README.txt) for running a locally modified build. Only the four local source components `ee/`, `qt/`, `libtorrent-boost/` and `vcpkg/` correspond to the included EE Windows CI executable (not a Linux recipe).

The source ZIP's root `MEMBERS.tsv` records each other member's length and SHA-256. See [source packaging instructions](scripts/ee-ci/README.md) to verify or recreate source assets. No app image, raw build logs, game data, user profiles, or system SDKs are part of this snapshot.
