<div align="center">

<img src="docs/logo.png" width="96" height="96" alt="SplashScreenAdvanced">

# SplashScreenAdvanced

**启动遮罩进化A**

自定义 Android 原生 Splash Screen 的 [libxposed](https://github.com/libxposed) 模块

<br>

**简体中文** · [English](README_EN.md)

<br>

[![License](https://img.shields.io/github/license/jichuo1/SplashScreenAdvanced?style=flat-square&color=a32d2a)](LICENSE)
[![Android](https://img.shields.io/badge/Android-12%2B-3DDC84?style=flat-square&logo=android&logoColor=white)](#要求)
[![libxposed](https://img.shields.io/badge/libxposed-API%20101%2B-6DB33F?style=flat-square&logo=android&logoColor=white)](https://github.com/libxposed)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.5-7F52FF?style=flat-square&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![Release](https://img.shields.io/github/v/release/jichuo1/SplashScreenAdvanced?include_prereleases&style=flat-square&label=release)](https://github.com/jichuo1/SplashScreenAdvanced/releases)
[![Issues](https://img.shields.io/github/issues/jichuo1/SplashScreenAdvanced?style=flat-square)](https://github.com/jichuo1/SplashScreenAdvanced/issues)
[![Telegram](https://img.shields.io/badge/Telegram-交流群-26A5E4?style=flat-square&logo=telegram&logoColor=white)](https://t.me/SplashScreenAdvanced)

[功能](#功能) · [要求](#要求) · [使用](#使用) · [构建](#构建) · [反馈](#反馈) · [许可](#出处与许可)

</div>

> [!NOTE]
> 本项目是 [GSWXXN/RestoreSplashScreen](https://github.com/GSWXXN/RestoreSplashScreen) 的修改版，以 AGPL-3.0 继续分发。详见 [出处与许可](#出处与许可)。

---

## 功能

设置界面是底栏 5 页的横向分页：首页（模块状态与作用域）、图标、背景、显示、模块；每页再按功能分成带标题的小组，顶部胶囊栏的搜索可直接定位到具体开关。改完多数选项会立刻热重载，不必重启。

| 页面 | 分组 |
|:---|:---|
| 首页 | 作用域 |
| 图标 | 形状与尺寸 · 图标来源 · 画质增强 · 按应用设置 |
| 背景 | 背景颜色 · 按应用设置 · 系统兼容 |
| 显示 | 时长与显示 · 底部品牌图 · 兼容与关闭 |
| 模块 | 界面外观 · 桌面与日志 · 备份与恢复 · 关于 · 更新 · 开放源代码许可 |

<table>
<tr>
<td width="50%" valign="top">

#### 图标

- 强制使用原生 Splash Screen
- 遮罩图标跟随桌面 / 图标包 / 小米大图标
- 忽略应用主动适配的图标（可解方角），修复 Android 16 QPR2+ / 17 非自适应图标白边与缩小
- 隐藏图标、绘制圆角、缩小、模糊底、移除小米运行期与已烘焙灰边
- 画质增强：GPU（AGSL）/ CPU 实时三档边缘定向超分抗锯齿（EEDI + 2× SSAA + FXAA + AMD CAS），以及离线 ncnn/Vulkan Waifu2x 超分缓存

</td>
<td width="50%" valign="top">

#### 背景

- 从图标取色、莫奈取色或自定义颜色
- 浅色 / 深色 / 跟随系统，可逐应用单独配色
- 忽略小米强制深色背景
- 移除应用截图当背景的情况

</td>
</tr>
<tr>
<td width="50%" valign="top">

#### 显示

- 全局或逐应用最小持续时长
- 移除底部 Branding Image
- 强制显示、强制开启、热启动遮罩
- 彻底关闭 Splash Screen

</td>
<td width="50%" valign="top">

#### 作用域与模块

- 自定义作用域（排除 / 仅选中）
- 作用域外可替换为空白遮罩
- 备份与恢复设置、应用内稳定 / 预览双渠道更新检查
- 隐藏模块桌面图标、大屏双栏布局、公平运行内存协调

</td>
</tr>
</table>

MIUI / HyperOS（含 HyperOS 4）与 ColorOS（含 ColorOS 17）走专门分支，其余系统走 AOSP 通用路径。

设置界面与运行时基于 [LumenCoacervationEngine](https://github.com/Meguvizarchic/LumenCoacervationEngine) `1.6.6` 与 Meguviz 家族（[MeguvizHook](https://github.com/Meguvizarchic/MeguvizHook) / `hook-dsl`、[DexMeguviz](https://github.com/Meguvizarchic/DexMeguviz)、[MeguvizRef](https://github.com/Meguvizarchic/MeguvizRef)、[MeguvizUI](https://github.com/Meguvizarchic/MeguvizUI)、[MeguvizAndroid](https://github.com/Meguvizarchic/MeguvizAndroid)、[MeguvizDrawable](https://github.com/Meguvizarchic/MeguvizDrawable)、[MeguvizMemory](https://github.com/Meguvizarchic/MeguvizMemory)）构建：材质、浮动顶底栏、分页与控件由引擎提供；Hook 调度与热重载、QueryIR DEX 查询、视图与 Drawable 生命周期、窗口 Insets、反射与公平内存域管理由 Meguviz 家族提供。

---

## 要求

| 项 | 说明 |
|:---|:---|
| **系统** | Android 12 – 18（`minSdk 31`，已适配 Android 17 并前瞻兼容 Android 18 / API 38） |
| **框架** | 实现 [libxposed](https://github.com/libxposed) **API 101** 的框架即可；**API 102** 额外支持热重载 |
| **作用域** | 至少勾选 **系统界面**（`com.android.systemui`） |
| **适配** | 重点覆盖 MIUI / HyperOS（含 HyperOS 4）、ColorOS（含 ColorOS 17）；其余 ROM 走 AOSP 通用路径 |

> [!NOTE]
> 框架只有 API 101 时，Hook 与设置热更新仍然可用，但模块 APK 更新后需要重启系统界面（勾了系统框架则重启手机）。API 102 会自动热重载，一般不必重启。

---

## 使用

```mermaid
flowchart TD
  A[安装模块并在管理器中激活] --> B[勾选系统界面 com.android.systemui]
  B --> C{要用强制显示、热启动<br>或彻底关闭？}
  C -->|否| D[重启系统界面]
  C -->|是| E[再勾选系统框架 android 并重启手机]
  D --> F[打开「启动遮罩进化A」调整选项]
  E --> F
  F --> G[多数设置立即生效；API 102 还可热重载模块更新]
```

### 作用域对照

| 功能 | 系统界面 | 系统框架 | 生效方式 |
|:---|:---:|:---:|:---|
| 图标 / 背景 / 时长 / 作用域等常规项 | 需要 | — | 改设置即时生效；API 101 下更新模块后需重启系统界面 |
| 强制显示遮罩 | 需要 | 需要 | 重启手机 |
| 热启动遮罩 | 需要 | 需要 | 须同时开启「强制开启启动遮罩」，并重启手机 |
| 彻底关闭 Splash Screen | — | 需要 | 重启手机；开启后模块内其余选项不再起作用 |

> [!WARNING]
> 「强制开启启动遮罩」只在模块已激活却完全不生效时再试。正常工作时不要打开，否则可能在不该出现的场景显示遮罩，或挡住应用自己设置的背景图。

> [!TIP]
> 「最小持续时长」会拖慢应用启动。没有明确需求就保持默认。

---

## 构建

需要 **JDK 25** 与 **Android SDK Platform 37.2**。

```bash
git clone https://github.com/jichuo1/SplashScreenAdvanced.git
cd SplashScreenAdvanced
./gradlew :app:assembleDebug
```

| 产物 | 命令 / 入口 |
|:---|:---|
| Debug APK | `./gradlew :app:assembleDebug` |
| Alpha 预发布 | 向 `main` 推送，或手动运行 [alpha-release](.github/workflows/alpha-release.yml) |
| Stable 发布 | [stable-release](.github/workflows/stable-release.yml) |

发布签名使用 GitHub Environment Secrets，密钥库不要放进仓库。步骤见 [release-signing](.github/release-signing/README.md)。

---

## 反馈

使用交流与问题讨论，欢迎加入 [Telegram 交流群](https://t.me/SplashScreenAdvanced)。提交 Bug 请按下方说明提供信息，方便跟进。

请先到 [Releases](https://github.com/jichuo1/SplashScreenAdvanced/releases) 确认已是最新版本，再提交 [Issue](https://github.com/jichuo1/SplashScreenAdvanced/issues)，并附上：

1. Android 版本、ROM 及版本号
2. Xposed 框架名称与版本（API 101 或 102）
3. 复现步骤，以及是否勾选了系统框架
4. 模块日志与框架日志：在设置中打开「启用日志」后复现（日志会在 24 小时后自动关闭）

日志里请去掉账号、路径等无关隐私后再上传。

---

## 出处与许可

本项目基于 [GSWXXN/RestoreSplashScreen](https://github.com/GSWXXN/RestoreSplashScreen)（作者 GSWXXN）修改而来。原作品与本仓库均以 [GNU Affero General Public License v3.0](LICENSE) 授权。

相对上游的主要变更包括：

- 模块包名与项目身份改为 `com.SplashScreenAdvanced.xposedmodule`
- Hook 层的异常隔离、反射缓存、QueryIR DEX 查找、内存与线程安全修复，以及 Android 16 QPR2+ / 17 / 18 适配
- 图标画质增强引擎（GPU AGSL / CPU 实时 EEDI + 2× SSAA + FXAA + AMD CAS 与离线 ncnn/Vulkan Waifu2x 超分缓存）及 HyperOS 4 烘焙描边剥离
- 设置界面重组为横向分页，改用 Lumen `1.6.6` 引擎与 Meguviz 家族重写；图标加载、设置页启动与切页优化
- 发布流水线改为 GitHub Actions + Environment Secrets 签名

原作者的个人品牌素材、社区链接与捐赠信息已移除，它们指向的是原作者本人而非本项目。

## 致谢

| 项目 | 说明 |
|:---|:---|
| [GSWXXN/RestoreSplashScreen](https://github.com/GSWXXN/RestoreSplashScreen) | 上游项目 |
| [libxposed](https://github.com/libxposed) | 模块 API 与服务 |
| [LumenCoacervationEngine](https://github.com/Meguvizarchic/LumenCoacervationEngine) | 界面材质、浮动顶底栏、分页与控件 |
| [MeguvizRef](https://github.com/Meguvizarchic/MeguvizRef) | 运行期反射与成员解析 |
| [MeguvizUI](https://github.com/Meguvizarchic/MeguvizUI) | 原生 View 的身份与生命周期 |
| [MeguvizAndroid](https://github.com/Meguvizarchic/MeguvizAndroid) | 窗口会话、Insets 与帧调度 |
| [MeguvizDrawable](https://github.com/Meguvizarchic/MeguvizDrawable) | Drawable 所有权、FlightCache 与释放 |
| [MeguvizHook](https://github.com/Meguvizarchic/MeguvizHook) | Hook DSL 统一封装与 libxposed API 101/102 双后端热重载 |
| [DexMeguviz](https://github.com/Meguvizarchic/DexMeguviz) | QueryIR 宿主 DEX 类查找 |
| [MeguvizMemory](https://github.com/Meguvizarchic/MeguvizMemory) | 受控内存域、内存预算观察与公平运行内存配合 |
| [ncnn](https://github.com/Tencent/ncnn) | 离线超分工厂的 Vulkan / CPU 推理引擎 |
| [waifu2x-ncnn-vulkan](https://github.com/nihui/waifu2x-ncnn-vulkan) | 超分模型（源自 waifu2x） |
| [Hide My Applist](https://github.com/Dr-TSNG/Hide-My-Applist) | 应用列表获取思路 |
| [MiuiHome_R](https://github.com/qqlittleice/MiuiHome_R) | 备份恢复逻辑参考 |
| [MIUINativeNotifyIcon](https://github.com/fankes/MIUINativeNotifyIcon) | 开源参考 |
| [YukiHookAPI](https://github.com/fankes/YukiHookAPI) | 开源参考 |

<div align="center">

<br>

**[AGPL-3.0](LICENSE)** · [Issues](https://github.com/jichuo1/SplashScreenAdvanced/issues) · [Releases](https://github.com/jichuo1/SplashScreenAdvanced/releases)

<sub>感谢原作者 GSWXXN，以及每一位提交 Issue 与参与测试的用户。</sub>

</div>
