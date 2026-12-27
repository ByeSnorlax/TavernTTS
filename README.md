# 🔊 TavernTTS

专为 **TauriTavern (Android)** 与 **开源《阅读》(Legado)** 打造的现代原生 Android 本地/云端双擎语音合成（TTS）与蓝牙播控应用，用于彻底替代已停更的 MultiTTS。

## ✨ 核心特性

1. **纯本地离线主力引擎 (`sherpa-onnx v2.0.4` + `Kokoro-v1.1-zh`)**
   - 支持 **103 位中英男女发音人**（55 位中文女声 `zf_*` + 45 位中文男声 `zm_*` + 英文音色），骁龙 8 Gen 3 离线合成速度达 **8~12 倍实时**，零流量、不发热。
   - App 内置多线路加速下载器（FP32 满血版 348MB / INT8 轻量版 140MB）与本地 `.tar.bz2` / `.zip` 离线导入。
2. **免费免 Key 云端满血晓晓副引擎 (`Edge ReadAloud`)**
   - 内置 `Sec-MS-GEC v2` 动态握手协议，直连微软云端满血版 `晓晓`、`晓伊`、`晓涵`、`云希`、`云健` 等音色，断网自动无缝降级回本地 `Kokoro` 引擎。
3. **动态角色名与多音字高优词典（物理杜绝断词）**
   - 酒馆朗读时自动同步当前角色卡人物名至 C++ 最长匹配词典（`user_dynamic_lexicon.txt`），根治 `刘涛手/指`、`诸铭扬望/过来` 等人名粘连拆词及 40+ 组 AI 小说高频多音字（如 `摩挲→mó suō`）。
4. **旁白 / 对话独立音色 & 独立基准语速对齐**
   - 旁白与对话各自拥有独立的音色、基准语速系数与基准音量系数，完美消除不同发音人天生语速快慢不一的问题。
5. **双通道接入 + 蓝牙耳机 / 锁屏原生播控**
   - **酒馆专属极速通道 (`127.0.0.1:8775` HTTP + WebSocket)**：原生 `AudioTrack` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` + `MediaSession`，锁屏通知栏与蓝牙耳机单击暂停/双击下一段/三击上一段实时双向同步酒馆页面蓝底高亮。
   - **Android 系统标准 `TextToSpeechService`**：可在手机「系统设置 → 文字转语音 → 首选引擎」中直接设为 `TavernTTS`，供《阅读》等任意第三方应用全局调用。

## 📥 下载安装

直接前往右侧 **[Releases](https://github.com/ByeSnorlax/TavernTTS/releases)** 下载最新编译签名的 `TavernTTS-v1.0.0-arm64-v8a.apk` 安装即可。
