# 极简听书台（PC 桌面网页版 + Android 独立客户端）

轻量、护眼、免费可扩展的个人电子书阅读与有声听书工具，支持本地 `.txt`（UTF-8 / GBK 自动防乱码）与 `.epub` 解析，提供多看风格阅读体验与多音源听书。

## 仓库结构

- [`pc/`](pc/) — Windows 本地网页版（纯 Python 标准库服务 + Edge-TTS / MiniMax / 硅基流动 / 自定义接口 + 批量导出手机 MP3 与 `.lrc` 同步歌词）
- [`android/`](android/) — Android 独立客户端（Kotlin 原生解析与锁屏后台听书服务 + 多看风触屏界面 + GitHub Releases 应用内自动更新，R8 瘦身版 APK 仅约 0.87 MB）

## 核心特性

- **多看式护眼阅读**：5 套纸张主题（玄墨夜读 / 纯黑深睡 / 柔暖米纸 / 豆沙护眼 / 羊皮古卷）、雅黑/书宋/楷体、精细排版、专注全屏、自动滚屏、全书极速搜索。
- **书签与划词笔记**：一键书签、3 色高亮与批注笔记、支持一键导出/分享 Markdown 读书笔记。
- **多音源与低延迟调度**：
  - 支持微软免费语音（PC）/ 手机自带离线语音（Android）、**MiniMax 海螺语音**、**硅基流动 CosyVoice2** 及任意 **OpenAI 兼容接口**；
  - 支持**按字数智能合并短段发送**（默认约 300 字，减少请求次数并提升连贯度）、应用内实时独立音量调节、段首尾淡入淡出防杂音、多音字纠音与本地磁盘缓存防重复扣费。
- **Android 应用内更新**：默认绑定本仓库 GitHub Releases，发布新 Tag（如 `v1.0.4`）并附上 `.apk` 即可在手机端一键检测、下载并覆盖安装。

## 快速开始

- **电脑端**：查看 [`pc/README.md`](pc/README.md)
- **安卓端**：查看 [`android/README.md`](android/README.md)，或前往 [Releases](https://github.com/Goochuu/audiobook/releases) 下载最新安装包。