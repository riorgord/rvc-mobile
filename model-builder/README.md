# RVC 模型转换手册（model-builder）

把 RVC v2 官方整合包微调好的模型（`.pth` + `.index`）转换成手机 App 可直接导入的**角色包 zip**。

> 状态：**可用链路，不是骨架**。`convert.py` / `export_onnx.py` / `build_index.py` / `pack_role.py` 已跑通过 `naiqiawang`、`jielaide`（`sm8475` 与 `sm8750` 8 Elite）。`test_out/` 是本地转换产物，已 gitignore，不随仓库提交。

---

## 1. 当前环境与路径（2026-12 更新）

| 项目 | 路径 / 说明 |
|---|---|
| 当前 RVC 整合包 | `<RVC_PKG>` |
| RVC Python | `<RVC_PKG>\runtime\python.exe`（Python 3.12, torch 2.7.1+cu118, transformers 4.49, faiss, librosa, soundfile, onnxruntime；已补装 `onnx 1.17.0` 供 `torch.onnx.export` 使用） |
| 新 RVC 模型布局 | `infer/module/models.py`、`infer/hubert.py` + `assets/hubert_base`（Transformers HuBERT） |
| 旧 RVC 目录 | `<OLD_RVC_DIR>`：老代码/老运行环境，`assets/weights` 留作模型仓库；新转换不从这里跑 |
| 参考音频示例 | `<REF_WAV>` |
| WSL 发行版 | `Ubuntu-2204-QNN`（不是默认 Ubuntu） |
| QNN SDK | `<QNN_SDK_ROOT>`（QAIRT 2.47） |
| HTP 配置 | `htp_cfg/<sdk_version>/<arch>/`（按 QNN SDK 版本归档；`2.47` 覆盖 sm8450 / sm8475 / sm8550 / sm8650 / sm8750 / sm8850 6 个 8 系 SoC） |
| 共享投影矩阵 | `shared_src/periphery/proj.bin`（`build_index.py` 需要；也可在 config 用 `proj_path` 指向已有位置） |

旧 RVC 目录只存放挑选后的旧模型；**新模型转换统一使用 `<RVC_PKG>`**。

依赖检查（新 runtime 需要 `onnx`；`torch.onnx.export` 在导出末尾会 import 它，缺失会报 `Module onnx is not installed`）：

```powershell
& '<RVC_PKG>\runtime\python.exe' -c "import torch, numpy, librosa, soundfile, faiss, yaml, transformers, onnx; print(torch.__version__, torch.cuda.is_available(), onnx.__version__)"
# 若缺 onnx: & '<RVC_PKG>\runtime\python.exe' -m pip install onnx==1.17.0
```

`export_onnx.py` 已兼容新 RVC 包布局（`infer.module.models` + Transformers HuBERT），也保留旧布局（`infer.lib.infer_pack.models` + fairseq `hubert_base.pt`）回退。实测两种 HuBERT 输出形状一致、余弦相似度约 `0.9999999`。改 `graph.name` 时优先用 `onnx`；若某环境仍缺 `onnx` 包，脚本内置的 protobuf 最小改写逻辑也能直接改 `graph.name`。

---

## 2. 模型资产分两类

### 2.1 共享件（shared，全角色共用）

按 SoC 编译，不放进角色包，App 首次启动或版本升级时从目录下载 / SAF 导入：

- `models/hubert_mix_def_t4800.bin`
- `models/rmvpe_fp32_64.bin.bin`
- `models/fcpe_256.bin`
- `models/df3r_T18_emb.onnx`
- `periphery/mel_basis.bin`
- `periphery/emb_params.npz`
- `periphery/sine_params.json`
- `periphery/cent_table.bin`
- `periphery/proj.bin`

共享件 manifest 示例：

```json
{"type":"shared","arch":"sm8475","sdk_version":"2.47","version":1}
```

- `version` 是整数；App `MIN_MODEL_VERSION = 1`，在线目录里 shared 的 `version` 高于本机已装版本时触发更新。
- 换音色通常**不需要重建 shared**；除非共享件内容/SoC 变化。

### 2.2 角色包（role，一个音色一个 zip）

ZIP_STORED（不压缩）单文件，解压到 App 私有目录 `files/roles/<model_id>/`：

```text
<model_id>/
├── manifest.json
├── models/
│   ├── z_producer.bin.bin
│   └── dec_short_t61.bin.bin
├── periphery/
│   ├── naiqiawang_idx.bin          # 历史固定文件名（新角色也沿用！）
│   ├── idx256.bin
│   ├── ivf_cent768.bin
│   ├── ivf_cent2.bin
│   ├── ivf_members.bin
│   └── ivf_offsets.bin
└── testdata/
    ├── gf_speaker_emb.bin          # model g，[256] LE float32
    └── gf_rnd.bin                  # [224,192] 时间主序 LE float32
```

**写死的文件名不能改**（App `rvc_stream.py` / `RoleManager.kt` 按这些名字找）：

- `models/z_producer.bin.bin`
- `models/dec_short_t61.bin.bin`
- `periphery/naiqiawang_idx.bin`（与角色名无关，沿用历史名）
- `testdata/gf_speaker_emb.bin`、`testdata/gf_rnd.bin`

角色 manifest（`convert.py` 自动生成 SHA256 清单）：

```json
{
  "model_id": "ltv3",
  "name": "洛天依",
  "author": "",
  "license": "",
  "attribution": "",
  "arch": "sm8475",
  "sdk_version": "2.47",
  "files": [
    {"name": "models/z_producer.bin.bin", "sha256": "..."},
    {"name": "models/dec_short_t61.bin.bin", "sha256": "..."}
  ]
}
```

- `arch` 必须等于手机期望架构，App 导入时会校验；`sm8475`（K50 Ultra / 8+ / V69 soc_id=42）与 `sm8750`（8 Elite / V79 soc_id=69）的 context binary **不能混用**。
- `model_id` 是角色身份；同 `model_id` 重新导入会整体替换旧角色目录。
- `sdk_version` 记录转换 QNN SDK 版本（当前 `"2.47"`）。
- 角色 manifest 没有单独 `version` 字段，靠 `model_id` + 文件 SHA256 校验。
- `model-builder/catalog.json` 是共享目录 schema 示例（`schema: 1`）；实际 App 在线目录在远端仓库。`app_min_version: "0.2.0"` 目前仅解析字段，导入路径未看到强制校验。

---

## 3. 一键转换

### 3.1 输入准备

- `.pth`：RVC v2 768 维模型，通常是最终检查点，例如 `<RVC_PKG>\assets\weights\ltv3.pth`；
- `.index`：同角色 768 维 FAISS IVF 索引，训练日志目录下通常是 `added_IVF*.index`，例如 `logs/ltv3/added_IVF1665_Flat_nprobe_1_ltv3_v2.index`；
- `rvc_pkg`：`<RVC_PKG>`；
- `ref_wav`：任意一段干净参考音频（导出时确定特征/形状）；
- `proj_path`：共享 `proj.bin`，见 `shared_src/periphery/proj.bin`。

> 只支持 RVC v2 768 维（`SynthesizerTrnMs768NSFsid`）。v1/v3 模型需要改导出脚本，不能直接套用。

### 3.2 配置

每个音色/目标架构一份配置（个人配置不要提交进仓库，可直接放在 `test_out/` 下，已被 gitignore）：

```yaml
# 只示意字段；实际模型路径放个人配置，不写进仓库模板
pth_path: "<RVC_PKG>\\assets\\weights\\<model>.pth"
index_path: "<RVC_PKG>\\logs\\<model>\\added_IVF*.index"
ref_wav: "<参考音频>.wav"
rvc_pkg: "<RVC_PKG>"
proj_path: "<model-builder>\\shared_src\\periphery\\proj.bin"
verify_onnx: false
device: "cuda"

output_dir: "<model-builder>\\test_out\\<model>_out"
pack_as_zip: true

arch: "sm8475"      # 2.47 支持：sm8450/sm8475/sm8550/sm8650/sm8750/sm8850
qnn_sdk_root: "/home/<user>/qnn_sdk"
sdk_version: "2.47"
wsl_distro: "Ubuntu-2204-QNN"
# htp_cfg_dir 留空/不写 = 自动用 htp_cfg/<sdk_version>/<arch>/
# 只有自定义配置目录时才填写：
# htp_cfg_dir: "<自定义 HTP 配置目录>"

components:
  - name: "z_producer"
    onnx: ""
    float_bitwidth: 32
    inputs:
      phone: [1, 224, 768]
      pitch_emb: [1, 224, 192]
      lengths: [1]
      rnd: [1, 192, 224]
      g: [1, 256, 1]
  - name: "dec_short_T61"
    onnx: ""
    float_bitwidth: 32
    inputs:
      z: [1, 192, 61]
      sine: [1, 1, 24400]
      g: [1, 256, 1]

manifest:
  model_id: "<model>"
  name: "<角色名>"
  author: ""
  license: ""
  attribution: ""
```

- `sdk_version: "2.47"` + `arch: sm8475` 自动选 `htp_cfg/2.47/sm8475/`（soc_id=42 / v69）；`sm8750` 自动选 `htp_cfg/2.47/sm8750/`（soc_id=69 / v79）。
- 2.47 的 6 个 8 系 SoC 模板都在 `htp_cfg/2.47/<arch>/`；各 SoC 的 `soc_id`/`dsp_arch` 与验证状态见 `htp_cfg/README.md`（目前只有 sm8475 真机验证，sm8750 编译通过未真机，sm8450/sm8550/sm8650/sm8850 为待验证模板）。
- 不要把不同 SoC 的配置目录混用；`8 Elite Gen 6（2026-09 发布）` 不在 QNN 2.47 的官方支持表内，等新 SDK 更新后再新建 `htp_cfg/<新版本>/<soc>/`，不猜 `soc_id`/`dsp_arch`。

### 3.3 运行

```powershell
$py = '<RVC_PKG>\runtime\python.exe'
& $py '<REPO>\model-builder\convert.py' --config '<REPO>\model-builder\test_out\ltv3_sm8475.yaml'
```

`convert.py` 全链路五步：

1. `export_onnx.py`：`.pth` → `z_producer.onnx` + `dec_short_T61.onnx` + `g.bin` / `rnd.bin`；
2. WSL QNN：`snpe-onnx-to-dlc --float_bitwidth 32` → DLC；`qnn-context-binary-generator` → context binary；
3. `build_index.py`：`.index` + `proj.bin` → 6 个索引文件；
4. 组装 `role_pack/`（`models/`、`testdata/`、`periphery/`、`manifest.json`）；
5. `pack_role.py`：打成 `<model_id>.zip`。

### 3.4 关键参数（导出与编译）

导出/部署契约（App `rvc_stream.py` 依赖，不要改）：

- `z_producer` 输入：`phone [1,224,768]`、`pitch_emb [1,224,192]`、`lengths [1]`、`rnd [1,192,224]`、`g [1,256,1]`；输出 `z [1,192,224]`；
- `dec_short_T61` 输入：`z [1,192,61]`、`sine [1,1,24400]`、`g [1,256,1]`；输出 `audio`；
- 固定流式参数：`WIN=224`、`B=37`（每块新帧）、`R=12`、`WDEC=61`；
- ONNX 图名必须分别等于 `z_producer`、`dec_short_T61`（图名 = DLC 输出文件名 = htp 配置 `graph_names`，三者必须一致，否则 vtcm/O 配置静默失效）。

编译注意：

- **V69（sm8475）只走 FP32 compute**。V69 上 fp16 卷积路径会出 NaN，不能改用 fp16；其他 SoC 模板未验证，首次使用前先编译并真机测试；
- `snpe-onnx-to-dlc` 的 `-d` 维度用逗号（`1,224,768`），配置里已经写好；
- `qnn-context-binary-generator` 的 platform config 必须是 `{"backend_extensions": {...}}` 包装（`htp_cfg/<sdk_version>/<arch>/*.backend.json`），直接传 `graphs/devices` 顶层会被 Unknown Key 忽略；
- 模板里的 `config_file_path` 用相对路径 `"./<name>.htp.json"`，不含个人绝对路径；`convert.py` 编译前把它解析为当前机器的 WSL 绝对路径并写到 `<output_dir>/htp_cfg_resolved/<name>.backend.json` 再交给 QNN；
- `htp_cfg/2.47` 当前图参数：`z_producer` O=0/vtcm=4MB/hvx=0；`dec_short_T61` O=3/vtcm=8MB/hvx=4；`pd_session=unsigned`、`perf_profile=burst`（只有 sm8475 真机验证、sm8750 编译通过；其余为模板）；
- `--preserve_io_datatype` 是量化/精度边界保留开关；当前 RVC FP32 导出使用 `--float_bitwidth 32`。

---

## 4. 分步命令（排障用）

```powershell
$py = '<RVC_PKG>\runtime\python.exe'
$mb = '<REPO>\model-builder'

# 1) 只导出 ONNX
& $py "$mb\export_onnx.py" --pth "<pth>" --ref-wav "<wav>" --rvc-pkg "<RVC_PKG>" --out "<out>\onnx" --device cuda

# 2) 只处理索引
& $py "$mb\build_index.py" --index "<index>" --proj "$mb\shared_src\periphery\proj.bin" --out "<out>\role_pack"

# 3) 打包
& $py "$mb\pack_role.py" --dir "<out>\role_pack" --out "<out>\<model_id>.zip"
```

新 runtime 已装 `onnx 1.17.0`（供 `torch.onnx.export` 与图名校验）；旧 runtime 的 `onnx 1.14` 可做交叉校验。若环境缺 `onnx`，`export_onnx.py` 走内置 protobuf 改写回退，但 `torch.onnx.export` 本身仍需 `onnx`，建议直接装 `onnx==1.17.0`。

---

## 5. 转换坑位 / 纪律

1. **固定文件名不要改**：`z_producer.bin.bin`、`dec_short_t61.bin.bin`、`periphery/naiqiawang_idx.bin`、`testdata/gf_speaker_emb.bin`、`testdata/gf_rnd.bin`。
2. **固定输入形状**：不要恢复成动态维度；旧项 `-d` 动态图 + 特定转换参数曾触发 `/Transpose speaker_emb` 解析失败。当前 `export_onnx.py` 导出固定形状，`convert.py` 按 `inputs` 配置固定形状传 `-d`。
3. **图名三者一致**：ONNX `graph.name` = DLC 文件名 = `htp_cfg/<sdk_version>/<arch>/` 的 `graph_names`；否则 HTP 配置不生效。
4. **V69 禁止 fp16 卷积**：sm8475 必须 FP32。
5. **SoC/HTP 不能混**：配置按 `htp_cfg/<sdk_version>/<arch>/` 自动匹配；2.47 的 6 个 SoC 分别是 sm8450(36/v69)、sm8475(42/v69)、sm8550(43/v73)、sm8650(57/v75)、sm8750(69/v79)、sm8850(87/v81)。只有 sm8475 真机验证，其余模板用前先验证。
6. **HTP 配置按 SDK 版本归档**：新增 QAIRT 版本时建立新目录（如 `htp_cfg/2.48/...`），不覆盖 2.47；新 SoC（如 8 Elite Gen 6）等官方 SDK 表给出支持后再加。
7. **旧 `install -r` 资产覆盖坑**：旧 APK 内嵌资产时代重装不会覆盖已有文件；现在角色走 `RoleManager` 导入，同 `model_id` 会先删旧目录再解压，不受该坑影响。但共享件仍按 `version` 管理，升级共享件要 bump `version`。
8. **模型/音色版权**：只转换/分发自己有授权或允许使用的音色；不要把未授权模型或训练数据提交到仓库/公共目录。
9. `model-builder` 的旧文档曾经是“骨架/占位”，当前以本 README + `convert.py` / 配置 + `test_out/` 实测产物为准。

---

## 6. 校验与手机导入

转换后检查：

- `<out>/role_pack/manifest.json` 的 `arch`、`model_id`、`files` SHA256；
- `<out>/<model_id>.zip` 存在且为 ZIP_STORED；
- `onnx.checker` 通过，两个 ONNX 的 `graph.name` 分别为 `z_producer` / `dec_short_T61`；
- `test_out/` 既有产物可做格式参照：`naiqiawang_out/naiqiawang.zip`（sm8475）、`jielaide.zip`（sm8475）、`jielaide_8e_out/jielaide.zip`（sm8750）。

### 本次验证记录（2026-12-19，ltv3 / 洛天依）

输入：`<RVC_PKG>\assets\weights\ltv3.pth`（最终检查点）+ `logs\ltv3\added_IVF1665_Flat_nprobe_1_ltv3_v2.index`（64935 帧，768 维 IVF）。

| 目标 | 配置 | 输出 zip | 大小 | arch | 结果 |
|---|---|---|---|---|---|
| 8+ / K50U | `test_out/config.ltv3_sm8475.yaml` | `test_out/ltv3_out/ltv3.zip` | 331,953,732 B | sm8475 | ONNX 校验 cos=0.999999；manifest 10 文件 SHA256 全过；zip 完整 ZIP_STORED |
| 8 Elite | `test_out/config.ltv3_8e.yaml` | `test_out/ltv3_8e_out/ltv3.zip` | 334,665,284 B | sm8750 | 同上 |

- 8e 的 `dec_short_T61` context 编译在 V79 上耗时长（VTCM Allocation 约 397s，全程约 8 分钟），属正常耗时。
- 两个 zip 都在 `role_pack/manifest.json` 内写 `model_id=ltv3`、`name=洛天依`、`sdk_version=2.47`；分别用各自 `arch` 的手机导入，不混用。

手机侧（共享件已安装时）：

1. 把角色 zip 传到手机/电脑可访问路径；
2. App「模型包」页通过 SAF 导入 zip；
3. App 校验 `arch` 与逐文件 SHA256，解压到 `files/roles/<model_id>/`；
4. 在 App 或侧栏选新角色试听（同 `model_id` 会替换旧角色；不同 `model_id` 与原角色共存）。

当前 K50U 共享件已安装 `shared-v69-42`（`version: 1`），手机上现役角色为 `naiqiawang`。`jielaide.zip`（sm8475）已构建好待导入。

---

## 7. 配套文件

```text
convert.py          # 唯一入口：export -> QNN -> index -> assemble -> pack
export_onnx.py      # .pth -> z_producer.onnx / dec_short_T61.onnx / g.bin / rnd.bin
build_index.py      # .index -> App 索引文件
build_shared.py     # 生成共享件 shared.zip
pack_role.py        # 角色目录 -> ZIP_STORED zip
config.yaml         # 配置模板（个人配置另存，勿提交）
catalog.json        # 目录 schema 示例
scripts/rvc_hubert.py  # 旧版 fairseq HuBERT 实现（回退用）
htp_cfg/README.md   # HTP 配置版本/SoC 覆盖表与验证状态
htp_cfg/2.47/       # 按 QNN SDK 版本归档的 6 个 8 系 SoC 配置（sm8450/sm8475/sm8550/sm8650/sm8750/sm8850）
shared_src/         # 共享件源（proj.bin 等）
test_out/           # 本地转换产物（gitignore）
```
