<div align="center">

<img src="docs/logo.png" width="96" height="96" alt="SplashScreenAdvanced">

# SplashScreenAdvanced

**启动遮罩进化A** (Splash Screen Advanced)

A [libxposed](https://github.com/libxposed) module that customizes the native Android Splash Screen

<br>

[简体中文](README.md) · **English**

<br>

[![License](https://img.shields.io/github/license/jichuo1/SplashScreenAdvanced?style=flat-square&color=a32d2a)](LICENSE)
[![Android](https://img.shields.io/badge/Android-14%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#requirements)
[![libxposed](https://img.shields.io/badge/libxposed-API%20101%2B-6DB33F?style=flat-square&logo=android&logoColor=white)](https://github.com/libxposed)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.4-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Release](https://img.shields.io/github/v/release/jichuo1/SplashScreenAdvanced?include_prereleases&style=flat-square&label=release)](https://github.com/jichuo1/SplashScreenAdvanced/releases)
[![Issues](https://img.shields.io/github/issues/jichuo1/SplashScreenAdvanced?style=flat-square)](https://github.com/jichuo1/SplashScreenAdvanced/issues)
[![Telegram](https://img.shields.io/badge/Telegram-Group-26A5E4?style=flat-square&logo=telegram&logoColor=white)](https://t.me/SplashScreenAdvanced)

[Features](#features) · [Requirements](#requirements) · [Usage](#usage) · [Build](#build) · [Feedback](#feedback) · [License](#origin--license)

</div>

> [!NOTE]
> This project is a modified version of [GSWXXN/RestoreSplashScreen](https://github.com/GSWXXN/RestoreSplashScreen) and is redistributed under AGPL-3.0. See [Origin & License](#origin--license).

---

## Features

Grouped by the module's settings pages. Most options hot-reload right after they are changed — no reboot needed.

<table>
<tr>
<td width="50%" valign="top">

#### Icon

- Force the native Splash Screen
- Splash icon follows the launcher / icon pack / Xiaomi large icons
- Ignore the icon an app adapts by itself (also fixes square corners)
- Hide the icon, draw rounded corners, shrink the icon, blurred backdrop, remove the stroke

</td>
<td width="50%" valign="top">

#### Background

- Color taken from the icon, Monet color extraction, or a custom color
- Light / dark / follow system, with per-app colors
- Ignore Xiaomi's forced dark background
- Remove app screenshots used as the background

</td>
</tr>
<tr>
<td width="50%" valign="top">

#### Display

- Global or per-app minimum duration
- Remove the bottom Branding Image
- Force show, force enable, and warm-start the splash screen
- Fully disable the Splash Screen

</td>
<td width="50%" valign="top">

#### Scope & Module

- Custom scope (exclude / only selected)
- Replace out-of-scope apps with a blank splash screen
- Back up and restore settings
- Hide the module's launcher icon, two-pane layout on large screens

</td>
</tr>
</table>

MIUI / HyperOS and ColorOS are handled by dedicated branches; other systems use the generic AOSP path.

### Settings UI

The UI and runtime use native Android Views and integrate [LumenCoacervationEngine](https://github.com/Meguvizarchic/LumenCoacervationEngine) `1.6.2` together with the Meguviz family ([MeguvizHook](https://github.com/Meguvizarchic/MeguvizHook), [DexMeguviz](https://github.com/Meguvizarchic/DexMeguviz), [MeguvizRef](https://github.com/Meguvizarchic/MeguvizRef), [MeguvizUI](https://github.com/Meguvizarchic/MeguvizUI), [MeguvizAndroid](https://github.com/Meguvizarchic/MeguvizAndroid), [MeguvizDrawable](https://github.com/Meguvizarchic/MeguvizDrawable), [MeguvizMemory](https://github.com/Meguvizarchic/MeguvizMemory)). Native Activities host the settings pages; engine surfaces style cards, the floating top capsule, the dock and dialogs. The engine's container morph controller drives secondary-page entry, closing, and predictive back, and its pager, accordion and text chain drive page switching and the expansion of dependent rows. Switches, checkboxes and text fields wear the engine's surfaces and drawables, sliders are the engine's own slider, and color gestures use native widgets and Canvas; the Meguviz libraries own Hook dispatch, QueryIR DEX resolution, view identity, drawables, window insets, managed memory domains and reflection.

The settings are five horizontal dock pages: Home (module status and scope), Icon, Background, Display and Module. Each page groups its rows under titled sections, and the search in the top capsule jumps straight to a single setting, switching page and highlighting the row.

| Page | Sections |
|:---|:---|
| Home | Scope |
| Icon | Shape & size · Icon source · Quality · Per-app rules |
| Background | Background color · Per-app rules · System compatibility |
| Display | Timing & visibility · Branding image · Compatibility & disable |
| Module | Appearance · Launcher & logs · Backup & restore · About · Updates · Open-source licenses |

The Module page's Appearance section provides soft light or advanced glass, classic or wallpaper-derived colors, a background image, and optional live backdrop sampling of this app window. The engine automatically falls back when advanced rendering fails and stores its material health state in the module app’s private storage.

The app UI and page state no longer use Compose, Miuix, Navigation 3, or Koin. Existing preference keys, application selection and saving, backup formats, and FairMemory restoration tokens remain compatible. Native saved state restores application lists and editing drafts, and the legacy `hyperx-compose` module has been removed from the build.

---

## Requirements

| Item | Description |
|:---|:---|
| **System** | Android 14 or later (`minSdk 34`) |
| **Framework** | Any framework implementing [libxposed](https://github.com/libxposed) **API 101**; **API 102** additionally supports hot reload |
| **Scope** | At least the **System UI** scope (`com.android.systemui`) must be enabled |
| **Adaptation** | Primarily covers MIUI / HyperOS and ColorOS; other ROMs use the generic path |

> [!NOTE]
> With an API 101-only framework, hooks and settings hot-update still work, but after the module APK is updated you need to restart System UI (or reboot the phone if the system framework scope is enabled). API 102 hot-reloads automatically, so a restart is usually unnecessary.

---

## Usage

```mermaid
flowchart TD
  A[Install the module and activate it in the manager] --> B[Enable the System UI scope com.android.systemui]
  B --> C{Need force show, warm start<br>or full disable?}
  C -->|No| D[Restart System UI]
  C -->|Yes| E[Also enable the system framework scope android and reboot]
  D --> F[Open 「启动遮罩进化A」 and tune the options]
  E --> F
  F --> G[Most settings apply instantly; with API 102 module updates hot-reload too]
```

### Scope reference

| Feature | System UI | System framework | How it takes effect |
|:---|:---:|:---:|:---|
| Regular options (icon / background / duration / scope, etc.) | Required | — | Applies as soon as a setting is changed; with API 101, restart System UI after updating the module |
| Force show splash screen | Required | Required | Reboot |
| Warm-start splash screen | Required | Required | Requires "Force enable splash screen" as well, then reboot |
| Fully disable Splash Screen | — | Required | Reboot; once enabled, the other options in the module stop working |

> [!WARNING]
> Only try "Force enable splash screen" when the module is activated but has no effect at all. Do not enable it while the module works normally, otherwise a splash screen may appear in scenarios where it should not, or it may cover a background image the app sets by itself.

> [!TIP]
> "Minimum duration" slows down app launches. Keep the default unless you really need it.

---

## Build

Requires **JDK 21** and **Android SDK Platform 37.2**.

```bash
git clone https://github.com/jichuo1/SplashScreenAdvanced.git
cd SplashScreenAdvanced
./gradlew :app:assembleDebug
```

| Artifact | Command / Entry point |
|:---|:---|
| Debug APK | `./gradlew :app:assembleDebug` |
| Alpha pre-release | Push to `main`, or run [alpha-release](.github/workflows/alpha-release.yml) manually |
| Stable release | [stable-release](.github/workflows/stable-release.yml) |

Release signing uses GitHub Environment Secrets — never put the keystore in the repository. Steps are in [release-signing](.github/release-signing/README.md).

---

## Feedback

For questions and general discussion, join the [Telegram group](https://t.me/SplashScreenAdvanced). When reporting a bug, please include the information below so it can be followed up.

Check the [Releases](https://github.com/jichuo1/SplashScreenAdvanced/releases) page first to confirm you are on the latest version, then open an [Issue](https://github.com/jichuo1/SplashScreenAdvanced/issues) with:

1. Android version, ROM and its version number
2. Xposed framework name and version (API 101 or 102)
3. Steps to reproduce, and whether the system framework scope is enabled
4. Module log and framework log: turn on "Enable log" in the settings, then reproduce (logging turns itself off after 24 hours)

Please strip account names, paths and other irrelevant private data from the logs before uploading.

---

## Origin & License

This project is based on [GSWXXN/RestoreSplashScreen](https://github.com/GSWXXN/RestoreSplashScreen) by GSWXXN. Both the original work and this repository are licensed under the [GNU Affero General Public License v3.0](LICENSE).

Main changes compared to upstream:

- Module package name and project identity changed to `com.SplashScreenAdvanced.xposedmodule`
- Exception isolation in the hook layer, reflection caches, memory and thread-safety fixes
- Settings UI reorganized into horizontal dock pages and rebuilt on the Lumen engine and the Meguviz family; icon loading, start-up and page switching optimized
- Release pipeline moved to GitHub Actions with Environment Secrets signing

The original author's personal branding assets, community links and donation information have been removed, as they point to the original author rather than to this project.

## Credits

| Project | Description |
|:---|:---|
| [GSWXXN/RestoreSplashScreen](https://github.com/GSWXXN/RestoreSplashScreen) | Upstream project |
| [libxposed](https://github.com/libxposed) | Module API and services |
| [LumenCoacervationEngine](https://github.com/Meguvizarchic/LumenCoacervationEngine) | UI materials, floating bars, pager and controls |
| [MeguvizRef](https://github.com/Meguvizarchic/MeguvizRef) | Runtime reflection and member resolution |
| [MeguvizUI](https://github.com/Meguvizarchic/MeguvizUI) | Native View identity and lifecycle |
| [MeguvizAndroid](https://github.com/Meguvizarchic/MeguvizAndroid) | Window sessions, insets and frame scheduling |
| [MeguvizDrawable](https://github.com/Meguvizarchic/MeguvizDrawable) | Drawable ownership, FlightCache, and release |
| [MeguvizHook](https://github.com/Meguvizarchic/MeguvizHook) | Hook dispatch and libxposed API 101/102 dual-backend hot reload |
| [DexMeguviz](https://github.com/Meguvizarchic/DexMeguviz) | QueryIR host DEX class lookup |
| [MeguvizMemory](https://github.com/Meguvizarchic/MeguvizMemory) | Managed memory domains, pressure observer, and fair-memory coordination |
| [ncnn](https://github.com/Tencent/ncnn) | Super-resolution inference for the quality enhancement |
| [waifu2x-ncnn-vulkan](https://github.com/nihui/waifu2x-ncnn-vulkan) | Super-resolution model (from waifu2x) |
| [Hide My Applist](https://github.com/Dr-TSNG/Hide-My-Applist) | App list retrieval approach |
| [MiuiHome_R](https://github.com/qqlittleice/MiuiHome_R) | Backup & restore logic reference |
| [MIUINativeNotifyIcon](https://github.com/fankes/MIUINativeNotifyIcon) | Open-source reference |
| [YukiHookAPI](https://github.com/fankes/YukiHookAPI) | Open-source reference |

<div align="center">

<br>

**[AGPL-3.0](LICENSE)** · [Issues](https://github.com/jichuo1/SplashScreenAdvanced/issues) · [Releases](https://github.com/jichuo1/SplashScreenAdvanced/releases)

<sub>Thanks to the original author GSWXXN, and to everyone who reported issues and helped with testing.</sub>

</div>
