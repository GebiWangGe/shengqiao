<div align="center">

# 小米声桥 (ShengQiao)

**声桥 · 文本同步**可以把每通录音的总结和转写按月保存到自己的 WebDAV，也可以同时备份录音。

[![License](https://img.shields.io/badge/license-Apache%202.0-blue.svg)](LICENSE)
[![Platform](https://img.shields.io/badge/platform-Android%2013%2B-green.svg)]()
[![Min%20SDK](https://img.shields.io/badge/min%20SDK-33-orange.svg)]()
[![Target%20SDK](https://img.shields.io/badge/target%20SDK-36-orange.svg)]()
[![CI](https://img.shields.io/github/actions/workflow/status/GebiWangGe/shengqiao/release.yml)](https://github.com/GebiWangGe/shengqiao/actions/workflows/release.yml)

Kotlin 原生 Android 应用，通过内置无线调试连接读取小米录音机和本地转写，
上传到任意 WebDAV 服务器，并按月归档一份 Markdown 到 Obsidian 仓库。

</div>

## 目录

- [背景](#背景)
- [按日期和关键词同步文本](#按日期和关键词同步文本)
- [合并上游 0.5.14](#合并上游-0514)
- [特性](#特性)
- [界面预览](#界面预览)
- [架构](#架构)
- [快速开始](#快速开始)
- [构建与签名](#构建与签名)
- [发布流程](#发布流程)
- [开发与测试](#开发与测试)
- [项目结构](#项目结构)
- [贡献](#贡献)
- [许可](#许可)

## 背景

小米录音机的转写文本在系统沙箱里，普通 APP 拿不到；每次新录音都要手动分享再上传到 NAS，
很麻烦。本项目通过用户授权的无线调试连接，以 shell 身份调用小米的本地备份接口，
批量拿到全部录音和转写，再通过 WebDAV 同步到你自己的服务器。

WebDAV 同步使用配置的目标地址。启用远程转写后，音频会发送到配置的转写服务。

## 按日期和关键词同步文本

在「设置」→「同步服务器」里配置。首次配置时，默认勾选「仅同步文本」，同步起始日期默认为手机当天。

1. **选择同步内容。** 勾选「仅同步文本」后，音频留在手机上。每通录音的总结和转写写入同一份 Markdown，默认位置为 `/obsidian/小米录音/YYYYMM/录音名.md`。只有总结或只有转写时也可同步，另一项生成后可在后续同步时补齐。需要备份音频时，取消勾选即可启用双目录输出。
2. **选择同步起始日期。** 批量和自动同步从所选日期开始，包含当天，按手机本地的录音创建日期判断。把起始日期往前调时，保存前会显示当前清单预计新增的录音数。
3. **填写关键词。** 标题命中任一排除词就跳过。标题或总结合计只需命中一个包含词，两栏都留空则接受符合日期和排除条件的录音。多个词可用中英文逗号、顿号或换行分隔。
4. **预览并保存。** 先刷新录音列表，再点「预览筛选结果」，可逐条看到命中、排除或等待文本的原因。核对后点「保存配置」。放宽关键词只对新录音自动生效；以前被旧规则挡住的录音，如果符合当前关键词，可以在详情页确认后单独补传。

例如，只想同步今天起涉及合同的工作通话，可以把起始日期设为今天，在「包含 · 总结关键词」填「合同」，在「排除 · 标题关键词」填需要跳过的联系人名。总结尚未生成时，这类录音会等待后续判断。

## 合并上游 0.5.14

本分支版本为 `0.5.14-text.3`，适用于 Android 13 及以上的 ARM64 手机。

- 在「设置」→「远程转写」中配置 MiniMax、阿里云百炼、硅基流动、Groq 或自定义 OpenAI 兼容接口。详情页可发起后台转写，长音频按服务限制处理，转写结果保存后优先于随后刷新的系统转写。
- 多段转写可通过按需下载的 CAM++ 离线声纹模型对齐说话人编号，减少跨段编号跳变。需要根据称呼或上下文判断编号对应的身份。
- 在详情页删除记录时，会清理该同步模式对应的远端文件；手机录音机中的原始文件继续保留。支持批量清理失效记录，后续刷新通过删除标记抑制未变化的记录重新出现。
- 扫描和首页加载采用流式解析与逐条读取，降低历史录音和长转写占用的内存。同步结果提示和远程索引写入也有改进。
- 首页操作按钮、转写配置和详情页更新了布局与状态展示。

远程转写会把音频发送到所配置的转写服务，请在使用前确认服务与账号。纯文本 WebDAV 同步继续由「同步服务器」中的选项控制。Markdown 保留 `shengqiao_id` 和录音来源字段，供现有 Mac 待办导入程序识别。

## 特性

- **自动发现录音与转写**：以 shell 身份调用小米本地备份（MiuiBackup）一次性获取录音列表、转写片段和摘要，读取原始音频文件。
- **内容身份 + 改名**：用实际文件 SHA-256 作为唯一标识，重命名后通过 WebDAV `MOVE` 改名而不重新上传；稳定 ID 保留同步记录。
- **WebDAV / NAS 同步**：支持 `Basic` 与 `Digest` 鉴权，HTTPS + 系统证书，可选 HTTP 出口；连接测试、错误诊断、失败重试。
- **音频备份模式的双目录输出**：主目录 `/shengqiao` 保存音频、文本 JSON、摘要和元数据；Obsidian 目录 `/obsidian/小米录音/YYYYMM/录音名.md` 按录音创建月份归档。
- **WebDAV 大小校验**使用原始字节数，兼容经代理传输时启用压缩的服务。
- **可断点恢复**：上传到临时名后再 `MOVE` 覆盖正式名；任务被系统杀掉后重启仍会补全。
- **三种外观模式**：跟随系统 / 深色 / 浅色；首页同步面板、详情页头部可滚动收展，并保留手动展开入口。
- **轻量定时自动同步**：可关闭；开启后系统约每小时调度，仅在非按流量计费的 Wi-Fi 且电量充足时检测，有增量才上传。
- **搜索 + 筛选**：按名称搜索、全部 / 待同步 / 已同步 / 失败筛选，离线也能用。
- **凭据加密**：WebDAV 账号密码使用 Android Keystore 加密后保存，不在 SharedPreferences 中明文出现。

## 界面预览

> 截图存放于 [docs/previews](docs/previews/)。

| 首页（浅色）                       | 首页（深色）                       | 详情 + 播放器                       |
| ---------------------------------- | ---------------------------------- | ---------------------------------- |
| ![](docs/previews/0.4.1/home-expanded.png) | ![](docs/previews/0.4.1/home-dark.png) | ![](docs/previews/0.4.1/detail-expanded.png) |

## 架构

```
Xiaomi Recorder App
        │
        │  声桥内置 ADB 客户端 → shell UID
        ▼
┌────────────────────────────┐
│  com.yuhuo.shengqiao.bridge │  IRecorderBridge
│  - exportMetadata()         │  → MiuiBackup feature=3
│  - openAudio(path)          │  → 本机 ADB 传输音频
│  - fileInfo(path)           │
└─────────────┬──────────────┘
              │
              ▼
┌────────────────────────────┐
│  MainActivity / UI          │  首页列表、搜索、筛选、详情、播放器
└─────────────┬──────────────┘
              │
              ▼
┌────────────────────────────┐
│  SyncService                │  扫描 + 优先级上传队列
│  AutoSyncJobService         │  JobScheduler 周期唤醒
└─────────────┬──────────────┘
              │
              ▼
┌────────────────────────────┐
│  WebDAV (okhttp3)           │  PUT → MOVE；Obsidian 目录另存 Markdown
└────────────────────────────┘
```

关键点：

- 读取服务通过 Binder 返回音频文件描述符；播放和同步直接读取原文件，不另存音频副本。
- 读取服务以独立 shell 进程运行。首次启动需要无线调试配对或电脑 USB；在服务存活期间，重开声桥时会自动恢复 Binder 连接。
- SQLite 记录每条录音、每个目的地（destination）的同步状态，互不串扰。
- 签名使用 APK Signature Scheme v3；升级可保证签名一致。

## 快速开始

> 前置条件：Android 13+ 的兼容小米手机、开发者选项中的无线调试和 WLAN，以及 WebDAV 服务。部分系统通知样式会隐藏配对通知操作，可临时切换为 Android 通知样式。

1. 按下方「构建与签名」生成并安装本仓库的 APK。定制版显示为「声桥 · 文本同步」，可与原版并存。
2. 打开「声桥 · 文本同步」→ 顶部「设置」→「同步服务器」，填写 WebDAV 地址 / 账号 / 密码。
   - 主同步目录默认 `/shengqiao`，Obsidian 转写目录默认 `/obsidian/小米录音`，都可改。
   - 点「测试连接」会先登录、创建目录、写读回、清理验证文件，全过才提示「连接成功」。
3. 首次使用在「设置」→「读取授权」中选择「首次配对」，在系统无线调试页面打开配对码窗口，展开声桥通知并输入配对码。返回声桥后点击「连接读取服务」。
4. 「刷新录音」会一次性把本地录音和转写导入并展示在首页。
5. 按上方说明保存日期和关键词，点「一键同步」上传符合规则的录音；需要定时处理时，在「设置」→「自动同步」开启。起始日期以前的录音也可以在详情页单独补传，当前关键词规则仍然生效。

读取服务运行期间，关闭无线调试或重新打开声桥不需要再次配对或启动。手机重启后需重新启动读取服务；也可在「读取授权」中查看电脑 USB 启动命令。

升级定制版时，安装包须使用与已安装版本相同的包名和签名。

## 构建与签名

### 本地调试

```bash
export ANDROID_HOME=/path/to/android-sdk
# Gradle 配置阶段需要这三个值。仅构建 debug 时可使用占位值。
export SHENGQIAO_STORE_PASSWORD=unused SHENGQIAO_KEY_ALIAS=unused SHENGQIAO_KEY_PASSWORD=unused
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
adb -s <serial> install -r app/build/outputs/apk/debug/app-debug.apk
```

### Release（生产签名）

密钥一旦发布就不能丢；建议先在本地生成并妥善备份。

```bash
# 1. 生成 keystore（默认密码 shengqiao2026，请改）
./tools/init-keystore.sh

# 2. 把密码写到 ~/.gradle/gradle.properties
cat >> ~/.gradle/gradle.properties <<EOF
SHENGQIAO_STORE_PASSWORD=...
SHENGQIAO_KEY_ALIAS=shengqiao
SHENGQIAO_KEY_PASSWORD=...
EOF

# 3. 构建
./tools/release.sh
# 产物在 app/build/outputs/apk/release/app-release.apk 和 app/build/outputs/bundle/release/app-release.aab
```

`tools/release.sh` 还会用 `apksigner verify` 检查签名，并打印 SHA-256。

## 发布流程

`.github/workflows/release.yml` 在推送 `v*` tag 时自动：

1. 在 Ubuntu + JDK 17 上装配 `assembleRelease` + `bundleRelease`。
2. 从 GitHub Secrets 读取 keystore 与密码进行 v3 签名。
3. 用 `apksigner verify` 校验。
4. 通过 `softprops/action-gh-release@v2` 把 APK + AAB 上传到对应 tag 的 GitHub Release。

发布新版本：

```bash
# 1. 提升版本
sed -i 's/versionName = ".*"/versionName = "x.y.z"/; s/versionCode = .*/versionCode = N/' app/build.gradle.kts

# 2. 提交、推 tag
git commit -am "Release x.y.z"
git push origin main
git tag vx.y.z && git push origin vx.y.z
```

需要在 GitHub 仓库配置这四个 Secrets（Settings → Secrets and variables → Actions）：

| Secret                          | 说明                                                |
| ------------------------------- | --------------------------------------------------- |
| `SHQ_RELEASE_KEYSTORE_BASE64`   | `base64 -i keystore/release.keystore \| tr -d '
'` |
| `SHQ_RELEASE_STORE_PASSWORD`    | keystore 密码                                        |
| `SHQ_RELEASE_KEY_ALIAS`         | 别名，默认 `shengqiao`                                |
| `SHQ_RELEASE_KEY_PASSWORD`      | 私钥密码                                             |

也可以用 `workflow_dispatch` 手动触发并指定 tag。

## 开发与测试

```bash
# JVM 单元测试
./gradlew :app:testDebugUnitTest

# 设备 / 模拟器集成测试（需要 emulator-5554 或 USB 手机）
./gradlew :app:assembleDebugAndroidTest
adb -s <serial> install -r app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb -s <serial> shell am instrument -w \
  -e class cn.shengqiao.sync.UiFlowTest,cn.shengqiao.sync.EngineDeviceTest \
  cn.shengqiao.sync.test/androidx.test.runner.AndroidJUnitRunner
```

记录的功能测试：

- 详情页固定头部 + 50k 字符完整预览、复制全文、播放控制。
- 三种外观模式与深色 / 浅色切换菜单。
- 首页 / 详情页的收展手势与手动展开。
- WebDAV 主目录 + Obsidian 双目录同步、改名 MOVE、中断重试覆盖。
- 优先级单条同步、自动同步让位手动、增量检测。

详见 [docs/TESTING.md](docs/TESTING.md)。

## 项目结构

```
.
├── app/                                # Android 应用
│   ├── src/main/java/com/yuhuo/shengqiao/
│   │   ├── MainActivity.kt             # 入口 UI
│   │   ├── data/                       # 录音、状态、设置、Trace
│   │   ├── sync/                       # 同步服务、调度、WebDAV、Obsidian
│   │   ├── bridge/                     # 内置 ADB 与 shell 读取桥
│   │   └── ui/                         # 播放器、面板、外观
│   ├── src/test/                       # JVM 单元测试
│   └── src/androidTest/                # 设备 / 模拟器集成测试
├── assets/brand/                       # Logo 与品牌资源
├── docs/                               # 用户文档与测试记录
├── tools/                              # 构建、签名、本地测试脚本
├── keystore/                            # 本地调试 keystore（不进版本）
├── .github/workflows/                  # GitHub Actions
└── LICENSE
```

## 贡献

欢迎提 issue / PR。建议先跑一遍 `./gradlew :app:testDebugUnitTest` 和 `app/src/androidTest` 里的功能测试。
提交前请确保 lint 0 error。

## 许可

[Apache License 2.0](LICENSE)

---

> 声明：本项目与小米 / 苹果 / Shizuku 官方无任何隶属关系；所有商标归各自所有者。
