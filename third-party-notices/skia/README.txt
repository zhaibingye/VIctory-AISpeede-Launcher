Native code and data shipped inside skiko-awt-runtime-windows-x64
==================================================================
Skiko v0.9.22.2 pins the Skia build m132-a00c390e98-1:
https://github.com/JetBrains/skiko/blob/v0.9.22.2/skiko/gradle.properties
https://github.com/JetBrains/skia-pack/releases/tag/m132-a00c390e98-1
https://github.com/google/skia/tree/a00c390e98
The dependency source repositories and revisions are pinned in:
https://github.com/google/skia/blob/a00c390e98/DEPS

Skia, skcms, its graphics/text modules and Skia adapter code: Google Inc.
and contributors (BSD-3-Clause; ../skia-LICENSE.txt and skia-*-LICENSE.txt).

Additional notices for the Windows x64 build:
- AMD D3D12 Memory Allocator: MIT, d3d12allocator-LICENSE.txt.
- Expat XML parser: MIT, expat-COPYING.txt.
- HarfBuzz text shaping: Old MIT, harfbuzz-COPYING.txt.
- ICU and ICU data: Unicode, Inc. and other copyright holders.
  Full upstream terms, acknowledgments and third-party licenses: icu-LICENSE.txt.
- This software is based in part on the work of the Independent JPEG Group.
  libjpeg-turbo: IJG, Modified BSD, zlib; see libjpeg-turbo-LICENSE.md
  and libjpeg-turbo-README.ijg.
- libpng and zlib: see libpng-LICENSE.txt and zlib-LICENSE.txt.
- WebP: Google Inc. and contributors, BSD-3-Clause and accompanying patent
  grant; see libwebp-COPYING.txt and libwebp-PATENTS.txt.
- SPIRV-Cross: Arm Limited and contributors; Apache-2.0 (portions are also
  offered under MIT). https://github.com/KhronosGroup/SPIRV-Cross
- Wuffs codecs: The Wuffs Authors, Apache-2.0.
  https://github.com/google/wuffs-mirror-release-c

For Apache-2.0 see ../Apache-2.0.txt. HarfBuzz/libpng/libwebp/zlib
texts were copied from the matching skia-pack Windows x64 Release archive;
the other notices are from the corresponding upstream source revisions.
