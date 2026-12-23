# Third-Party Notices

Silo Android is licensed under `AGPL-3.0-or-later`. Third-party dependencies keep their original licenses.

Both apps show the license texts under Settings > Support & About > Acknowledgements. The texts are `android-shared/src/androidMain/res/raw/*_license.txt`, listed in `OpenSourceLicenses.kt`, with source revisions in `open_source_overview.txt`. When you add, update or remove a component, update those as well as this file.

## Media3 FFmpeg Decoder AAR

This repository includes `android-shared/libs/media3-decoder-ffmpeg-1.11.0.aar`, built from AndroidX Media3 1.11.0 and FFmpeg n6.0 using `scripts/build-ffmpeg-aar.sh`.

The local build script is intended to build FFmpeg in LGPL-only mode. Do not enable GPL or nonfree FFmpeg options without updating the release process and downstream distribution obligations.

Rebuild and source instructions are in [scripts/README-ffmpeg-aar.md](scripts/README-ffmpeg-aar.md).

## FFmpeg IEC 61937 Muxer (Kotlin port)

The IEC 61937 packers in `android-shared/src/androidMain/kotlin/org/siloserver/silo/common/player/audio/iec61937/` are Kotlin ports of FFmpeg's IEC 61937 muxer, `libavformat/spdifenc.c` and `libavformat/spdif.h`, with the DTS sample-rate table and sync words from `libavcodec/dca_sample_rate_tab.h` and `libavcodec/dca_syncwords.h`, taken from FFmpeg trunk at commit `dba2c91b68b4`. Those files are licensed under the GNU Lesser General Public License version 2.1 or later and are Copyright (c) 2009 Bartlomiej Wolowiec, Copyright (c) 2010, 2020 Anssi Hannula, and Copyright (c) 2010 Carl Eugen Hoyos. Each ported file keeps that notice in its header.

## libass Subtitles

Silo uses [`ass-media` 0.5.1](https://github.com/peerless2012/libass-android) under the MIT license to integrate authored ASS/SSA subtitle rendering with AndroidX Media3. Its native package includes [`libass`](https://github.com/libass/libass), distributed under the ISC license, plus libass's font and text-shaping dependencies under their respective upstream licenses.

## libdovi

The Dolby Vision bridge AAR is built from the `dolby_vision` crate in [`quietvoid/dovi_tool` 2.3.1](https://github.com/quietvoid/dovi_tool/tree/b25558062e4a56973482ec70133bd7b891320e48/dolby_vision), distributed under the MIT license. The upstream source commit, archive and lockfiles, the build lock, toolchains, native outputs, and packaged AAR are pinned in `android-shared/src/native/dovi/provenance.json`. The build lock records remediations for RUSTSEC-2026-0190, RUSTSEC-2026-0105, and RUSTSEC-2026-0204.

The packaged AAR uses the lock recorded in `outputs.packagedCargoLockSha256`. The current lock in `source.cargoLockSha256` updates serde_json to 1.0.157 to address RUSTSEC-2026-0649, RUSTSEC-2026-0650 and RUSTSEC-2026-0659. Only the benchmark harness depends on it for this build.

## Silo Direct

Both apps package the Silo Direct Android bundle, `org.siloserver:direct-android`: Kotlin classes over a Go library, `libgojni.so`, for arm64-v8a, armeabi-v7a and x86_64. They take it from the [Silo Direct 0.1.1 release](https://github.com/Silo-Server/silo-direct/releases/tag/v0.1.1) of [`Silo-Server/silo-direct`](https://github.com/Silo-Server/silo-direct), built from commit `5d324f2349749bdbd74f729422d87ef2487554ad`.

Silo Direct is distributed under the BSD-3-Clause license ([LICENSE](https://github.com/Silo-Server/silo-direct/blob/v0.1.1/LICENSE)), Copyright (c) 2026, Silo Media L.L.C. and contributors. Its engine is [`github.com/darthShadow/shunpike` v0.2.2](https://github.com/darthShadow/shunpike/tree/v0.2.2), whose Go code is linked into the library and whose Android Kotlin glue is compiled into the bundle, under the BSD-3-Clause license, Copyright (c) 2026, darthShadow.

The library also links the Go runtime and the other Go modules it builds on. Their licenses and notices are in the release's [THIRD_PARTY_NOTICES.txt](https://github.com/Silo-Server/silo-direct/releases/download/v0.1.1/THIRD_PARTY_NOTICES.txt). The release's LICENSE and THIRD_PARTY_NOTICES.txt ship in both apps, byte for byte, as `android-shared/src/androidMain/res/raw/silo_direct_license.txt` and `android-shared/src/androidMain/res/raw/silo_direct_third_party_notices.txt`.

## TMDB Logo

`android-shared/src/androidMain/res/drawable/tmdb_logo.xml` is TMDB's approved "alt short" logo from <https://www.themoviedb.org/about/logos-attribution>, converted to a VectorDrawable without changing its shape or colours. It is a trademark of TMDB and is not covered by this repository's license. Silo shows it next to TMDB scores; keep it unmodified and less prominent than Silo's own branding.

## Lucide Icons

The card-overlay glyphs in `android-shared/src/androidMain/kotlin/org/siloserver/silo/common/overlays/OverlayIconMapping.kt` and the watched check in `CardWatchStatusBadge.kt` are drawn from [Lucide](https://lucide.dev) icon data (lucide-react 0.576.0), distributed under the ISC license; portions derived from Feather are under the MIT license. Copyright (c) for portions of Lucide are held by Cole Bemis 2013-2026 as part of Feather (MIT). All other copyright (c) for Lucide are held by Lucide Contributors 2026.

## ThumbHash

`android-shared/src/androidMain/kotlin/org/siloserver/silo/common/ui/components/ThumbHash.kt` is a Kotlin port of the reference decoder of [ThumbHash](https://github.com/evanw/thumbhash), Copyright (c) 2023 Evan Wallace, distributed under the MIT license.

## Fonts

The phone and TV apps bundle [Inter](https://github.com/rsms/inter) (`res/font/inter_*`, including Inter Tight) and [Outfit](https://github.com/Outfitio/Outfit-Fonts) (`res/font/outfit_*.ttf`). Both are distributed under the SIL Open Font License 1.1.

Arabic subtitles use Noto Sans Arabic UI 2.011 and Noto Naskh Arabic UI 2.017 from [notofonts/arabic](https://github.com/notofonts/arabic) (`android-shared/src/androidMain/res/font/noto_*_arabic_subtitle.ttf`), Copyright 2022 The Noto Project Authors, distributed under the SIL Open Font License 1.1, whose full text ships in both apps as `android-shared/src/androidMain/res/raw/noto_arabic_license.txt`. Each file is the release's unhinted Regular TTF, subset with fontTools to the Arabic code points the subtitles draw in that face, keeping the fonts' copyright and license name records:

```sh
pyftsubset <font> --unicodes=U+0600-06FF,U+0750-077F,U+0870-088E,U+0890-0891,U+0897-08E1,U+08E3-08FF,U+200C-200E,U+204F,U+2E41,U+FB50-FDFF,U+FE70-FE74,U+FE76-FEFC \
  --layout-features='*' --name-IDs='*' --name-languages='*' --output-file=<name>.ttf
```

The subsets then have their line metrics set to the Android system generics' (hhea and OS/2 typo ascender 928, descender −244, line gap 0) and their `head` bounds to yMax 1056, yMin −271 (saved without recalculating bounds), so an Arabic subtitle keeps the line height it had when the system's Arabic font drew it.

## Gradle Wrapper

The Gradle wrapper scripts retain their upstream Apache-2.0 license.
