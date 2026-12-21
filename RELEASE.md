# RELEASE 发布检查清单(RVC Mobile)

> 本文档是**发布前逐项核对清单**(C 类),不是使用说明(见 README.md)。
> 状态:1.0.0-rc2(RC2,安全中心兼容修复,待发布)
> 2026-12-21 更新:RC2 版本号三件套已同步;侧栏采用「布局 inflate 动态锚点 + 旧构造器兜底」,K50U 旧安全中心 9.0.3(仅动态构建)与新版 10.5.2-260718.0.1(旧构造器失效、动态锚点命中 `com.miui.gamebooster.customview.y`)均真机注入通过;`rvc_sidebar.apk` 与 `voicechange_hook_replacer.zip` 已替换进 App assets,主 App release 已构建并校验（APK 内两份资产哈希一致）。

## 1. 版本与构建

- [x] `android/app/build.gradle.kts`:versionCode / versionName 与本次发布一致
  - 当前:versionCode 10,versionName 1.0.0-rc2
  - 规则:versionCode 单调递增;versionName 为标准 RC 形式 `1.0.0-rcN`;组件归属版本 `1.0.0-rcN-<组件自身版本>`（侧栏 `1.0.0-rc2-0.1.2`、hook `1.0.0-rc2-v0.3-bridge-m1`）
- [x] 设置页「关于」显示的版本号从 PackageManager 动态读取（不再硬编码，随 build.gradle 变化）
- [x] `gradlew :app:assembleRelease` 构建通过(签名见下)（2026-12-21；APK 81,900,281 bytes，SHA256 `d3e5eff8dc5b6125e9223d524ab87cfb0769078c22db0d6f0882e40699e3c46d`）

## 2. 签名

- [x] release keystore:位于仓库外,由 `android/keystore.properties` 指向(不入库)
- [x] `android/keystore.properties` 存在且被 gitignore(不入库)
- [x] 签名后 `apksigner verify --print-certs` 确认（CN=RVC Mobile；证书 SHA-256 `4112fec2bfbd152d9c5c2549092b887d8a8f69663e751acc5d3c22e957dfeca5`）
- [x] 升级安装(旧版本 → 新版本)签名一致,能覆盖安装（RC2 证书与 K50U 已装 1.0.0-rc1 完全一致；2026-12-21 已 `adb install -r` 覆盖安装成功，versionCode 9 → 10，versionName 1.0.0-rc2）

## 3. 许可与合规(开源发布前必查)

- [ ] `LICENSE`(GPL-3.0)存在
- [ ] `THIRD_PARTY_NOTICES.md` 覆盖全部运行依赖:
  - [ ] Miuix(ui/preference/icons 0.9.3,Apache-2.0)✅ 2026-09-28 已补
  - [ ] activity-compose / lifecycle-viewmodel-compose / navigationevent-compose(AndroidX,Apache-2.0)✅ 已补
  - [ ] Compose Multiplatform / Kotlin stdlib / numpy / Chaquopy / ONNX Runtime / LLVM libc++(既有条目)
  - [ ] Qualcomm QNN SDK 组件(QTI AI Stack License,对象码随应用分发条款)✅ 既有条目
  - [ ] **不打包**任何设备镜像提取的 vendor 库
- [ ] **模型授权红线**(不得进仓库/catalog):
  - [ ] RVC 预训练底模(lj1995/VoiceConversionWebUI,仅研究用)→ 需自训底模才可二次分发
  - [ ] 游戏厂音源 / CC-BY-NC / 未授权音源一律不收录
- [ ] 仓库无敏感信息:keystore.properties / 签名文件 / 个人路径(检查 git 历史)

## 4. 分发物清单

| 产物 | 生成方式 | 说明 |
|---|---|---|
| APK(release) | `gradlew :app:assembleRelease` | 主分发物 |
| shared.zip | `model-builder/build_shared.py` | 在线库下载 + SAF 导入;含 LICENSES/ |
| 角色包(zip) | `model-builder/build_role.py` | 转化脚本产出,本地导入 |
| 变声注入模块(voicechange_hook_replacer.zip) | APK assets 内置（源 `voicechange-hook/`） | Magisk/KernelSU 安装；替换小米变声库 + relay |
| 侧栏模块(rvc_sidebar.apk) | APK assets 内置（源 `sidebar_lsposed/` release） | `com.rvc.sidebar`；设置页「安装 / 更新侧栏模块」root 一键安装；LSPosed 启用与作用域需手动 |
| catalog.json | 手动维护 | 在线索引;`devices` 表按 SoC 过滤 |

## 5. 发布前功能回归(真机 K50U)

- [ ] 冷启动 → 默认停在「变声」tab
- [ ] 首次启动弹出一次「开启后台无限制」引导；关闭/去设置后重启不再弹（偏好 `vc_bg_guide_shown`）；设置页「后台运行设置」可再次进入应用详情
- [ ] 大开关：开启/关闭实时变声（注入替换线路前台服务）；旧 HAL 开关与文案已移除
- [ ] 参数：改 key=12 重启变声后变调真实生效（回归：此 bug 曾因硬编码参数）
- [ ] 改参数 → 服务自动停止 + 提示；切角色/切触发通路 → 自动停止 + 提示
- [ ] 引擎致命失败（如无效角色）：服务自动停止、清除系统触发参数、回退原声，首页显示错误并发出异常通知
- [ ] 角色：导入（SAF）/ 切换 / 管理（重命名/删除）
- [ ] 模型包：共享件状态 / 下载 / SAF 导入 / 在线角色库刷新
- [ ] 设置：安装/更新变声注入模块（红/黄/绿守卫 + 倒计时；APK 内置 `voicechange_hook_replacer.zip`）/ 后台运行设置 / SoC 选择 / 完全卸载恢复原版；关于页版本号动态一致
- [ ] 完全卸载/恢复原版：设置页入口 → 确认弹窗 → 停止变声+复位触发参数 → 卸载 `com.rvc.sidebar` → 注入模块 `uninstall.sh` + `remove` 标记 → 删除 `/data/system/rvc_sidebar_cache.json` 并禁止回写 → 结果弹窗/立即重启；重启后验证原版系统库恢复、模块目录与缓存消失、侧栏模块不再被 LSPosed 加载；随后系统设置卸载 RVC Mobile 清私有数据
- [ ] 卸载兜底：直接卸载 App 后按 README「卸载 / 恢复原版变声」手动移除注入模块/侧栏模块/缓存并重启（无需 adb）
- [ ] 1px 保活已彻底移除：无 `TinyKeepAliveActivity` / `TinyOverlayWindow` / `SYSTEM_ALERT_WINDOW` / `WAKE_LOCK` 及 UI 开关；APK manifest 不再声明相关权限/组件
- [ ] 调试页：仅版本号 5 连击进入（主界面不暴露测试入口）；测试按钮可用；日志滚动
- [ ] 主题：跟随系统明暗切换
- [ ] 后台/熄屏：前台服务 + 常驻通知；锁屏/切微信通话不中断（需手机解锁验证 + 省电策略「无限制」+ 允许自启动 + 不从最近任务划掉）
- [ ] 旧 HAL 退役回归：确认无旧 HAL 开关/端口 24681/`rvc_module.zip` 依赖；安装包内不再包含旧模块资产
- [x] LSP 侧边栏注入：`sidebar_lsposed` 已在 K50U 真机运行，5 项附加题及侧栏去首字头像真机验收通过（2026-12-19/20）
- [x] 安全中心跨版本兼容：K50U 安全中心 9.0.3 仅动态路径注入通过；新版 10.5.2-260718.0.1 上旧构造器未命中，布局 inflate 动态锚点命中 `com.miui.gamebooster.customview.y` 并注入「RVC 变声」页，一级界面与 K80 Pro 对齐（2026-12-21）
- [x] 版本三件套：App `1.0.0-rc2`(10) / 侧栏 `1.0.0-rc2-0.1.2`(4) / hook `1.0.0-rc2-v0.3-bridge-m1`(6)（2026-12-21）
- [x] RC2 资产与构建：`rvc_sidebar.apk`（versionCode 4 / `1.0.0-rc2-0.1.2`，SHA256 `b6cad21bbbcaefd9824144f00b0a94ec9a38a024b67cfe2b20bc1895d8b2389e`）与 `voicechange_hook_replacer.zip`（`version=1.0.0-rc2-v0.3-bridge-m1` / versionCode 6，SHA256 `53b358c22112ec54dfef838c6658e97e011c8bf640dc8fab62ee8a11b544372e`）已替换进 App assets；主 App release 构建成功，APK 内资产哈希与源资产一致（2026-12-21）
- [x] F0 快速/标准切换与亮度参数接通实时链路；目标应用切换后首页与通知显示生效应用名
- [x] K80 Pro / HyperOS 3.0.3 + KernelSU 交叉验证（已验证可用）
- [x] 签名覆盖安装确认：2026-12-21 已在 K50U 上 `adb install -r` 覆盖安装 RC2 成功（versionCode 9 → 10，versionName 1.0.0-rc2）

## 6. 已知限制（发布说明中声明）

- 已验证基线：K50U（MIUI13 / Android 12 / Magisk + 小米变声库；安全中心 9.0.3 与 10.5.2-260718.0.1）与 K80 Pro（HyperOS 3.0.3 / Android 16 / KernelSU + 小米变声库）；其他未验证的 KernelSU / HyperOS 环境仍走黄档确认
- 侧栏注入跨版本依赖安全中心布局资源名 `gb_voice_changer_window_layout_new` 动态捕获，旧构造器 `f0`/`C` 仅作兜底；其他安全中心/ROM 版本仍需真机确认
- 旧 HAL 机架（`audio.primary.*.so` 虚拟 HAL / `rvc_module.zip`）已退役并归档，不再描述为可用方案
- HTP V69：fp16 卷积全灭（htp-fp16-conv-broken），模型用 fp32
- 熄屏降频 ~4.5x，长任务建议亮屏
- 变调 key 是半音单位；f0 提取器 fcpe/rmvpe 切换后需重启变声（gf_ref 仅保留在调试页）
- 预热门控/短录音静音为既有行为；SIGSTOP→SIGCONT 恢复期静音问题后置；MIUI 强行停止应用后不能自动重启
- 系统设置直接卸载 App 不会触发清理：必须先走 App 内「完全卸载 / 恢复原版变声」，重启后再卸载 RVC Mobile；或按 README 手动清理
- 彻底卸载清理需要 root 授权；侧栏模块自动卸载失败时需到系统设置手动卸载 `com.rvc.sidebar`
- 完全卸载清理/重启回原版已在 K50U 真机验证通过（2026-12-19；清理期间曾出现 root 管理器 Magisk「面具」ANR，清理本身完成，重启后正常，后续可评估缓存写入/批量 su 优化）
- K80 Pro（HyperOS 3.0.3 + KernelSU）已验证可用；其他未验证的 KernelSU / HyperOS 环境仍按黄档确认
