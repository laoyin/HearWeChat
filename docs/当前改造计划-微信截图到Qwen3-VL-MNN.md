# 当前改造计划：微信截图 -> Qwen3-VL-MNN -> SME2 验证

更新时间：2026年6月8日

适用范围：`hear-wechat` 当前 Android 工程从原型骨架过渡到真实端侧多模态能力的改造阶段。

---

## 1. 当前目标

当前项目的核心目标已经从“先把基础 App 壳跑起来”切换为：

1. 监听微信聊天场景。
2. 获取微信聊天页面截图。
3. 将截图送入 `Qwen3-VL-MNN` 模型目录进行分析。
4. 在手机端展示结构化或半结构化理解结果。
5. 在模型真正跑通后，开始进行 SME2 能力验证。

一句话概括：

`微信前台 -> 截图 -> 聊天区 ROI -> Qwen3-VL-MNN -> 结果展示 -> SME2 对比验证`

---

## 2. 为什么当前要这样改

### 2.1 原始工程状态

最初的 Android 工程是一个适合演示方向的原型壳，具备：

1. Compose 首页
2. 无障碍服务骨架
3. 截图管理器
4. JNI 入口
5. VLM 分析入口

但它并没有真正连上可运行的 Qwen3-VL-MNN。

### 2.2 原始方案的问题

原始工程存在几个关键问题：

1. `MnnEngine` 以“单个 `.mnn` 文件”的方式加载模型，不适合 `qwen3-vl-mnn` 这种目录 bundle。
2. JNI 仍然是 stub 或单文件 `Interpreter::createFromFile()` 思路，无法直接加载 `config.json + visual.mnn + llm.mnn`。
3. `ScreenCaptureManager` 在 Activity 和 AccessibilityService 中各自实例化，但截图授权只在 Activity 那个实例上完成，导致权限状态无法共享。
4. App 虽然能展示“模型未加载”，但没有一个专门用于手动验证“截图 -> VLM 分析入口”的按钮。
5. `MNN` Android runtime 尚未真正编译并接入项目。

因此，当前改造的目标不是增加更多业务功能，而是先把“真实模型接入路径”修成一条正确的链。

---

## 3. 当前模型的真实形态

根目录下的 `qwen3-vl-mnn` 不是单一模型文件，而是一整个模型目录。

其结构类似：

```text
qwen3-vl-mnn/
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

这意味着：

1. 不能把它当成 `qwen3-vl-2b-int4.mnn` 单文件模型去加载。
2. 必须由 `config.json` 驱动整套视觉和文本推理流程。
3. 需要使用与 `MNN-LLM` / `Qwen3-VL-MNN` 相匹配的加载方式。

---

## 4. 当前改造原则

### 4.1 先打通入口，不先追求最终精度

优先打通：

1. 微信前台截图
2. 聊天区 ROI
3. 模型目录接入
4. JNI 调用链
5. 结果展示

在这条链真正跑通之前，不要过度优化 prompt、输出 JSON 清洗、自动回复等上层细节。

### 4.2 先让真实 runtime 接进来

在 `MNN` Android so 没接进项目之前，所有 VLM 功能都只能停留在 stub 或占位阶段。

因此先做：

1. 编译 Android `MNN` runtime
2. 链接 `libMNN.so`
3. 链接 `libMNN_Express.so`
4. 链接 `libllm.so`

### 4.3 先用手动触发验证

自动化触发截图分析当然更理想，但在当前阶段，先保住一个可控的“测试微信截图分析”按钮更重要。

只要手动测试入口能工作，说明主链已经基本成立。

---

## 5. 当前已完成的改造

截至当前，已经完成以下改造：

### 5.1 Android 工程层

1. 首页增加“测试微信截图分析”入口。
2. 首页增加“最近一次分析结果”展示区。
3. 运行状态中加入截图、VLM、Native/JNI 状态项。

### 5.2 截图能力层

1. `ScreenCaptureManager` 改成共享 `MediaProjection` 状态。
2. Activity 授权后，后续截图逻辑不再受实例隔离影响。

### 5.3 模型加载层

1. `MnnEngine` 已从“单文件模型加载”思路，切换为“模型目录 bundle 加载”思路。
2. 当前入口为：

```kotlin
loadModelBundle("qwen3-vl-mnn")
```

### 5.4 运行时层

1. 已在 Docker 内成功编译 Android `arm64-v8a` 的 MNN runtime。
2. 当前已确认产物包括：
   - `libMNN.so`
   - `libMNN_Express.so`
   - `libllm.so`
3. `hear-wechat` 的 CMake 已开始改为指向真实的 `MNN` Android build 目录。

---

## 6. 当前仍未完成的关键点

### 6.1 JNI 仍未真正接入 MNN-LLM

这是当前最大的未完成项。

虽然 runtime 已经编译出来，但 JNI 还没有从 stub 改成真正使用 `config.json` 的调用方式。

当前 JNI 仍然是以下旧思路：

1. `nativeInit(modelPath)`
2. `MNN::Interpreter::createFromFile(path)`

这只适合单个 `.mnn` 文件，不适合 `Qwen3-VL-MNN` 的 bundle 模式。

### 6.2 真实模型文件尚未正式接入 assets

当前工程中虽然已创建：

```text
app/src/main/assets/qwen3-vl-mnn/
```

但里面还需要放入真实模型文件，而不是只留占位文件。

### 6.3 SME2 还未开始真实验证

虽然设备已经通过 `/proc/cpuinfo` 验证支持：

1. `sme`
2. `sme2`

但当前还没有一条真正跑通的模型推理链，因此还无法做实际耗时、吞吐和稳定性验证。

---

## 7. 下一阶段改造计划

### 第一步：模型目录正式接入 Android assets

目标：

将根目录 `qwen3-vl-mnn` 中的真实模型文件复制到：

```text
hear-wechat/app/src/main/assets/qwen3-vl-mnn/
```

验收标准：

1. App 安装后 `filesDir/qwen3-vl-mnn/` 中可以看到完整模型目录。
2. `MnnEngine` 不再报 `Asset not available yet`。

### 第二步：MNN runtime 链接生效

目标：

确保 Android 构建时不再进入 `stub mode`，而是真正链接：

1. `libMNN.so`
2. `libMNN_Express.so`
3. `libllm.so`

验收标准：

1. CMake 配置输出明确表明找到 MNN 库。
2. App 启动时不再显示 “Native library not available yet, using stub mode”。

### 第三步：重写 JNI 初始化方式

目标：

将 JNI 从 `createFromFile(single_model)` 改为面向 `config.json` 的 `MNN-LLM` 模式。

验收标准：

1. `nativeInit()` 接收的是模型目录中的 `config.json`。
2. 能返回真实的初始化成功或失败结果。
3. 不再是固定 JSON 占位返回。

### 第四步：打通截图分析链

目标：

让“测试微信截图分析”能够：

1. 获取当前微信聊天页截图
2. 裁剪聊天区域
3. 调用真实的 Qwen3-VL-MNN
4. 返回可展示结果

验收标准：

1. 首页能展示最近一次真实分析结果。
2. 日志中能看到完整的分析开始和结束过程。

### 第五步：开始 SME2 验证

目标：

在模型真正跑通后，开始记录：

1. 单次截图分析耗时
2. 固定截图重复推理平均耗时
3. 温度与稳定性
4. 未来有条件时，比较开启与关闭 SME2 路径的差异

验收标准：

1. 有至少一页可用于比赛材料的实测表格。

---

## 8. 当前最重要的工程判断

当前阶段最重要的判断是：

问题已经不再是“App 壳能不能跑”，也不再是“是否支持 SME2”。

当前真正的核心问题是：

**如何让 Android JNI 正确调用 MNN-LLM 去加载并执行 `qwen3-vl-mnn/config.json`。**

只要这一步通了，后面：

1. 微信截图
2. 聊天理解
3. JSON 输出
4. SME2 计时验证

都会自然进入可推进状态。

---

## 9. 当前阶段的一句话执行策略

当前阶段不要再分散注意力去做：

1. 自动回复
2. 复杂 UI
3. 系统 TTS 兼容性深挖
4. 手写 SME2 intrinsic

而是聚焦做成这一件事：

`把 qwen3-vl-mnn 通过真实 MNN runtime 和 JNI 跑在手机上`

这是接下来几天里最关键的主线任务。
