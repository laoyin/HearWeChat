# 模型文件目录

此目录用于存放 AI 模型文件（.mnn 格式）。

## 需要放入的模型文件

1. **qwen3-vl-2b-int4.mnn** - Qwen3-VL 视觉语言模型（4bit 量化）
   - 来源：https://modelscope.cn/models/MNN/Qwen3-VL-2B-Instruct-MNN
   - 用途：截图理解、图片/表情/红包识别
   - 大小：约 1.2GB

2. **qwen3-0.6b-int4.mnn** - Qwen3 文本模型（4bit 量化）
   - 来源：MNN 官方或自行转换
   - 用途：摘要生成、回复建议
   - 大小：约 0.4GB

3. **paraformer-zh.mnn**（可选） - Paraformer 中文 ASR 模型
   - 来源：Sherpa-ONNX 或自行转换
   - 用途：语音识别
   - 大小：约 200MB

## 注意

- 这些文件不包含在版本控制中（见 .gitignore）
- 首次构建时会自动从 assets 复制到应用私有目录
- 模型文件较大，建议使用 Git LFS 或从 ModelScope 下载后手动放入
