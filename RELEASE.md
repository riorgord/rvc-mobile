# RELEASE 发布检查清单(RVC Mobile)

> 本文档是**发布前逐项核对清单**(C 类),不是使用说明(见 README.md)。
> 状态:**1.0.0-rc3（最终 APK 已构建、K50U 覆盖安装/基础回归/用户微信验收通过；发布草稿已准备，待正式发布）**
> 2026-12-23 更新：文档已切换到 RC3 口径——旧 root hook（`voicechange_hook_replacer`）/ LSPosed 侧栏（`com.rvc.sidebar`）/ 旧 HAL 已退役并从 App 源码与 assets 移除；当前唯一机架为官方 Shizuku Root 虚拟麦；设置页已清理旧「机架模式」与「探测 Shizuku Root 音频路由」入口。
> 最终 RC3 APK 已于 2026-12-23 构建并覆盖安装到 K50U；下面未勾选项为正式发布前仍需补测/确认的项。

## 1. 版本与构建

- [x] `android/app/build.gradle.kts`:versionCode / versionName 与本次发布一致
  - 当前：versionCode **11**,versionName **`1.0.0-rc3`**
  - 规则：versionCode 单调递增；versionName 使用标准 RC 形式 `1.0.0-rcN`
- [x] 设置页「关于」显示的版本号从 PackageManager 动态读取（不硬编码，随 build.gradle 变化）；实机设置页显示 `版本 1.0.0-rc3`
- [x] 旧机架源码/资产已从工作区移除：`voicechange-hook/`、`sidebar_lsposed/`、`assets/voicechange_hook_replacer.zip`、`assets/rvc_sidebar.apk`；`assets/` 只剩 `testdata/`
- [x] 完成最终 RC3 `gradlew clean :app:assembleRelease` 构建并回填 APK 大小 / SHA256
  - 最终 RC3（2026-12-23 11:10:38）：**81,218,031 bytes** / SHA256 **`52D5E3C6E8F1AF7B44823B86BC1170D5C551334A81B3080A93B315A754B7CD12`**
  - 准备期构建（非最终，2026-12-23 10:50:41）：81,218,603 bytes
  - 历史 RC2：81,900,281 bytes / SHA256 `d3e5eff8dc5b6125e9223d524ab87cfb0769078c22db0d6f0882e40699e3c46d`（不再适用）
- [x] 源码、资产删除、文档变更整理并提交入库（2026-12-23）

## 2. 签名

- [x] release keystore:位于仓库外,由 `android/keystore.properties` 指向(不入库)
- [x] `android/keystore.properties` 存在且被 gitignore(不入库)
- [x] 最终 RC3 APK 用 `apksigner verify --print-certs` 复验通过
  - 证书（RC3 复验）：CN=RVC Mobile, OU=dev, O=riorg, C=CN；SHA-256 `4112fec2bfbd152d9c5c2549092b887d8a8f69663e751acc5d3c22e957dfeca5`
- [x] 准备期 APK 已用同一签名 `adb install -r` 覆盖安装到 K50U 成功（2026-12-23；但当时版本号仍为 rc2/10）
- [x] 最终 RC3 APK（versionCode 10 → 11 / versionName `1.0.0-rc3`）覆盖安装验证通过，签名一致、App 数据/模型/角色保留（2026-12-23 11:11:18）

## 3. 许可与合规(开源发布前必查)

- [x] `LICENSE`(GPL-3.0)存在
- [x] `THIRD_PARTY_NOTICES.md` 覆盖全部运行依赖:
  - [x] Miuix(ui/preference/icons 0.9.3,Apache-2.0)（既有）
  - [x] activity-compose / lifecycle-viewmodel-compose / navigationevent-compose(AndroidX,Apache-2.0)（既有）
  - [x] Compose Multiplatform / Kotlin stdlib / numpy / Chaquopy / ONNX Runtime / LLVM libc++（既有）
  - [x] **官方 Shizuku 客户端库 `dev.rikka.shizuku:api/provider:13.1.5`（RikkaApps/Shizuku，Apache-2.0）** 与 `androidx.annotation:annotation:1.7.1`（2026-12-23 补入）
  - [x] Qualcomm QNN SDK 组件(QTI AI Stack License,对象码随应用分发条款)（既有条目）
  - [x] **不打包**任何设备镜像提取的 vendor 库
  - [x] RC3 不再打包 sidebar APK / voicechange hook zip（旧模块卸载清理由用户手工完成，见 README）
- [x] **模型授权红线**(不得进仓库/catalog):
  - [x] RVC 预训练底模(lj1995/VoiceConversionWebUI,仅研究用)→ 需自训底模才可二次分发
  - [x] 游戏厂音源 / CC-BY-NC / 未授权音源一律不收录
- [ ] 发布前最终检查仓库无敏感信息:keystore.properties / 签名文件 / 个人路径(检查 git 历史)

## 4. 分发物清单

| 产物 | 生成方式 | 说明 |
|---|---|---|
| APK(release) | `gradlew :app:assembleRelease` | 主分发物（RC3 唯一安装包） |
| shared.zip | `model-builder/build_shared.py` | 在线库下载 + SAF 导入;含 LICENSES/ |
| 角色包(zip) | `model-builder/build_role.py` | 转化脚本产出,本地导入 |
| catalog.json | 手动维护 | 在线索引;`devices` 表按 SoC 过滤 |

> RC3 **不再分发** `rvc_sidebar.apk`、`voicechange_hook_replacer.zip` 或任何旧 root hook / LSPosed 模块；它们只存在于历史 RC2。升级用户需按 README「从 RC2 升级 / 旧机架清理」手工移除旧模块并重启。

## 5. 发布前功能回归(真机 K50U 为当前基线)

- [x] **准备期真机验证（2026-12-22/23，非最终 RC3 APK）**：官方 Shizuku Root 模式（官方 13.5.2.r1028，helper `uid=0`）+ 本 App 虚拟麦，微信语音变声打通；用户反馈“吞字略好+好像降低了一丢丢/暂时先这样吧”（接受当前行为）
- [x] **准备期队列/复位验证**：目标录音状态监测 + 队列 cap 2 chunk（~0.74s）+ 空闲跳过 + 换段清队列/epoch；最后一次 3 段录音日志 `dropped=0`、`idleSkip=111`、`recStarts=3`、`recStops=3`、`epochDrop=3`、`queue=0`（采样/startInput）、`pollErr=0`；引擎 `py_ms_avg=302.2`、`py_ms_max=660.7`
- [x] **准备期设置页清理验证**：实机截图确认仅剩 Shizuku 服务、Shizuku 授权、后台运行设置、本机 SoC、关于；已无「机架模式」与「探测 Shizuku Root 音频路由」入口
- [x] 旧机架源码/资产从工作区移除；Manifest 不再声明旧 root hook/sidebar 所需组件/权限（顶部 `aapt2 dump badging` 验证：无 `MODIFY_AUDIO_SETTINGS`，新 `MODIFY_AUDIO_ROUTING` / `SYSTEM_ALERT_WINDOW` 存在）
- [x] **最终 RC3 APK 覆盖安装**：versionCode 10→11 / versionName `1.0.0-rc3` 成功，数据/模型/角色保留（`adb install -r` 2026-12-23 11:11:18）
- [x] **最终 APK 冷启动**：启动后默认停在「变声」tab；首页显示实时变声已关闭、通知栏面板已开启、目标微信、当前角色列表、版本 1.0.0-rc3 设置页
- [ ] 全新安装（清空数据）回归
- [ ] 首次启动弹出一次「开启后台无限制」引导，关闭/去设置后重启不再弹（偏好 `vc_bg_guide_shown`）；设置页「后台运行设置」可再次进入
- [x] **最终 APK Shizuku 已授权/Root 准备就绪**：设置页显示官方 13.5.2.r1028 服务运行中、已授权；开启变声后 helper `START uid=0 pid=... sdk=31 perm=0`、`POLICY_REGISTERED rc=0`、`CAP_OPEN uid=10248`、`target ready uid=10248`、首页「Shizuku 虚拟麦已就绪 / 当前生效：微信」
- [ ] Shizuku 服务未运行/未授权/权限失败/非 Root/ADB 模式环境的拒绝与提示分支
- [x] **最终 APK 目标状态**：首页与通知显示「微信」为已选目标，打开变声后 `target active uid=10248`；设置页目标名单已选 1 个
- [ ] 目标应用多选、前台自动切换、自选名单排除本 App 的全流程
- [x] **最终 APK 通知栏悬浮面板**：常驻通知点击后 `FloatingOverlaySvc: panel shown by notification`，实拍面板正常显示（RVC 变声/角色列表/试听），最小化按钮 `panel hidden`；`FloatingOverlayService` 前台运行；实时变声关闭时面板服务仍保持（独立开关）
- [ ] `SYSTEM_ALERT_WINDOW` 未授权分支、面板开关重新授权/关闭流程
- [x] **最终 APK 实时变声开关启停**：开启后 helper/策略/目标就绪；关闭后日志 `EOF from app`、`CAP_LOOP_EXIT`、`CAP_STOP`、`POLICY_UNREGISTERED uid=10248`、`EXIT`，服务停止
- [x] 运行中 `force-stop`：App 与 helper 进程均退出（仅验证进程清理；目标原声听感未单独复测）
- [ ] 传输/引擎致命错误时释放策略、目标恢复原声、错误提示 + 异常通知
- [ ] 参数：改 key=12 重启变声后变调真实生效；改参数/切角色/切目标行为符合当前实现（最终 APK 未改参数）
- [ ] 角色包：导入（SAF）/ 切换 / 管理（重命名/删除）；模型包共享件状态/下载/SAF 导入/在线目录刷新（最终 APK 仅确认既有角色/模型列表显示）
- [x] **微信语音实测（最终 RC3 APK）**：2026-12-23 K50U + 官方 Shizuku Root + 目标微信，用户实际语音验收确认“**微信没问题**”；残余尾部延迟限制见 §6
- [ ] 后台/熄屏/来电：锁屏或切后台保持前台服务与常驻通知；按 MIUI 省电策略「无限制」+ 允许自启动 + 不划掉最近任务；如使用墓碑/NoActive 需放行
- [ ] 无 root / 无官方 Shizuku / ADB 模式环境：App 不得伪报可用或尝试 CVE/提权；给出当前基线不支持提示
- [ ] 卸载/恢复：关闭实时变声后目标 App 自动原声；系统卸载 App 不留下 RC3 创建的模块/系统文件（RC3 自身不写系统分区）
- [x] **RC2 → RC3 迁移/重启清理验证**：手机重启后 `/data/adb/modules` 为空、无 `com.rvc.sidebar`、无 `/data/system/rvc_sidebar_cache.json`、无 `rvc_vc_relay` 进程；官方 Shizuku `shizuku_server` 运行中；RC3 覆盖安装成功
- [ ] 调试页：仅版本号 5 连击进入（主界面不暴露测试入口）；测试按钮可用；日志滚动
- [ ] 主题：跟随系统明暗切换
- [x] 多设备口径确认：K50U 新机架已验证；K80 Pro / HyperOS 3 / KernelSU 新机架未验证，旧 RC2 验证不沿用

## 6. 已知限制（发布说明中声明）

- **机架范围**：当前仅支持官方 Shizuku **Root 模式** helper（`uid=0`）+ `MODIFY_AUDIO_ROUTING`。K50U / MIUI13 权限特殊，shell/ADB 模式（`uid=2000`）缺少 `MODIFY_AUDIO_ROUTING`，因此采用 Root 模式；据现有资料/历史研究探针，MIUI14 及以上部分机型的 ADB 模式才可能取得该权限（不能作通用承诺），**HyperOS 3（OS3）/ K80 Pro 的 ADB 模式测试尚未进行**。当前 helper 会拒绝非 root 身份、未接入 ADB 模式；不使用也不支持任何 Shizuku fork / CVE-2024-31317 / 自动提权。
- **设备基线**：新 Shizuku 虚拟麦机架只在 Redmi K50 Ultra（SM8475 / Android 12 / MIUI13 / Magisk）实测；K80 Pro / HyperOS 3.0.3 / KernelSU 及其他 ROM 未验证（Root 模式与 ADB 模式均未测试），旧 RC2 上 K80 Pro 的 root hook/侧栏验证不能沿用。
- **RC2 → RC3 迁移**：旧 root hook / LSPosed 侧栏 / 更早 HAL 模块与缓存不会由 RC3 自动清理，必须按 README 手工移除并**重启**后再使用；RC3 本身不写系统库、不装 root/LSPosed 模块。
- **延迟与尾音**：helper 引擎按 370ms 块处理 + Python 推理平均 ~302ms（最大 ~660ms），端到端固有尾部延迟约 0.67–1s；松开录音/`stopInput()` 之后才产出的尾字可能无法写回已关闭的目标录音，用户已接受为暂时行为（队列侧已做到短语音 `dropped=0` / `queue=0`，残余吞字不是队列丢弃）。
- **队列保护**：为防延迟无限累积，输出队列上限为 2 个 370ms chunk（约 0.74s）；空闲/非目标录音时丢弃引擎输出；目标录音启停切换时清队列并递增 epoch；若未来在长时间连续录音中消费持续慢于生产，仍可能触发最旧 chunk 丢弃保护。
- **HTP V69 限制**：V69 fp16 卷积系统性损坏（连 kernel=1 恒等卷积也 NaN），模型使用 fp32；熄屏降频 ~4.5x，长任务建议亮屏。
- **参数/模型限制**：变调 key 是半音单位；F0 提取器 fcpe/rmvpe 切换后需重启变声；预热门控/短录音静音为既有引擎行为；MIUI 强行停止应用后不能自动重启（需用户重新开启前台服务）。
- **Shizuku 依赖**：官方 Shizuku 服务未运行/未授权/Root 模式不可用时无法开启虚拟麦，必须由用户先在 Shizuku 中启动 Root 服务并授权；本 App 不内置 Shizuku，也不尝试替换/提权。
