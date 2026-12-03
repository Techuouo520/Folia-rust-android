[简体中文](../README.md) | English

<div align="center">

<img src="https://raw.githubusercontent.com/Techuouo520/Folia-rust/main/assets/icon.png" width="128" alt="Folia-rust-android">

# Folia-rust-android

**The lyrics on the wall, now in your pocket.**

The Android client of [Folia-rust](https://github.com/Techuouo520/Folia-rust). The screens are redesigned for phones, powered by a self-contained Rust core maintained in this repository and integrated with Kotlin, Jetpack Compose and native rendering.

[![License: AGPL-3.0](https://img.shields.io/badge/license-AGPL--3.0-c2410c)](../LICENSE)
[![Rust 1.99](https://img.shields.io/badge/rust-1.99.1-b7410e?logo=rust)](../rust-toolchain.toml)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7f52ff?logo=kotlin)](../gradle/libs.versions.toml)
[![Jetpack Compose](https://img.shields.io/badge/UI-Jetpack%20Compose-3b82f6)](https://developer.android.com/compose)
[![wgpu](https://img.shields.io/badge/GPU-wgpu%20%2F%20WGSL-6d28d9)](https://github.com/gfx-rs/wgpu)
[![Android 8.0+](https://img.shields.io/badge/Android-8.0%2B-3ddc84?logo=android)](../app/build.gradle.kts)

</div>

---

> [!NOTE]
> Local music, the 3D cover wall, five online platforms, audio effects, background playback notifications, the Monet lyrics page, signed in-app remote updates and per-ABI release builds are all integrated.

## About

Folia-rust rewrote Folia from Electron into a native program. Folia-rust-android brings the same Rust foundation to phones and evolves independently for mobile:

- **Self-contained Rust core**: core, i18n, lyrics, store, library, omni, player, render, visualizer and spatial animation kernels are all maintained locally under `crates/`, trimmed for mobile APK size and battery efficiency.
- **Portrait first**: screens are written in Jetpack Compose and laid out for one-handed use with smooth orientation continuity.
- **Combined lyric rendering**: Rust/wgpu draws the Monet poster, cover and spectrum in a `TextureView`, while a native Canvas/Skia view overlays per-word lyrics and spring scrolling.
- **Native system features**: Media3 session, notification controls, background playback service, Android keystore credentials and signed in-app updates are wired on the Kotlin side.

## Feature progress

| Feature | Status |
|---|:---:|
| Kotlin calls into the Rust core (UniFFI + JNI) | ✅ |
| Local music scanning and library | ✅ |
| Playback, queue management and equalizer / audio effects | ✅ |
| Background playback, notification, Media3 session | ✅ |
| 3D cover-wall home (playlists / radio / explore / albums / local / search jump) | ✅ |
| Lyrics with per-word timing | ✅ |
| Monet lyrics page (GPU poster / native animated text / spring scrolling / queue sheet) | ✅ |
| Android page entry points for other lyric styles | 🚧 |
| Online platforms: NetEase Cloud Music, KuGou, QQ Music, Bodian, Qishui | ✅ |
| Signed in-app remote updater (Ed25519 + SHA-256, dual sources) | ✅ |
| Languages: 简体中文, 繁體中文, English, Bahasa Indonesia, Tiếng Việt | ✅ |

> The Android client does not include Spotify.

## Tech stack

| Layer | Choice |
|---|---|
| Screens | Kotlin 2.4 + Jetpack Compose |
| Bridge | UniFFI 0.32.2 (app and lyric data), JNI (context, Surface, frames, input and animation kernels) |
| Lyric rendering | TextureView + wgpu 27 / iced sub-crates / WGSL, native Canvas/Skia text |
| Core | Rust 1.99.1 (all core crates maintained locally in this repository) |
| Build | Gradle 9.8.2 + AGP 9.5.1, cargo-ndk 4.1.2, NDK 29.0.14206865 |
| System versions | minSdk 26 (Android 8.0) / targetSdk 36 / compileSdk 37, `arm64-v8a` / `armeabi-v7a` / `x86_64` / `x86` |

## How the lyrics page works

The page currently uses Monet. Rust/wgpu draws the poster, cover and spectrum, while native views handle per-word lyrics and spring scrolling. Both layers follow playback, with tap-to-seek lyrics, a draggable cover and an expandable playback queue sheet.

## Download

Download the APK for your device architecture from [Releases](https://github.com/Techuouo520/Folia-rust-android/releases) (requires Android 8.0 or later):

- **`android-arm64`** (`arm64-v8a`) — recommended for most modern phones
- **`android-armv7`** (`armeabi-v7a`) — older 32-bit ARM devices
- **`android-x86_64`** / **`android-x86`** — emulators and x86 devices

Signed in-app updates are available under **Settings → About**.

## Building

You need JDK 17, Rust 1.99.1 with the target Android stdlib, cargo-ndk 4.1.2, Android SDK 37.0, build-tools 36.0.0 and NDK 29.0.14206865.

Use the [configuration template](../local.properties.example) to fill in SDK and signing settings in `local.properties`. Select JDK 17 as Android Studio's Gradle JDK.

Build the release APK from the repository root (defaults to `arm64-v8a`; pass `-Pfolia.abi=<abi>` for other ABIs):

```powershell
.\gradlew.bat assembleRelease
```

On macOS/Linux, use `./gradlew assembleRelease`. For a debug build, change the task to `assembleDebug`.

## Roadmap

- [x] Project skeleton: Gradle, Compose, Rust bridge
- [x] Local music scanning and playback, background service and notification
- [x] 3D cover wall, search jump and playback queue sheet
- [x] Five online platforms (NetEase, KuGou, QQ Music, Bodian, Qishui) with QR login and streaming
- [x] Settings, languages, light and dark theme
- [x] Release build, R8, release signing and multi-ABI CI builds
- [x] Monet lyrics page (TextureView / wgpu poster and native animated text)
- [x] Signed in-app remote updater and About page
- [ ] Android page entry points for other lyric styles

## Acknowledgements

- **[Folia](https://github.com/chthollyphile/folia-major)** by chthollyphile, reference project and design inspiration.
- **Huber_HaYu**, mobile UI design.
- **[Folia-rust](https://github.com/Techuouo520/Folia-rust)**, the native desktop Rust client.
- Reference implementations of the platform protocols: [NeteaseCloudMusicApi Enhanced](https://github.com/NeteaseCloudMusicApiEnhanced/api-enhanced), [KuGouMusicApi](https://github.com/MakcRe/KuGouMusicApi), [qq-music-api](https://github.com/yakult-green-tea/qq-music-api), [bodian-music-api](https://github.com/Mintcolour/bodian-music-api), [qishui-music-api](https://github.com/GSQZ/qishui-music-api).
- [uniffi](https://github.com/mozilla/uniffi-rs), [wgpu](https://github.com/gfx-rs/wgpu), [iced](https://github.com/iced-rs/iced), [cargo-ndk](https://github.com/bbqsrc/cargo-ndk), [Jetpack Compose](https://developer.android.com/compose), and the authors of every dependency.

## License

[GNU Affero General Public License v3.0](../LICENSE) (`AGPL-3.0-only`).

Platform icons are reused from Folia-rust and are trademarks of their respective owners. They identify the corresponding services and are not covered by AGPL-3.0.

Folia-rust-android reuses and ports crates from [Folia-rust](https://github.com/Techuouo520/Folia-rust) (AGPL-3.0-only), which is itself a derivative of [folia-major](https://github.com/chthollyphile/folia-major) (AGPL-3.0), so this project is released under AGPL-3.0 as well. Copyright of the original project belongs to its authors. Whenever you distribute the APK (test builds included), recipients must be able to obtain the complete corresponding source code.

`crates/cryoglyph/` is a copy of the iced text renderer [cryoglyph](https://github.com/iced-rs/cryoglyph) (MIT, Apache-2.0 or Zlib; license files in that directory), see its `PATCH.md`. `assets/nebbia/nebbiaRaindrop.png` comes from SardineFish's raindrop-fx under the MIT license, see the license file next to it.
