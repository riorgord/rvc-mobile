# voicechange-hook — 小米变声钩子替身库模块(Magisk + KernelSU)

位置:本仓库 `voicechange-hook/`。
状态:**1.0.0-rc1-v0.3-bridge-m1**（组件自身版本 `v0.3-bridge-m1`） —— M0 替身库内建非阻塞 RVC2 桥接 + 独立 root 中继
`rvc_vc_relay`(AF_UNIX `/data/vendor/audio/vc_rvc.sock` ↔ TCP `127.0.0.1:24682`,
`--echo` 测试模式);无 App/无输出时回退逐字节透传。M1 已在 K50U 接入 RVC App
前台服务:VCTest 触发 → 替身桥 → relay → App EchoHandler → 回写 PCM 闭环 300 Hz 全段通过。
2026-12-16 v0.2 已有真机证据:旧 Vocoder + YouMe 两条通路透传不变调(300 Hz 全部 300.0 Hz)、模块回滚验证通过。
KernelSU 两种挂载路径仍待 KSU 设备验证。
源码在 `src/`,编译脚本 `src/build_so.sh`,主机自测 `tests/host_test.sh`。

> 开源仓库只收录源码、测试、模块脚本/payload 与打包脚本；真机实验记录/录音/原厂备份（`device/`，约 315MB）和反汇编取证资料（`re/`）不随仓库分发。

## 1. 模块做什么

只替换 audioserver 变声链路里"被调到的处理库"(5 个目标路径),不碰钩子主体
`libaudioflingerimpl.so` / `libaudioflinger.so`、不碰 HAL、不改系统属性。

| 目标路径 | 内容 | 覆盖 |
|---|---|---|
| `/system/lib64/libvoicechange.so` | 变声器(fat:老 C++ class 11 方法 + 新 C6) | MIUI13/14、HyperOS1 老路径 |
| `/system/lib64/libXiaoMiMagicVoice.so` | YouMe 引擎替身(5 符号+虚表) | 同上 |
| `/system_ext/lib64/libvoicechange.so` | 同上 fat 库 | HyperOS1~4 |
| `/system_ext/lib64/libXiaoMiMagicVoice.so` | YouMe 引擎替身 | A14~A16 采样 |
| `/system_ext/lib64/libYouMeMagicVoiceEngine.so` | 同一 YouMe 替身(新文件名) | HyperOS4 / A17 |

ABI 契约、红线(新库放老路径会让 audioserver 起不来;老库放 OS4 路径则静默失效)、
符号清单见 `module/PAYLOAD.md`。

## 2. 双 root 方案(Magisk / KernelSU)的设计

官方文档依据(2026-12 查):
- KernelSU 模块指南 <https://kernelsu.org/zh_CN/guide/module.html>
- KernelSU 与 Magisk 差异 <https://kernelsu.org/zh_CN/guide/difference-with-magisk.html>
- KernelSU 元模块(metamodule) <https://kernelsu.org/zh_CN/guide/metamodule.html>
- Magisk 模块指南 <https://topjohnwu.github.io/Magisk/guides.html>

### 同一份 zip 两边通用

- `module.prop` 格式、`post-fs-data.sh`/`service.sh` 阶段、`sepolicy.rule`、BusyBox 同源(ash
  standalone)两边一致;环境变量 `$KSU`(KSU 下 true)用来分流。
- **不用 Magisk 专属东西**:不调 `magisk --path`、`magiskpolicy`、`resetprop`,不依赖 Zygisk,
  不用 `.replace`(KSU 不支持;我们只替换同名文件、不删文件,不需要 whiteout/mknod)。
- 安装/更新都会重跑 `customize.sh`(KSU 也是 — 见 hal-wrapper/KSU-审查报告 v0.7 §8)。

### 挂载方式(唯一的实质差异)

| 环境 | 由谁把库叠到系统 | 模块里谁干活 |
|---|---|---|
| Magisk | 内置 magic mount,挂模块 `system/`(含 `system/system_ext/`) | 什么都不用做(customize 只做检测/权限/chcon) |
| KernelSU + metamodule(推荐,如 meta-overlayfs) | metamodule 的 `metamount.sh`(在模块 post-fs-data.sh 之后) | 脚本检测到 `/data/adb/metamodule` 就跳过自建挂载 |
| KernelSU 无 metamodule | `post-fs-data.sh` → `mount-overlay.sh` 自建 overlayfs | upper/work 放 `/dev`(tmpfs),每次开机重建;`/system` 与 `/system_ext` 分开 overlay;失败只记日志(保留原厂库) |
| KernelSU late-load | `late-load.sh` → `mount-overlay.sh`(同样先看 metamodule) | `post-mount.sh` 若发现 audioserver 已在跑则重启它 |

- **KSU 安装器会把 zip 里 `system/system_ext/...` 挪到模块根 `system_ext/...`**(按设备
  软链情况);脚本的源路径查找兼容两种布局(`system_ext/lib64` 与 `system/system_ext/lib64`)。
- 无 metamodule 的自建 overlay 沿用 `hal-wrapper/module/mount-overlay.sh` 的已验证经验:
  tmpfs upper、source=KSU、chcon 对齐 `/system/lib64/libaudioflinger.so` /
  `/system_ext/lib64/libaudioflingerimpl.so` 的上下文。
- 运行日志(两边通用):`/data/adb/voicechange_hook/mount.log`
  (KSU post-mount 校验 `visible/mismatch/missing` + 重启记录);
  开机后 maps 审计:`/data/adb/voicechange_hook/audit.log`(`service.sh` 8s 后写)。
- `sepolicy.rule` 目前只有注释(纯同路径文件替换,正常不需要新规则);真机出 avc 再补。

## 3. 编译、自测与打包

```sh
# 在仓库 voicechange-hook/ 目录下执行(WSL + 已配置的 NDK 环境):
wsl -d <WSL_DISTRO> -- sh ./src/build_so.sh
# 主机(x86_64)逻辑自测:旧 ABI / C6 / YouMe 状态机 / 透传字节不变
wsl -d <WSL_DISTRO> -- sh ./tests/host_test.sh
```
```powershell
# 在仓库 voicechange-hook/ 目录下执行
python build_zip.py                       # → voicechange_hook_replacer.zip(含 5 个 .so)
```
- 文本文件强制 LF(防 Windows CRLF 破坏 module.prop/脚本);`.sh` 755、其余 644。
- payload `.so` 缺失只提示不报错(可用于骨架验证安装器/KSU metamodule 检测流程)。
- KSU 侧由安装器自动把 `system/system_ext` 挪成 `system_ext`(脚本两种布局都兼容)。
- 替身默认**透传**(不改 PCM)+ logcat:`logcat -s VoiceChangeRepl`;5 路径/ABI/可观测性
  与 sha256 详见 `module/PAYLOAD.md`。

## 4. 文件清单

```
voicechange-hook/
├── README.md              本文件
├── build_zip.py           打包脚本(强制 LF、.sh 755)
├── test_skeleton.sh       脚本语法 + customize mock + zip 检查
├── src/
│   ├── bridge.h / bridge.c  RVC2 帧桥(非阻塞环 + 独立 I/O 线程;断连透传)
│   ├── vc_stub.c          fat libvoicechange.so(14 C++ mangled + 6 C + 桥接)
│   ├── youme_stub.c       YouMe 5 符号 + 32 槽 vtable 假引擎(桥接/透传)
│   ├── vc_rvc_relay.c     独立 root 中继(normal = TCP↔AF_UNIX;--echo 自回显)
│   └── build_so.sh        NDK clang 编译/安装 payload + relay
├── tests/
│   ├── bridge_test.c      bridge 逻辑自测
│   ├── relay_test.py      relay normal/echo 自测
│   ├── module_check.sh    模块脚本/打包检查
│   ├── host_test.sh       host 逻辑自测入口(old/C6/YouMe/字节不变)
│   └── test_skeleton.sh   骨架安装/语法检查
└── module/
    ├── module.prop        id=voicechange_hook_replacer, 1.0.0-rc1-v0.3-bridge-m1
    ├── rvc_vc_relay       编译好的 root 中继(service.sh 启动)
    ├── customize.sh       环境识别 + payload 清点 + chmod/chown/chcon
    ├── post-fs-data.sh    KSU 无 metamodule → mount-overlay.sh;Magisk 不做事
    ├── late-load.sh       KSU late-load 入口
    ├── mount-overlay.sh   KSU 自建 overlayfs 兜底(/system + /system_ext)
    ├── post-mount.sh      KSU:sha256 校验替身库可见 + 必要时重启 audioserver
    ├── service.sh         开机后记 audioserver maps 审计日志
    ├── uninstall.sh       清中继/socket、/dev/voicechange_overlay、/data/adb/voicechange_hook 与 /data/system/rvc_sidebar_cache.json
    ├── sepolicy.rule      预留(仅注释)
    ├── PAYLOAD.md         5 路径与 ABI 契约/红线/可观测性/构建
    ├── system/lib64/      libvoicechange.so + libXiaoMiMagicVoice.so
    └── system/system_ext/lib64/  libvoicechange.so + libXiaoMiMagicVoice.so +
                                  libYouMeMagicVoiceEngine.so
```

## 5. 待办 / 验证清单(替身库已实现)

1. ~~替身库实现~~ **已完成 v0.2-passthrough-poc**:fat `libvoicechange.so`(14 个 C++ 方法
   mangled 名 + 6 个 C 符号)、YouMe 5 dlsym 符号 + vtable 槽 `0x10/0x18/0x20/0x28..0x48/
   0x50/0x58/0x60`;默认透传 + `VoiceChangeRepl` 日志;NDK API 26 编译,无 libc++ 依赖;
   host_test 3 组全 PASS;`llvm-nm` 核对旧 impl 6 个未定义符号与 6 个 C6 全部导出。
2. **真机验证矩阵**(2026-12-16 进展):
   - ✅ K50U (Magisk, MIUI13/A12):装模块 → 重启 → 5 路径 sha == 模块 payload、上下文
     `u:object_r:system_lib_file:s0`、audioserver maps 加载替身、启动 logcat
     `libvoicechange stub loaded`;`setParameters` 触发后旧通路 + YouMe 通路均 PASS-THROUGH
     (5 段录音 + magic_on 全 300.0 Hz,对照原厂 225 Hz),无 crash/avc。完整真机证据未随开源仓库分发。
   - ⏳ KSU + meta-overlayfs(推荐路径):待 KSU 设备验证:`/data/adb/metamodule` 存在时
     customize 打印"检测到元模块",重启后 `/system_ext/lib64` 可见替身库、`mount.log` 有
     post-mount `OK ... = module payload`。
   - ⏳ KSU 无 metamodule:自建 overlay 路径,`mount.log` 看 `overlay mounted`;失败时兜底保留原厂库。
   - ⏳ OS4 真机(A17):`/system_ext/lib64/libvoicechange.so` 被 dlopen 的是替身,
     `libYouMeMagicVoiceEngine.so` 路径、开关/magicVoiceInfo、普通 app 权限门未实测(本机 MIUI13 仅测旧路径)。
   - KSU SELinux:overlay 后确认 `ls -Z` 上下文为 system_file/system_ext_file,
     audioserver 能 map;有 avc 再补 `sepolicy.rule`.
3. **未决项**(来自审计,和本模块解耦):
   - A15/A16 `libaudioflinger.so` 位置与权限门:2026-12-16 已完成两个定点扫描 →
     包内均无独立 `libaudioflinger.so`,AudioFlinger 静态链接进 `/system/bin/audioserver`:
     songyuan OS3 (A16) perm=`enforceCallingPermission`(`setParameters` @0xd9ac8 在
     0xda2cc 以 `w1=2` 调 0x115750);dada OS2 (A15) perm=`settingsAllowed` + `routecast=`
     例外(`setParameters` @0xd1fcc..0xd3530,0xd21e0 调 settingsAllowed; libmediautils
     0x4e750 = uid 1041 或 checkCallingPermission(MODIFY_AUDIO_SETTINGS))。详细审计证据
     来自项目本地研究记录（未随仓库分发）。**A15 的 diting OS3 仍为 `?`**(当前无包未重扫,
     不外推; A15 内也不能按代际统一外推)。OS2/A15 的 VC 路径 `/system_ext/lib64/libvoicechange.so`
     (DT_NEEDED,旧 ABI)与 `/system_ext/lib64/libXiaoMiMagicVoice.so`(impl 字符串相对路径)
     均在模块 5 路径覆盖内;A15/A16 触发权限、OS4 普通 app 触发权限、OS4 真机动态仍待测。
   - 未采样机型(同代不同机型/MTK/国际版)ABI 是否同二进制.

## 6. 与旧模块的关系

- 参照物/经验来源:已退役的旧 HAL 包装器实验（不在本仓库内，仅经验参考）。
- 本模块与 HAL 模块互不依赖,可同时装(一个换 audio HAL、一个换 audioserver 变声处理库).
