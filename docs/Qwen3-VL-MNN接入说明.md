# Qwen3-VL-MNN 接入说明

当前 Android 工程已经从“单个 `.mnn` 文件”模式，调整为“模型目录 bundle”模式。

期望的 assets 目录结构如下：

```text
app/src/main/assets/qwen3-vl-mnn/
├── config.json
├── configuration.json
├── llm_config.json
├── llm.mnn
├── llm.mnn.json
├── llm.mnn.weight
├── tokenizer.txt
├── visual.mnn
└── visual.mnn.weight
```

## 当前代码行为

1. `MainActivity` 启动时调用 `mnnEngine.loadModelBundle("qwen3-vl-mnn")`
2. `MnnEngine` 会把整个 `qwen3-vl-mnn` 目录复制到应用私有目录
3. 当前 JNI 仍然是 stub 或半接入状态，因此“模型目录接入完成”不等于“推理已跑通”
4. 现在 UI 上已经有“测试微信截图分析”按钮，可用于验证：
   - 截图权限是否正常
   - 聊天页截图是否能获取
   - VLM 分析入口是否打通

## 当前阶段目标

先打通：

1. 微信前台
2. 屏幕截图
3. 聊天区域 ROI
4. 调用 VLM 分析入口
5. 在 UI 上展示最近一次分析结果

再继续打通：

1. JNI 真正调用 MNN-LLM
2. `config.json` 驱动的视觉输入
3. 输出 JSON 解析
4. SME2 性能验证

## SME2 验证建议

当 JNI 和 MNN 真正跑通后，至少记录以下数据：

1. 单次截图分析耗时
2. 固定截图重复推理 10 次的平均耗时
3. 开启与关闭 SME2 路径的对比
4. `/proc/cpuinfo` 中 `sme`、`sme2` 特征截图
5. 设备温度和连续运行情况
