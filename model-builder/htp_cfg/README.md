# htp_cfg（按 QNN SDK 版本归档的 HTP 编译配置）

`qnn-context-binary-generator` 用的平台/图配置，按 **QNN SDK 版本 → SoC** 归档：

```text
htp_cfg/
└── 2.47/                    # QNN SDK sdk_version: "2.47"
    ├── sm8450/              # 8 Gen 1   soc_id=36, v69
    ├── sm8475/              # 8+ Gen 1  soc_id=42, v69
    ├── sm8550/              # 8 Gen 2   soc_id=43, v73
    ├── sm8650/              # 8 Gen 3   soc_id=57, v75
    ├── sm8750/              # 8 Elite   soc_id=69, v79
    └── sm8850/              # 8 Elite Gen 5 soc_id=87, v81
```

每个 SoC 目录里是同样的组件配置，每个组件一对文件：

- `<name>.htp.json`：图参数（`graph_names` 必须 = DLC 图名，否则 vtcm/O 等配置静默失效）
- `<name>.backend.json`：`backend_extensions` 包装（顶层必须是 `backend_extensions`；直接放 `graphs/devices` 会被 Unknown Key 忽略）

## 2.47 覆盖范围与配置状态

依据 QNN 2.47 官方 SoC 支持表 / `catalog.json`，2.47 覆盖 8 Gen 1 到 8 Elite Gen 5 共 6 个 8 系 SoC：

| SoC | 机型 | soc_id | dsp_arch | 配置状态 |
|---|---|---:|---|---|
| sm8450 | 8 Gen 1 | 36 | v69 | 模板已补齐；未编译 / 未真机 |
| sm8475 | 8+ Gen 1（K50U） | 42 | v69 | 已验证（真机 K50U，FP32） |
| sm8550 | 8 Gen 2 | 43 | v73 | 模板已补齐；未编译 / 未真机 |
| sm8650 | 8 Gen 3 | 57 | v75 | 模板已补齐；未编译 / 未真机 |
| sm8750 | 8 Elite | 69 | v79 | 已验证（真机 K80 Pro，HyperOS + KernelSU） |
| sm8850 | 8 Elite Gen 5 | 87 | v81 | 模板已补齐；未编译 / 未真机 |

- **8 Elite Gen 6（2026-09 发布）不在 QNN 2.47 的支持表/文档里**，这里不猜 `soc_id`/`dsp_arch`；等新 QAIRT SDK 文档给出官方值后，新建 `htp_cfg/<新版本>/<soc>/`。
- 6 个 SoC 的图参数目前都沿用保守组合：
  - `z_producer`：`O=0`、`vtcm_mb=4`、`hvx_threads=0`
  - `dec_short_T61`：`O=3`、`vtcm_mb=8`、`hvx_threads=4`
  - 设备公共项：`pd_session=unsigned`、`perf_profile=burst`
- 上述图参数并非在 sm8450/sm8550/sm8650/sm8850 上实测过；这些是模板占位，首次上对应机型前应先编译、再真机验证，不要当成已验证结论。

## 路径规则（模板不含个人实际路径）

- `.backend.json` 的 `config_file_path` 一律写相对路径：`"./<name>.htp.json"`（在模板所在目录）。
- `convert.py` 编译前会读取模板，把相对路径解析成当前机器上的绝对 WSL 路径，并生成 `<output_dir>/htp_cfg_resolved/<name>.backend.json` 传给 QNN；仓库模板不写个人绝对路径。
- `convert.py` 默认按 `sdk_version` + `arch` 自动选目录：`htp_cfg/<sdk_version>/<arch>/`；只有自定义目录时才在 config 写 `htp_cfg_dir` 覆盖。

## 纪律

- 图名 = DLC 文件名 = `graph_names`，三者必须一致。
- sm8475（V69）只准 FP32 compute（V69 fp16 卷积路径系统性 NaN）。
- 换 SoC 时 `soc_id` / `dsp_arch` 必须按官方表一起对，不要只改其中一项。
- 新增 SoC/SDK 版本时按版本目录归档，不覆盖旧版本配置。
