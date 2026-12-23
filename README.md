# RVC Mobile

自研 RVC 实时变声引擎（Android）。通过**官方 Shizuku Root 模式**拉起 root helper 提供虚拟麦克风，把目标应用（微信/QQ/游戏等）的录音替换为 RVC 实时变声结果，由 App 内加载角色包（RVC 模型）实时推理。

> 状态：**1.0.0-rc3（最终 APK 已构建、K50U 覆盖安装与基础回归完成，用户微信验收通过；待正式发布）**。当前唯一机架是官方 Shizuku 虚拟麦（需 Root 模式）；RC2 的旧 root 注入模块（`voicechange_hook_replacer`）与 LSPosed 侧栏（`com.rvc.sidebar`）已退役，不再随 App 分发。`android/app/build.gradle.kts` 已 bump 到 `versionCode 11 / 1.0.0-rc3`，最终 APK 已构建并覆盖安装到 K50U；完整回归勾选项见 `RELEASE.md`，升级与旧模块迁移见 [`RELEASE_NOTES_RC3.md`](./RELEASE_NOTES_RC3.md)。
> 当前仓库为 App 工程 + 模型打包脚本，不包含任何未授权音源。

## 致谢

- 感谢**蓝色大肥鱼(DeepSeek)**的辛勤付出(本项目大量代码与调试工作由其协助完成)。
- RVC 推理/训练代码来自 RVC-Project(Retrieval-based-Voice-Conversion-WebUI,MIT),完整第三方许可见 `THIRD_PARTY_NOTICES.md`。
- 官方 Shizuku 客户端库来自 RikkaApps/Shizuku(Apache-2.0)，虚拟麦 helper 由官方 Shizuku 的 `newProcess()` 拉起。

## 特性

- **Shizuku 虚拟麦机架**：官方 Shizuku Root 模式拉起 root helper（`uid=0`），按目标 App UID 创建 AudioPolicy 回环注入；helper 侧以目标 UID 采集 48kHz 单声道 PCM 交给 App，App 经 RVC 推理后回写目标 UID 的录音链路；空闲时写 -80dBFS 舒适噪声
- **目标应用选择与前台识别**：多选目标 App 名单，按前台应用自动切换生效目标，首页与常驻通知显示「当前生效：<应用名>」
- **通知栏悬浮控制面板**：`FloatingOverlayService` 提供通知栏常驻通知，点击在游戏/应用上方居中弹出/收起控制面板；需授予「显示在其他应用上层」权限，与实时变声开关独立
- **实时 RVC 流式推理**（QNN/HTP NPU 加速）
- **F0 音高提取器可选**：快速（FCPE）/ 标准（RMVPE）；支持亮度/高频补偿（0~100）
- **参数可调**：变调 key、rms、检索 index 比例、protect、F0 算法、亮度；参数在下次开启变声时生效
- **角色包**：单 zip 导入/导出，本地角色管理与切换
- **共享件与在线目录**：`shared.zip`（hubert/rmvpe/fcpe/df3r + periphery）首启/按需在线下载，支持抱脸/魔塔双镜像；`catalog.json` 在线索引按设备 SoC 过滤
- **异常处理**：引擎/传输致命失败或用户停止时自动释放目标 App 的虚拟麦注入，恢复原声，并展示错误 + 异常通知
- **后台运行引导**：首次启动引导将省电策略设为「无限制」；设置页「后台运行设置」可再次进入应用详情

## 设备兼容性与支持边界

### 当前唯一机架：官方 Shizuku 虚拟麦

当前版本只支持**官方 Shizuku + Root 模式**：

1. 手机已 root（Magisk/KernelSU，或其他可启动官方 Shizuku Root 服务的 root 环境）；
2. 已安装官方 Shizuku（`moe.shizuku.privileged.api`）并启动 **Root 模式**服务；
3. 本 App 已获 Shizuku 授权；helper 检查自身 `uid=0` 且具备音频路由所需权限。

已实测基线：

| 项目 | K50 Ultra 基线 |
|---|---|
| 机型 | Redmi K50 Ultra（22081212C） |
| SoC / NPU | SM8475（骁龙 8+ Gen 1）/ QNN HTP V69 |
| 系统 | Android 12（SDK 31）/ MIUI 13 |
| Root | Magisk |
| 机架验证 | 官方 Shizuku Root 模式（helper `uid=0`）+ 本 App 虚拟麦：2026-12-22/23 真机验证通过（微信语音变声、目标录音启停队列复位） |

其他设备状态：

- **K80 Pro（HyperOS 3.0.3 / Android 16 / KernelSU）的旧 RC2 root hook + 侧栏验证是历史结果，不适用于 RC3 新机架**；当前官方 Shizuku 虚拟麦机架在 K80 Pro / HyperOS 上的 **Root 模式与 ADB 模式都尚未测试**，发布前不要写成已支持。
- 其他未验证 ROM / KernelSU / HyperOS 环境按未验证处理，需要真机确认。

### Shizuku 支持边界

- **只使用官方 Shizuku**，不包含、不支持任何 Shizuku fork、CVE-2024-31317 提权或自动提权方案。
- 虚拟麦依赖 `MODIFY_AUDIO_ROUTING`，且当前 helper **要求 Root 模式（`uid=0`）**。
- **MIUI 13（Android 12，K50U 基线）权限特殊、无 root 不可用**：官方 Shizuku 的 ADB 模式（shell `uid=2000`）缺少 `MODIFY_AUDIO_ROUTING`，`registerAudioPolicy()` 会失败，因此 K50U 基线采用官方 Shizuku **Root 模式**。
- 据现有资料/历史研究探针，MIUI14 及以上的部分机型 ADB 模式才可能取得该权限（例如 Redmi Note 11T Pro MIUI14 / Android 13 探针曾拿到 `uid=2000` → `MODIFY_AUDIO_ROUTING=true` → `POLICY_OK`），但不能当作通用承诺；**HyperOS 3（OS3）/ K80 Pro 的 ADB 模式测试尚未进行**。当前 RC3 helper 明确要求 uid=0，**未接入 ADB 模式**，该探针仅作研究记录，不是产品支持承诺。
- 授权/服务/权限检查失败时，App 只提示继续使用官方 Shizuku Root 模式，不尝试 fork/CVE/自动提权。

### NPU 共享件支持（按 SoC 过滤，仅推理侧）

> 此表只表示 RVC 推理共享件/模型编译支持，不等同于新 Shizuku 虚拟麦机架在该设备已验证。

| SoC | soc_id | HTP 版本 | 设备示例 | 状态 |
|---|---|---|---|---|
| sm8475 | 42 | V69 | 骁龙 8+ Gen 1 | ✅ 已实测（K50U） |
| sm8450 | 36 | V69 | 骁龙 8 Gen 1 | ⚠ 配置模板，未编译/未实测 |
| sm8550 | 43 | V73 | 骁龙 8 Gen 2 | ⚠ 配置模板，未编译/未实测 |
| sm8650 | 57 | V75 | 骁龙 8 Gen 3 | ⚠ 配置模板，未编译/未实测 |
| sm8750 | 69 | V79 | 骁龙 8 Elite | ✅ 推理共享件曾在 K80 Pro 实测；新机架未验证 |
| sm8850 | 87 | V81 | 骁龙 8 Elite Gen 5 | ⚠ 配置模板，未编译/未实测 |

## 权限与后台保活

- `MODIFY_AUDIO_ROUTING`：虚拟麦注入所需音频路由权限；由官方 Shizuku Root helper 实际使用，App 本身不直接调用路由注入（Manifest 中声明供 helper/安装识别）。
- `RECORD_AUDIO`：角色试听/隐藏调试页的录音测试，以及前台服务麦克风相关声明；目标 App 的采集由 root helper 以目标 UID 完成。
- `SYSTEM_ALERT_WINDOW`：通知栏悬浮控制面板需要「显示在其他应用上层」权限，用户可在首页开关或系统设置授权。
- `PACKAGE_USAGE_STATS`：读取前台应用事件，用于按目标 App 自动切换生效变声；有 root 时由 App 自动执行 appops 授权。
- `POST_NOTIFICATIONS`：前台服务常驻通知与异常通知；Android 13+ 需用户授权通知权限。
- `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MICROPHONE` / `FOREGROUND_SERVICE_SPECIAL_USE`：实时变声前台服务与悬浮面板服务。
- `EXECUTE_PRIVATE_BINARY`：QNN 非签名 PD（unsigned PD）执行应用私有原生二进制需要。
- `MANAGE_EXTERNAL_STORAGE` / 网络：角色包、共享件与在线目录读写/下载。
- 首次启动会弹出一次「开启后台无限制」引导（应用信息 → 省电策略 → 无限制；部分系统还需允许自启动）；之后可在设置页「后台运行设置」再次进入应用详情。
- 若安装了墓碑 / NoActive 等第三方冻结工具，请将 RVC Mobile 加入白名单放行；省电策略设为「无限制」不能替代白名单，否则变声引擎可能卡在启动中。
- 保活：前台服务常驻通知；使用 MIUI「无限制」并避免从最近任务划掉 RVC Mobile。通知栏悬浮面板是显式的 `SYSTEM_ALERT_WINDOW` 悬浮窗，需单独授权，与实时变声开关互不强绑。

## 卸载 / 恢复原声（RC3）

RC3 不改系统库、不安装 Magisk/KernelSU 模块、不安装 LSPosed 模块，也不写系统变声触发参数，因此 App 自身不需要清理系统分区：

1. 在 RVC Mobile 关闭「实时变声」大开关（服务会停止、释放 AudioPolicy 注入、目标 App 自动恢复原声）；
2. 关闭通知栏悬浮面板开关并关闭相关通知；
3. 到系统设置正常卸载 **RVC Mobile**（`com.rvc.app`）；
4. 如需彻底移除 Shizuku，可在系统设置卸载官方 Shizuku 或撤销本 App 的 Shizuku 授权。

> 如果手机此前装过 RC2 或更早版本的 root hook / 侧栏 / HAL 模块，**必须先按下一节手动清理**；RC3 不再包含旧模块的卸载入口，也不会自动删除系统里遗留的旧模块。

## 从 RC2 升级 / 旧机架清理（重要）

RC2 的旧架构会在系统里留下 root 模块 / LSPosed 模块 / 缓存；RC3 已删除这些旧代码和安装/清理资产。直接覆盖安装 RC3 不会替用户清理它们，请在升级前（或至少在重启前）手工处理：

1. 先在旧 RVC Mobile 停止实时变声并关闭悬浮面板（若装有旧面板/侧栏）；
2. 卸载旧侧栏 LSPosed 模块 `com.rvc.sidebar`（系统设置中卸载对应 APK，并在 LSPosed 管理器中停用/移除作用域条目）；
3. 在 Magisk 或 KernelSU 管理器中移除旧的变声注入模块（如 `voicechange_hook_replacer` / `Xiaomi VoiceChange Hook Replacer`；更早装过旧 HAL 模块的也一并移除）；
4. 用 root 文件管理器删除旧缓存 `/data/system/rvc_sidebar_cache.json`（若存在）；
5. **重启手机**，确认旧模块挂载与替换库已卸载、原版系统变声库恢复；仅删除模块目录而不重启，旧挂载可能仍在运行；
6. 安装并打开官方 Shizuku，启动其 **Root 模式**服务并授权给 RVC Mobile；
7. 安装 RC3 APK，按设置页状态确认 Shizuku 服务/授权正常后再开启实时变声。

> 更早的旧 HAL 方案（`audio.primary.*.so` / `rvc_module.zip` / 24681 端口）早已退役；如系统仍有残留模块，同样在 root 管理器中移除并重启后再使用 RC3。

## 仓库结构

```
android/                 Android App 工程
  app/src/main/assets/     testdata 测试数据（不再内置 sidebar APK / voicechange hook zip）
  app/src/main/jniLibs/    QNN/HTP 运行库(含 V69~V81 skel/stub 等)
  app/src/main/java/...    Kotlin/Java 源码（含 shizuku/ helper、overlay/ 悬浮面板）
model-builder/            RVC 模型转换/打包工具
  build_shared.py          shared.zip 打包脚本(含 LICENSES)
  convert.py               ONNX -> QNN DLC 转换
  shared_src/              共享件源文件(不入库,gitignore)
  LICENSES/                许可证文本(随 shared.zip 分发)
native/                   QNN 原生封装源码（需自备 QNN SDK 头文件）
LICENSE                   App 代码许可证(GPL-3.0)
THIRD_PARTY_NOTICES.md    第三方组件与许可声明
RELEASE_NOTES_RC3.md      RC3 发布/迁移说明
```

## 构建

### 环境要求

| 依赖 | 版本 | 说明 |
|---|---|---|
| JDK | 17+ | 建议 JDK 21 |
| Android SDK | compileSdk 37 | ANDROID_HOME 指向 SDK |
| Gradle | 8.13 | 仓库自带 wrapper(`android/gradle/wrapper`) |
| AGP | 8.13 | 见 `android/settings.gradle.kts` |
| Chaquopy 构建 Python | 3.11 | 本地 Python,Chaquopy 17 用;构建前设 `RVC_BUILD_PYTHON=<python 绝对路径>`(如不设则走 PATH) |
| QNN SDK | 2.47+ | 仅 native 层编译需要头文件(见下) |

### 编译 QNN 头文件(仅 native/ 需要)

`native/qnn_include/`(QNN SDK 头文件)因 QTI 许可**不随本仓库分发**。构建 `libgsv_qnn.so` 前:

```bash
# 从你的 QNN SDK 安装目录拷贝头文件树
# SDK 解包后通常在 <sdk>/include/QNN/ 下
cp -r <qnn-sdk>/include/QNN/* native/qnn_include/
```

> 只编译 Android APK(不含 native 层改动)不需要这一步;`libgsv_qnn.so` 预编译产物随 `jniLibs/` 分发。

### 构建 APK

```bash
cd android
./gradlew clean :app:assembleDebug
# Release 构建(仓库不含签名配置,需自备 android/keystore.properties):
./gradlew clean :app:assembleRelease
# 注意:删除/变更 assets 里的大文件后必须 clean 重建,否则 APK 会虚胖
```

> RC3 版本已 bump 为 `versionCode 11 / 1.0.0-rc3`；最终发布 APK（81,218,031 bytes，SHA256 `52D5E3C6E8F1AF7B44823B86BC1170D5C551334A81B3080A93B315A754B7CD12`）已构建并在 K50U 覆盖安装验证；构建/签名/真机回归记录与剩余待测项见 `RELEASE.md`。

### 共享件打包

```bash
# 共享件源文件(model-builder/shared_src/)不入库,需从授权来源准备:
#   models/hubert_mix_def_t4800.bin / rmvpe / fcpe / df3r 等(见 THIRD_PARTY_NOTICES.md)
python model-builder/build_shared.py \
  --assets model-builder/shared_src \
  --out <staging> \
  --zip <output>/shared-v69-42.zip
```

## 在线目录(catalog)

- 索引文件:`catalog.json`(由在线共享仓库 `riorgord/rvc-mobile-share` 维护,不随本仓库分发)
- 镜像:抱脸 `riorgord/rvc-mobile-share`、魔塔 `rirogord/rvc-mobile-share`
- App 流程:拉取 catalog → 识别本机 SoC → 过滤可用 shared/roles → 下载 + SHA256 校验
- 当前 `roles` 为空:角色包只在获得干净授权/从零训练后才会收录

## 许可

- App 代码:**GPL-3.0**(见 `LICENSE`)
- 共享件:MIT + Apache-2.0 混合(详见 `THIRD_PARTY_NOTICES.md`)
- 官方 Shizuku 客户端库（`dev.rikka.shizuku:api/provider`）：Apache-2.0
- 角色包:仅收录有明确授权/版权干净的模型。

## 红线

- 不收录、不传播任何未经授权的音源训练和编译好的模型
