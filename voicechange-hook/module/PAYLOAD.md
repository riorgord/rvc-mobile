# PAYLOAD — 替身库清单与 ABI 契约

> 当前版本 **1.0.0-rc2-v0.3-bridge-m1**（组件自身版本 `v0.3-bridge-m1`）:5 个 `.so` 已放入 `module/system/...` 并打进 zip。
> 行为 = 替身内建非阻塞 RVC2 桥(独立 I/O 线程;`process` 路径投递输入帧/取回输出帧),
> 经 `/data/vendor/audio/vc_rvc.sock` ↔ `rvc_vc_relay`(normal: TCP `127.0.0.1:24682` ↔ AF_UNIX,
> 供 RVC App/引擎接入;`--echo` 回显自测)连接后端;后端未连接/无输出时**回退逐字节透传**
> (PCM 原地不动)+ logcat tag `VoiceChangeRepl`。M1 已用 App EchoHandler 闭环验证
> (真机证据未随开源仓库分发)。后续 RVC Python 引擎接入 App 侧同一 RVC2 协议。
> 源码 `src/vc_stub.c`、`src/youme_stub.c`;编译 `src/build_so.sh`(WSL NDK clang);
> 主机逻辑自测 `tests/host_test.sh`(x86_64 全 PASS)。

## 1. 5 个目标路径(跨代覆盖)

| 模块内路径(zip 布局) | 目标系统路径 | 覆盖代 |
|---|---|---|
| `system/lib64/libvoicechange.so` | `/system/lib64/libvoicechange.so` | MIUI13 (K50U) / MIUI14 / HyperOS1 老路径 |
| `system/lib64/libXiaoMiMagicVoice.so` | `/system/lib64/libXiaoMiMagicVoice.so` | 同上(旧 YouMe 库文件名) |
| `system/system_ext/lib64/libvoicechange.so` | `/system_ext/lib64/libvoicechange.so` | HyperOS1~4 的新路径(A15+ 新 ABI) |
| `system/system_ext/lib64/libXiaoMiMagicVoice.so` | `/system_ext/lib64/libXiaoMiMagicVoice.so` | 旧 YouMe 库在 system_ext 的路径(A14-A16 采样) |
| `system/system_ext/lib64/libYouMeMagicVoiceEngine.so` | `/system_ext/lib64/libYouMeMagicVoiceEngine.so` | HyperOS4 (A17) 新文件名 |

说明:
- KernelSU 安装器会把 zip 里的 `system/system_ext/...` 按设备软链情况挪到模块根
  `system_ext/...`(magic mount / meta-overlayfs 的分区目录约定);本模块脚本
  (customize/mount-overlay/post-mount)两种布局都兼容。
- 同一个替身库文件可以同时放在多个路径(Magisk 模块里就是复制多份);5 个路径
  各放什么由构建脚本/打包时决定。
- 32 位(`lib/lib*.so`)未纳入(64 位 audioserver 用不到;审计只确认 64 位)。

## 2. 每代 ABI 契约(来源: `research/xiaomi_voice_changer/voiceaudit/` 审计结果)

### 2.1 旧 ABI:`libvoicechange.so`(MIUI13/14、HyperOS1/2/3 采样)

- 加载方式:`libaudioflingerimpl.so` 通过 `DT_NEEDED libvoicechange.so` 加载(走 linker 符号解析)。
- 符号:C++ 类 `ComprehensiveVocoderStereo` 的方法(实测库定义 11 个: `getChannel,
  newCVocoder, pop, process, push, reset, setChannel, setFs, setMode,
  setPitchShiftRatio, setTimeStrechRatio`)。不同代 impl 实际引用的子集不同,例如
  MIUI14 (fuxi V14) impl 的未定义符号含:`ComprehensiveVocoderStereo::newCVocoder()`,
  `process(unsigned char*, int)`, `setChannel(int)`, `setFs(float)`,
  `setMode(unsigned int)`, `~ComprehensiveVocoderStereo()`。
- 精确 mangled 名见 `voiceaudit/results_2026-12-16/*.json` 的
  `impl.undefined_voice_syms` / `legacy[].cpp_methods`。
- SONAME:`libvoicechange.so`。DT_NEEDED:`liblog, libstdc++, libm, libc, libdl`(视代)。

### 2.2 新 ABI:`libvoicechange.so`(HyperOS4 / A17,4 台采样一致)

- 加载方式:`libaudioflingerimpl.so` `dlopen("/system_ext/lib64/libvoicechange.so")` + `dlsym`。
- 6 个 C 符号:`VocoderStereo_create`, `VocoderStereo_destroy`, `Vocoder_setMode`,
  `Vocoder_setChannel`, `Vocoder_setFs`, `Vocoder_process`。
- 实测该库同时保留了旧 C++ 类符号(`abi=C++class+C6`,11 方法齐全),但 impl 只用 6 个
  C 符号。
- SONAME:`libvoicechange.so`。

### 2.3 替身实现(v0.2 已实现)

- **fat 库 `libvoicechange.so`**(`src/vc_stub.c`,C 编译、asm label 输出 mangled 名):
  - 旧 ABI:导出 `ComprehensiveVocoderStereo` 14 个方法符号(6 个 impl 实际引用 +
    `getChannel/push/pop/reset/process(short*,int)/setPitchShiftRatio/setTimeStrechRatio/D2`);
    `newCVocoder(this)` 在全局 registry 建状态,`processEPhi` 透传并计数;对象内存只用
    `operator new(16)` 给的 16 字节,不依赖对象内字段(impl 在 `+8` 写 2、`+12` 写 32768)。
  - 新 ABI:导出 6 个 C 符号;`VocoderStereo_create` 照 stock 顺序 `calloc(16)`→`+8=2`→
    `newCVocoder`→`+12=32768`;`VocoderStereo_destroy` 清状态并 `free`;其余转发到同一实现。
- **YouMe 替身**(`src/youme_stub.c`,同一源码编成两个 SONAME 变体):
  - 导出 5 个 dlsym 名;`createMagicVoiceEngine` 返回带 32 槽 vtable 的假引擎。
  - 已按反汇编实现槽位:`[0x10] getState`、`[0x18] configure_done`、`[0x20] stop`、
    `[0x28..0x48] 5 个 setter`(uint,uint,int 140,float 0.5,int 20)、
    `[0x50] process(engine, buf, nSamples, 16)`(透传,记下 nSamples)、
    `[0x58] getNumSamples()`(返回上次 nSamples)、`[0x60] output(engine, buf, nSamples)`
    (透传写回,数据原地未动)。状态机:create→1;configure→2;stop→4;configure→2
    (impl 在 voiceProcess 里要求 getState()==2 才跳过重配,stop 时按 ==4 判已停)。
  - 其余槽位填 `noop`,避免 impl 误调未实现槽位跳空指针。
  - 旧文件名 `libXiaoMiMagicVoice.so` 的 SONAME 对齐旧 stock = `libYouMeMagicVoice.so`;
    OS4 文件名 `libYouMeMagicVoiceEngine.so` 的 SONAME = `libYouMeMagicVoiceEngine.so`。
- **依赖**:仅 `liblog.so/libc.so/libdl.so`(无 libc++/libstdc++),NDK API 26 编译。
- **跨代假设**:`YouMe` 5 符号 + vtable 协议 A13→A17 反汇编一致(K50U 旧 impl 与
  songyuan OS4 impl 逐槽核对);未采样机型需实测。
- **可观测性**:`logcat -s VoiceChangeRepl` 应看到:
  - `libvoicechange stub loaded` / `YouMe stub loaded`(被加载)
  - `newCVocoder ...` / `setFs/setChannel/setMode`、`VocoderStereo_create`
  - `[old-cpp] process PASS-THROUGH ...` 或 `[c6] process PASS-THROUGH ...`
  - `youme vtable[0x10] getState -> 1/2/4`、setter 5 行、`configure ... state -> 2`、
    `process #... PASS-THROUGH ... samples=...`、`output #...`
  - K50U 预期:men 模式下 stock 把 300Hz 变 225Hz;替身透传后 300Hz 不变
    (测试应用频率读数应为 300Hz),同时 logcat 有 `PASS-THROUGH` 行。

## 3. 红线(违反会出大问题)

1. **不能把只含新 ABI(C6)的库放到老路径**:老代 impl 是 `DT_NEEDED libvoicechange.so`,
   若 linker 解析不到 `ComprehensiveVocoderStereo::*` 符号,audioserver 起不来
   (无声/音频服务死)。老路径(`/system/lib64/libvoicechange.so`)的库必须包含老
   C++ 类符号。
2. **不能把只含老 ABI 的库放到 OS4 路径**:OS4 impl `dlsym` 不到 `Vocoder_*`,
   变声静默失效(audioserver 存活,但功能没了)。
3. **不动 `libaudioflinger.so` / `libaudioflingerimpl.so`**:impl 才是真正的钩子主体
   (10 个导出入口符号跨代一致但实现不同),属于后续 Route B,不在本模块范围。
4. **门不由替身库控制**:OS4 额外要 `misound_voice_change_switch` 开 + `magicVoiceInfo`
   设置才走变声;老代有 uid 匹配等;替身库只负责"被调到之后怎么处理 PCM"。

## 4. 目录

```
module/
  module.prop          模块信息(id=voicechange_hook_replacer, v0.3-bridge-m1)
  rvc_vc_relay         独立 root 中继(normal TCP↔AF_UNIX / --echo 自测)
  customize.sh         安装/更新:环境识别(KSU/Magisk)、payload 清点、chcon
  post-fs-data.sh      KSU 无 metamodule 时调 mount-overlay.sh;Magisk 不做事
  late-load.sh         KSU late-load 入口
  mount-overlay.sh     KSU 无 metamodule 时自建 overlayfs(/system、/system_ext)
  post-mount.sh        KSU:校验替身库可见(sha256),必要时重启 audioserver
  service.sh           开机后记 audioserver maps 审计日志
  uninstall.sh         清理运行数据
  sepolicy.rule        预留(当前只有注释)
  system/lib64/        ← 2 个库: libvoicechange.so, libXiaoMiMagicVoice.so
  system/system_ext/lib64/ ← 3 个库: libvoicechange.so, libXiaoMiMagicVoice.so,
                           libYouMeMagicVoiceEngine.so
```

## 5. 编译 / 自测 / 打包

```sh
# WSL: 编译 3 个产物 → build/out/ 并拷入 5 个 module payload 路径
wsl -d <WSL_DISTRO> -- sh ./src/build_so.sh
# 主机逻辑自测(x86_64):旧 ABI / C6 / YouMe 状态机 + 透传字节不变
wsl -d <WSL_DISTRO> -- sh ./tests/host_test.sh
# Windows: 重新打 zip(含 5 个 payload)
python build_zip.py
```

v0.3-bridge-m1 产物 sha256(payload 文件见 `module/...` 与 zip):
- `libvoicechange.so` = `3565bb382d1ee131b62a03d1670b60f49103e0f739b6f89ee8bd333f0e464012`
- `libXiaoMiMagicVoice.so` = `c25429cd29cd493c350b5ac8810e71133a48f43780f8b016fb1b9a4367302436`
- `libYouMeMagicVoiceEngine.so` = `177985941b1e1c40d9dd0ddc6012146a76c3bd4f316d9d43a2eec29ced066f3c`
- `rvc_vc_relay`(module 根, root 执行, 12,224 B)
- 导出符号与 v0.2 相同(14 个 `_ZN26ComprehensiveVocoderStereo*` + 6 个 `Vocoder*` C;
  YouMe 5 个 `YouMeMagicVoiceEngine_*`);NEEDED 仅 `liblog.so/libdl.so/libc.so`;
  v0.2 sha256 留档:`6eed1a18…` / `d2462f34…` / `53166553…`。
- 桥接协议(RVC2 24B LE): `+0 magic=0x52564332`, `+4 fs`, `+8 channels`, `+12 fmt=1(PCM16)`,
  `+16 bytes`, `+20 gen`;payload 紧随;bytes=0 为 reset/新会话标记。后端断连/输出不足时
  原样透传;audio 线程无 socket 系统调用;SELinux 规则仅注释(暂无 avc)。
