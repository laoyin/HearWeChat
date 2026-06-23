# 项目名称：听·见微信

面向视障用户的端侧微信消息听读与语音交互助手

目标设备：REDMI K90 Max / 天玑 9500 / 16GB RAM / Armv9.3-A SME2

提交阶段：初赛方案 + 原型演示

---

## 1. 项目概述

「听·见微信」是一款面向视障和盲人用户的手机本地 AI 助手。它通过 Android 无障碍能力读取微信聊天界面中的文本内容，并在遇到图片、表情包、红包、复杂排版等传统读屏难以处理的内容时，调用本地运行的 Qwen3-VL 视觉语言模型进行截图理解，再通过语音播报和语音输入完成消息听读、摘要和回复建议。

项目核心目标不是替代微信，而是在不上传聊天内容、不依赖云端服务的前提下，为视障用户补足「看不见图形界面」和「难以理解富媒体消息」这两个关键缺口。

### 一句话价值

让视障用户在手机本地安全地「听见」微信消息，并理解图片、表情包、红包等 TalkBack 难以覆盖的内容。

### 初赛 MVP 范围

初赛优先交付一个稳定、可录屏演示的核心闭环：

1. 检测微信聊天界面。
2. 读取新消息文本。
3. 对新消息去重。
4. 使用 TTS 播报。
5. 遇到图片/表情/红包等节点不足场景时，触发 Qwen3-VL 截图理解。
6. 支持用户语音输入，生成一条短回复建议。

自动点击发送消息属于增强能力，初赛演示中将优先展示「生成回复建议」和「用户确认后发送」，降低误发风险。

---

## 2. 场景价值与创新点

### 用户痛点

| 痛点 | 当前体验 | 本项目改进 |
|---|---|---|
| 文本消息多 | TalkBack 可读，但群聊轰炸时效率低 | 自动去重与摘要，只播报新增和关键内容 |
| 图片/表情包 | 传统读屏通常只能读出「图片」或无有效信息 | 本地 VLM 识别图片大意并播报 |
| 红包/视频/复杂卡片 | UI 节点不稳定，信息缺失 | 截图理解作为增强兜底 |
| 隐私敏感 | 聊天内容不适合上传云端 | 模型和推理在手机本地完成 |
| 回复困难 | 盲人输入和定位发送按钮成本高 | 语音输入 + 短回复建议 + 可选辅助发送 |

### 创新亮点

1. 视障微信场景具备真实社会价值，评委容易理解痛点。
2. 「无障碍节点读取 + 多模态截图理解」的双层架构兼顾速度和能力。
3. 端侧运行 Qwen3-VL，隐私保护与比赛方向高度契合。
4. 利用 MNN 部署 Qwen 模型，贴合赛事对端侧模型和 MNN 框架的要求。
5. 将 SME2 优化作为可量化技术验证点，而不是只停留在概念描述。
6. 初赛 MVP 可控，演示链路清晰，便于在 6 月 22 日前完成。

---

## 3. 比赛契合度

| 比赛要求 | 本项目设计 | 契合度 |
|---|---|---|
| 手机端创意 AI 应用 | Android 本地助手，运行在手机上 | 高 |
| 基于 Qwen 端侧模型 | Qwen3-VL-2B-Instruct-MNN + Qwen3-0.6B 文本模型 | 高 |
| 使用 MNN 框架 | 模型推理层基于 MNN / MNN-LLM | 高 |
| 鼓励 SME2 优化 | 在天玑 9500 上测试 SME2 与非 SME2 路径性能差异 | 中高 |
| 创意与实用 | 服务视障用户的高频沟通场景 | 高 |
| 原型演示 | 可通过录屏展示微信消息读取、播报、图片理解 | 高 |

---

## 4. 技术架构

```text
┌────────────────────────────────────────────┐
│ Android App / 辅助设置界面                  │
│ 悬浮开关、播报状态、权限引导、测试入口       │
└─────────────────────┬──────────────────────┘
                      │
┌─────────────────────▼──────────────────────┐
│ Android AccessibilityService                │
│ 读取微信文本节点、监听窗口变化、模拟确认操作 │
└─────────────┬─────────────────────┬────────┘
              │                     │
              │ 文本节点             │ 截图请求
              ▼                     ▼
┌─────────────────────────┐   ┌──────────────────────────┐
│ 消息解析与去重模块       │   │ MediaProjection 截图模块   │
│ sender/content/type/hash │   │ ROI 裁剪、缩放、预处理     │
└─────────────┬───────────┘   └─────────────┬────────────┘
              │                             │
              │                             ▼
              │                 ┌──────────────────────────┐
              │                 │ MNN + Qwen3-VL-2B         │
              │                 │ 图片/表情/红包/复杂界面理解 │
              │                 └─────────────┬────────────┘
              │                               │
              └──────────────┬────────────────┘
                             ▼
┌────────────────────────────────────────────┐
│ 语音交互层                                  │
│ TTS 播报、Sherpa-ONNX ASR、Qwen3-0.6B 回复建议 │
└────────────────────────────────────────────┘
```

### 双层识别策略

第一层是 AccessibilityService 文本节点读取，负责高频、低延迟、低功耗的基础消息播报。

第二层是 Qwen3-VL 截图理解，只在文本节点不足或富媒体内容出现时触发。这样可以避免每条消息都跑多模态模型，降低延迟、功耗和发热风险。

---

## 5. 核心技术选型

| 模块 | 技术选型 | 说明 |
|---|---|---|
| 视觉语言模型 | Qwen3-VL-2B-Instruct-MNN，4bit 量化 | 用于截图理解、图片描述、复杂界面解析 |
| 文本模型 | Qwen3-0.6B 量化模型 | 用于摘要、回复建议、意图改写 |
| 推理框架 | MNN / MNN-LLM | 端侧部署，符合比赛方向 |
| SME2 验证 | 天玑 9500 + MNN 3.3+ | 重点验证矩阵计算加速效果 |
| 语音识别 | Sherpa-ONNX / Paraformer 中文模型 | 端侧离线 ASR |
| 语音播报 | Android 系统 TTS | 减少模型体积，保证可用性 |
| 无障碍能力 | AccessibilityService | 读取节点、监听窗口、辅助确认 |
| 截图能力 | MediaProjection | 获取微信界面截图供 VLM 分析 |
| App 开发 | Kotlin + Jetpack Compose + C++ JNI | UI 与原生推理桥接 |

---

## 6. 关键流程

### 6.1 新消息听读

```text
微信窗口变化
→ AccessibilityService 读取节点
→ 提取 sender / content / type
→ 与历史消息 hash 比对
→ 只保留新增消息
→ TTS 播报
```

### 6.2 富媒体理解

```text
检测到图片/表情/红包/未知节点
→ MediaProjection 截图
→ 裁剪聊天区域 ROI
→ MNN 调用 Qwen3-VL
→ 输出结构化结果
→ TTS 播报：「对方发来一张图片，内容大致是……」
```

### 6.3 语音回复建议

```text
用户说出回复意图
→ Sherpa-ONNX 转文字
→ Qwen3-0.6B 根据上下文生成 50 字以内回复
→ TTS 复述待发送内容
→ 用户确认
→ 可选：辅助填入输入框并发送
```

# HearWeChat

`HearWeChat` is an Android accessibility prototype for WeChat. It combines:

- accessibility service based message reading
- notification listening
- screen capture via `MediaProjection`
- local screenshot understanding with `Qwen3-VL-MNN`
- automatic reply / send flow experiments

The current goal is to help visually impaired users read recent WeChat content and trigger local multimodal understanding on-device.

## Project Structure

- `app/`: Android application source code
- `docs/`: design notes, integration notes, and project plans
- `benchmark/`: benchmarking related code or experiments

## Tech Stack

- Android SDK 34
- Kotlin + Jetpack Compose
- JNI / CMake integration
- MNN model runtime
- `Qwen3-VL-MNN` model bundle loaded from `assets`

## Requirements

- Android Studio with Android SDK 34
- JDK 17
- Android device with `arm64-v8a`
- WeChat installed on the test device

## Local Model Assets

The app expects a model bundle under:

```text
app/src/main/assets/qwen3-vl-mnn/
```

This directory contains very large model files and is intentionally ignored by git.

Typical files include:

```text
config.json
configuration.json
llm_config.json
llm.mnn
llm.mnn.json
llm.mnn.weight
tokenizer.txt
visual.mnn
visual.mnn.weight
```

If you are setting up the project on a new machine, place the required model files into that directory before running the app.

## Build

Open the `hear-wechat` directory in Android Studio, then sync Gradle and run the `app` module on a physical device.

You can also build from the command line:

```bash
./gradlew assembleDebug
```

On Windows PowerShell:

```powershell
.\gradlew.bat assembleDebug
```

## Current Capabilities

- read WeChat message text through accessibility events
- listen for WeChat notifications
- capture the current screen after `MediaProjection` authorization
- send screenshots into the local VLM analysis pipeline
- attempt automated send / reply flows in a WeChat chat page

## Notes

- Model files are not committed to the repository.
- The VLM integration path is present, but some native inference pieces may still be under active development.
- A physical Android device is recommended for testing because the workflow depends on accessibility, notifications, and screen capture.
