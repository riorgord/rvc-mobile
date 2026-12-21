# RVC Mobile

自研 RVC 实时变声引擎(Android)。通过 Magisk/KernelSU 注入小米音频变声处理库并替换原版变声线路，App 内加载角色包（RVC 模型）实时变声，可作用于微信/QQ/游戏等使用系统变声的应用。

> 状态:1.0.0-rc2（RC2，兼容新版小米安全中心，待正式发布）。当前仓库为 App 工程 + 模型打包脚本，不包含任何未授权音源。

## 致谢

- 感谢**蓝色大肥鱼(DeepSeek)**的辛勤付出(本项目大量代码与调试工作由其协助完成)。
- RVC 推理/训练代码来自 RVC-Project(Retrieval-based-Voice-Conversion-WebUI,MIT),完整第三方许可见 `THIRD_PARTY_NOTICES.md`。

## 特性

- 小米音频变声注入模块 `voicechange_hook_replacer`（5 个系统变声库替换 + `rvc_vc_relay` 开机自启；APK assets 内置）
- 小米游戏加速侧栏注入变声（LSPosed 模块 `com.rvc.sidebar`；动态捕获面板布局，不依赖安全中心混淆类名；APK assets 内置，设置页「安装 / 更新侧栏模块」一键 root 安装/更新；启用与作用域 `com.miui.securitycenter` 需在 LSPosed 中操作）
- 实时 RVC 流式推理（QNN/HTP NPU 加速）
- F0 音高提取器可选：快速（FCPE）/ 标准（RMVPE）；支持亮度/高频补偿（0~100）
- 目标应用选择与前台识别：按前台应用自动切换生效目标，首页与常驻通知显示「当前生效：<应用名>」
- 触发线路：YouMe（`magicVoiceInfo`）/ 旧 C++ ABI（`switch=on;mode=men`），共用同一 RVC 引擎
- 支持手机端 App 内「完全卸载 / 恢复原版变声」（无需 adb）：停止变声并复位触发参数、移除侧栏 LSPosed 模块与注入模块、删除侧栏缓存，并提示重启恢复原版系统变声库（前台服务 + 常驻通知；首次启动引导将省电策略设为「无限制」）
- 引擎致命失败时自动停止服务、清除系统触发并回退原声，同时展示错误 + 异常通知
- 角色包：单 zip 导入/导出，本地管理
- 共享件（hubert/rmvpe/fcpe/df3r + periphery）首启在线下载，支持抱脸/魔塔双镜像
- catalog.json 在线索引：按设备 SoC 自动过滤可用资源

## 设备兼容性与安装拦截

> 两个维度分开看：catalog 的 `devices` 表 = **NPU 推理支持**（哪些 SoC 有编译好的共享件）；下表 = **注入模块安装门槛**（系统环境是否符合新替换线路）。两者都满足才能完整使用。

### 已验证基线（开发机实测）

| 项目 | K50 Ultra 基线 | K80 Pro 基线 |
|---|---|---|
| 机型 | Redmi K50 Ultra（22081212C） | Redmi K80 Pro（24122RKC7C） |
| SoC / NPU | SM8475（骁龙 8+ Gen 1）/ QNN HTP V69 | SM8750（骁龙 8 Elite）/ QNN HTP V79 |
| 系统 | Android 12（SDK 31）/ MIUI 13 | HyperOS 3.0.3（Android 16） |
| Root | Magisk | KernelSU |
| 目标库 | 存在 5 个小米变声目标路径之一（`libvoicechange` / `libXiaoMiMagicVoice` / `libYouMeMagicVoiceEngine`，位于 `system/lib64` 与 `system_ext/lib64`） | 同左 |

> 新注入模块不再依赖 `audio.primary.*.so`、音频 HAL 代际（Legacy/HIDL/AIDL）或内核后缀；旧 HAL 桥接（`audio.primary.rvc.so` / 24681）已从 App 退役。

### 安装拦截策略（App 内保守判定）

点击「安装 / 更新变声注入模块」时按以下顺序判定，不满足条件会弹窗拦截：

| 档位 | 判定条件 | 表现 |
|---|---|---|
| 🟢 放行 | Magisk + 小米目标变声库存在 + Android 12 | 直接安装 |
| 🟡 风险确认 | KernelSU 环境；或 Android 非 12 / 非 MIUI13 基线 | 弹窗 + 10 秒倒计时 + 勾选「我已阅读并理解上述风险」后放行 |
| 🔴 拦截 | 未获得 root 授权；或 5 个目标变声库均不存在 | 仅「退出」，不可跳过 |

> K80 Pro（HyperOS 3.0.3 + KernelSU）已验证可用；App 当前保守策略仍将 KernelSU 以及非 Android 12 / 非 MIUI13 环境列为黄档确认，其他未验证的 HyperOS/KernelSU 组合安装前仍需确认。小米目标变声库缺失时模块无法生效，直接拦截。

### 权限与后台保活

- `MODIFY_AUDIO_SETTINGS`：写入系统变声触发参数（必需）。
- `POST_NOTIFICATIONS`：前台服务常驻通知与引擎异常通知；Android 13+ 需用户授权通知权限。
- `PACKAGE_USAGE_STATS`：读取前台应用事件，用于按目标 App 自动切换生效变声；有 root 时由 App 自动执行 appops 授权。
- `RECORD_AUDIO`：试听/隐藏调试页的实时录音测试与麦克风前台服务。
- `MANAGE_EXTERNAL_STORAGE` / 网络：角色包、共享件与在线目录。
- 首次启动会弹出一次「开启后台无限制」引导（应用信息 → 省电策略 → 无限制；部分系统还需允许自启动）；之后可在设置页「后台运行设置」再次进入应用详情。
- 若安装了墓碑 / NoActive 等第三方冻结工具，请将 RVC Mobile 加入白名单放行；省电策略设为「无限制」不能替代白名单，否则变声引擎可能卡在启动中。
- 保活：前台服务常驻通知；使用 MIUI「无限制」并避免从最近任务划掉 RVC Mobile（不拆进程、不使用透明悬浮窗/Activity）。

### 卸载 / 恢复原版变声（手机端操作，无需 adb）

产品由两部分组成：`com.rvc.app`（RVC Mobile）与 `com.rvc.sidebar`（侧栏 LSPosed 模块 APK，独立安装），系统侧还有 Magisk/KernelSU 注入模块 `voicechange_hook_replacer`。Android 在系统设置里卸载 App 时不会执行 App 清理逻辑，所以请先在 RVC Mobile 内清理系统组件：

1. 打开 RVC Mobile → **设置** → **恢复原版 / 卸载** → **完全卸载 / 恢复原版变声** → **确认清理**。
2. App 会自动执行（需 root 授权）：
   - 停止变声/试听，复位系统触发参数；
   - 卸载侧栏 LSPosed 模块 `com.rvc.sidebar`（失败时会提示到系统设置手动卸载）；
   - 运行注入模块 `uninstall.sh` 清理中继进程/socket/运行目录，并写入 `remove` 标记（Magisk/KernelSU 重启时移除模块并恢复原版系统库）；
   - 删除 `/data/system/rvc_sidebar_cache.json`，并禁止清理后再次回写缓存。
3. 点 **立即重启**。重启后原版系统变声库恢复，注入模块目录与缓存消失；侧栏模块已卸载，LSPosed 不再加载它。
4. 重启后到系统设置正常卸载 **RVC Mobile**（`com.rvc.app`）；其私有数据/角色/模型随系统卸载一起清除。

> 说明：
> - 如果已经直接卸载了 RVC Mobile：仍需在 Magisk/KernelSU 管理器里移除 `Xiaomi VoiceChange Hook Replacer`（或 `voicechange_hook_replacer`）并重启，并在系统设置卸载 `com.rvc.sidebar`；侧栏缓存在 root 文件管理器删除 `/data/system/rvc_sidebar_cache.json`（新版模块的 `uninstall.sh` 也会自动删）。LSPosed 管理器里若残留已卸载模块的条目，关闭/清除该模块作用域即可。
> - 重启前不要重新打开变声功能；清理后 App 已标记完成，不会再重建侧栏缓存。
> - 本流程无需 adb、无需电脑；需要手机已 root（Magisk 或 KernelSU）。

### NPU 共享件支持(按 SoC 过滤)

| SoC | soc_id | HTP 版本 | 设备示例 | 状态 |
|---|---|---|---|---|
| sm8475 | 42 | V69 | 骁龙 8+ Gen 1 | ✅ 已实测(K50U) |
| sm8450 | 36 | V69 | 骁龙 8 Gen 1 | ⚠ 配置模板，未编译/未实测 |
| sm8550 | 43 | V73 | 骁龙 8 Gen 2 | ⚠ 配置模板，未编译/未实测 |
| sm8650 | 57 | V75 | 骁龙 8 Gen 3 | ⚠ 配置模板，未编译/未实测 |
| sm8750 | 69 | V79 | 骁龙 8 Elite | ✅ 已实测(K80 Pro / HyperOS + KernelSU) |
| sm8850 | 87 | V81 | 骁龙 8 Elite Gen 5 | ⚠ 配置模板，未编译/未实测 |

## 仓库结构

```
android/                 Android App 工程
  app/src/main/assets/     APK 内置资源(testdata / voicechange_hook_replacer.zip / rvc_sidebar.apk)
  app/src/main/jniLibs/    QNN/HTP 运行库(含 V69~V81 skel/stub 等)
  app/src/main/java/...    Kotlin 源码
model-builder/            RVC 模型转换/打包工具
  build_shared.py          shared.zip 打包脚本(含 LICENSES)
  convert.py               ONNX -> QNN DLC 转换
  shared_src/              共享件源文件(不入库,gitignore)
  LICENSES/               许可证文本(随 shared.zip 分发)
sidebar_lsposed/          LSPosed 侧栏模块源码(构建后作为 assets/rvc_sidebar.apk 打包)
voicechange-hook/         变声注入模块源码(Magisk/KernelSU;打包为 voicechange_hook_replacer.zip)
LICENSE                   App 代码许可证(GPL-3.0)
THIRD_PARTY_NOTICES.md    第三方组件与许可声明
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
- 角色包:仅收录有明确授权/版权干净的模型。

## 红线

- 不收录、不传播任何未经授权的音源训练和编译好的模型
