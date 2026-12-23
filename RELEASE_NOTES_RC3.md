# RVC Mobile 1.0.0-rc3 发布与迁移说明（最终构建，待正式发布）

> **状态：最终 RC3 APK 已构建并在 K50U 覆盖安装、基础回归及用户微信语音验收通过（待正式发布）。** `versionCode 11 / 1.0.0-rc3`；APK 81,218,031 bytes / SHA256 `52D5E3C6E8F1AF7B44823B86BC1170D5C551334A81B3080A93B315A754B7CD12`（2026-12-23 11:10:38）。**RC2 → RC3 必须按 §2 手工清理旧模块并重启**；尚未完成的真机回归项见 `RELEASE.md`。

## 1. 这一版的核心变化

### 机架切换：旧 root hook / 侧栏退役，官方 Shizuku 虚拟麦成为唯一机架

- **移除**：RC2 的小米变声系统库替换模块（`voicechange_hook_replacer` / `rvc_vc_relay`）、5 个变声库替换资产、LSPosed 侧栏模块 `com.rvc.sidebar`、旧触发参数（`magicVoiceInfo` / YouMe / 旧 C++ ABI 触发通路）和 App 内的模块安装/完全卸载清理界面。
- **移除**：更早的旧 HAL 桥接/旧模块资产管理（此前已退役，RC3 仓库不再包含）。
- **新增/现用**：官方 Shizuku Root 模式虚拟麦机架：
  - 官方 Shizuku `newProcess()` 启动 APK 内 root helper（`ShizukuMicHelper`，要求 `uid=0`）；
  - helper 以目标 App UID 采集 48kHz 单声道 PCM16 经 `ShizukuMicTransport` 交给 App；
  - App 内 RVC 引擎实时变声后回写 helper；
  - helper 通过隐藏 `AudioPolicy` 为当前目标 UID 注册回环注入，把变声 PCM 写入目标 App 的录音链路；队列为空时写 -80dBFS 舒适噪声；
  - 服务停止或致命失败时释放策略注入，目标 App 自动恢复原声。
- **目标应用**：支持多选目标 App 名单，按前台应用自动切换注入目标；首页/通知显示当前生效应用。
- **前提**：手机已 root；官方 Shizuku 运行于 **Root 模式**且已授权本 App；helper 能取得 `MODIFY_AUDIO_ROUTING`。**为什么用 Root 模式**：K50U 基线是 MIUI13（Android 12），权限策略特殊，官方 Shizuku ADB/shell 模式（`uid=2000`）缺少 `MODIFY_AUDIO_ROUTING`、`registerAudioPolicy()` 会失败，因此采用 Root 模式（`uid=0` helper）。据现有资料/历史研究探针，MIUI14 及以上部分机型的 ADB 模式才可能取得该权限（不能视为通用承诺）；**HyperOS 3（OS3）/ K80 Pro 的 ADB 模式测试尚未进行**，当前 RC3 未接入 ADB 模式，也不使用任何 Shizuku fork 或 CVE-2024-31317 提权。

### 通知栏悬浮控制面板

- 新增 `FloatingOverlayService`：通过常驻通知打开/收起悬浮在游戏/应用上方的控制面板。
- 面板需要 `SYSTEM_ALERT_WINDOW`（显示在其他应用上层）权限；未授权时引导去系统设置。
- 悬浮面板与「实时变声」总开关相互独立，关闭变声不会自动移除面板通知。

### Shizuku 虚拟麦队列与录音状态复位

- 输出队列从旧的 1MB 无界积压改为最多 **2 个 370ms chunk（约 0.74s 单声道 PCM）**。
- 非目标 App 录音时跳过引擎输出，避免空闲期堆积。
- 每 30ms 监测系统活动录音配置，识别目标 App 录音开始/停止：
  - 开始/停止转换时清空输出队列并递增 `recordingEpoch`，中止旧的立体声 chunk 写入；
  - 只认目标 UID 的录音端口，并排除 helper 自己的采集端口。
- K50U 准备期验证（3 段微信语音）：`dropped=0`、`idleSkip=111`、`recStarts=3`、`recStops=3`、`epochDrop=3`、`queue=0`（采样/startInput）、`pollErr=0`；引擎 `py_ms_avg=302.2`、`py_ms_max=660.7`。
- 残余现象：引擎 370ms 分块 + Python 平均约 300ms（最大约 660ms）的固有管线延迟，使松手后尾字可能来不及写回已关闭的录音。用户反馈“吞字略好+好像降低了一丢丢”，并接受当前行为“暂时先这样吧”；这不是队列丢弃。

### 设置页清理

- 删除旧多机架时代残留的「机架模式」空壳入口（点击原来只刷新状态）。
- 删除开发调试入口「探测 Shizuku Root 音频路由」（底层 `ShizukuChassis.probe()` / ViewModel probe 方法仍保留为无 UI 的诊断代码）。
- 现在设置页保留：Shizuku 服务、Shizuku 授权、后台运行设置、本机 SoC、关于。
- 设置页实机截图已验证删除完成（2026-12-23）。

## 2. 从 RC2（或更早旧 root 方案）升级

**重要：RC3 不再包含旧模块的自动卸载入口。直接覆盖安装 RC3 不会清理手机里遗留的旧模块，必须先手工处理。**

1. 旧 RVC Mobile 中停止实时变声（如仍有旧面板也关闭）。
2. 卸载旧 LSPosed 侧栏模块 `com.rvc.sidebar`（系统设置/模块管理器），并在 LSPosed 管理器中停用或移除其作用域残留。
3. 在 Magisk / KernelSU 管理器中移除旧变声注入模块 `voicechange_hook_replacer`（显示名可能是 `Xiaomi VoiceChange Hook Replacer`）；如装过更早的旧 HAL 模块（`rvc_module.zip` / `audio.primary.*.so`）也一并移除。
4. 用 root 文件管理器删除 `/data/system/rvc_sidebar_cache.json`（如存在）。
5. **重启手机**，让旧模块的挂载/替换库彻底卸载、原版系统变声库恢复。（只删模块目录不重启时，旧挂载可能仍在内核中生效。）
6. 确认/安装官方 Shizuku（`moe.shizuku.privileged.api`），启动 **Root 模式**服务并授权 RVC Mobile。
7. 安装 RC3 APK，打开 App 确认设置页 Shizuku 服务/授权正常，再开启实时变声。

## 3. 卸载与恢复原声（RC3 自身）

RC3 不改系统库、不装 root/LSPosed 模块、不写系统触发参数，因此卸载无需清理系统分区：

1. 关闭 App 首页「实时变声」大开关 → 服务停止并释放 AudioPolicy 注入，目标 App 恢复原声。
2. 关闭通知栏悬浮面板开关和相关通知。
3. 系统设置卸载 **RVC Mobile**（`com.rvc.app`）。
4. 如需彻底退出 Shizuku，可卸载官方 Shizuku 或撤销本 App 的 Shizuku 授权。

## 4. 权限变化提示

- 新增/显式依赖：`MODIFY_AUDIO_ROUTING`（Root helper 注入所需，App 本身不直接路由）、`SYSTEM_ALERT_WINDOW`（悬浮面板）、`FOREGROUND_SERVICE_MICROPHONE` / `FOREGROUND_SERVICE_SPECIAL_USE`、`EXECUTE_PRIVATE_BINARY`（QNN unsigned PD）。
- RC3 Manifest 不再需要 `MODIFY_AUDIO_SETTINGS` 来写旧系统变声触发参数。
- 保留：`RECORD_AUDIO`（试听/调试等）、`PACKAGE_USAGE_STATS`（前台应用识别）、`POST_NOTIFICATIONS`、网络与存储相关权限。
- 首次启动后台运行引导、省电策略「无限制」、墓碑/NoActive 放行提示仍保留。

## 5. 当前支持边界与未验证项

- **已验证（2026-12-23 最终 RC3 APK）**：Redmi K50 Ultra（SM8475 / Android 12 / MIUI13 / Magisk）+ 官方 Shizuku 13.5.2.r1028 Root 模式。`versionCode 10 → 11 / versionName 1.0.0-rc3` 覆盖安装成功且数据/模型/角色保留，签名一致；设置页版本显示 `1.0.0-rc3` 且旧入口已清理；手机重启后 `/data/adb/modules` 为空、无 `com.rvc.sidebar`、无 `/data/system/rvc_sidebar_cache.json`、无旧 relay；实时变声开启后 helper `uid=0`/`POLICY_REGISTERED rc=0`/目标微信就绪，关闭后 `EOF`/`CAP_STOP`/`POLICY_UNREGISTERED`/`EXIT`；通知栏面板可弹出/最小化；运行中 force-stop 后 App/helper 进程退出。
- **最终 APK 用户微信验收（2026-12-23）**：K50U + 官方 Shizuku Root + 目标微信实际语音变声，用户确认“**微信没问题**”，听感/实际语音验收通过（残余尾部延迟限制见 §1/§6）。
- **准备期历史验证**：RC3 准备期 APK 已完成微信实际语音变声打通、队列复位 `dropped=0/queue=0` 与用户听感验收（残余尾部延迟见 §1）。
- **未验证**：K80 Pro（HyperOS 3.0.3 / KernelSU）或其他 ROM/SoC 的 RC3 新 Shizuku 机架（**Root 模式与 ADB 模式均未测试**，其中 OS3 / K80 Pro 的 ADB 模式测试尚未进行）；全新安装、无授权/非 Root/ADB 模式拒绝分支、传输/引擎致命错误提示、多目标切换、参数/角色导入管理、锁屏后台/来电等 `RELEASE.md` 未勾选项。K80 Pro 的旧 RC2 root hook/侧栏验证只属于历史版本，不能当作 RC3 已支持。
- **支持边界**：当前仅接入官方 Shizuku Root 模式 helper（`uid=0`）。MIUI13（K50U）shell/ADB 模式因权限特殊不可用；MIUI14+ 的 ADB 模式权限因 ROM 而异（n11tp MIUI14/A13 历史探针仅供参考，不构成通用承诺）；不使用任何非官方 Shizuku fork / CVE 提权。当前 helper 也拒绝非 root（`uid!=0`）身份。
- **正式发布前仍需完成**：`RELEASE.md` 中未勾选的回归项补测/确认（全新安装/卸载、未授权/失败分支、参数/角色管理、锁屏后台等）以及正式发布操作。

## 6. 已知限制摘要

- 残余尾部延迟/尾字丢失（见 §1）；队列超限时保留防无限累积的丢最旧 chunk 保护。
- 仅支持官方 Shizuku Root 模式；Shizuku 服务/授权/Root 模式不可用时无法开启虚拟麦，App 不自动提权、不内置 Shizuku。
- HTP V69 fp16 卷积不可用，模型为 fp32；熄屏降频约 4.5x，长任务建议亮屏。
- 变调 key 为半音单位；F0 提取器 fcpe/rmvpe 切换后需重启变声；MIUI 强行停止应用后不会自动重启服务。
- 升级用户若未按 §2 完成旧模块清理与重启，旧挂载可能残留；K50U 测试机已完成重启清理并确认旧模块/cache 清空。
