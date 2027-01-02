# 🎤 TavernTTS 私人定制离线声线 — AutoDL 一键炼声套件

本目录为 **TavernTTS v1.0.9+** 配套的 **AutoDL 云端显卡 3 步全自动炼声脚本**。只需准备 **20~45 分钟**无背景音乐的干净人声 MP3/WAV（打包为 `.zip`），租一张 AutoDL `RTX 4090`（全程约 30~50 分钟，花费约 **2~3 元**），即可导出纯手机离线运行的 `TavernTTS_VoicePack_xxx.zip` 语音包！

## AutoDL 镜像与机型推荐
- **显卡**：单卡 `RTX 4090 (24GB)`（性价比最高，训练最快）
- **基础镜像**：`PyTorch` -> `2.3.0` 或 `2.4.0` -> `Python 3.10 / 3.11` -> `CUDA 12.1`

## 三条命令全自动流水线（在 AutoDL `JupyterLab -> 终端` 中运行）

### 1. 拉取脚本并安装环境（约 3~5 分钟）
```bash
git clone https://ghfast.top/https://github.com/ByeSnorlax/TavernTTS.git /root/TavernTTS && cd /root/TavernTTS/tools/autodl-custom-voice && bash 1_install_env.sh
```

### 2. 上传干音并自动切音 + 阿里 FunASR 中文转写（约 2~4 分钟）
先在 JupyterLab 左侧双击进入 `autodl-tmp/raw_audio` 文件夹，把电脑上准备好的 `raw_audio.zip`（或 MP3/WAV 文件）拖进去上传完成，然后执行：
```bash
cd /root/TavernTTS/tools/autodl-custom-voice && python3 2_prepare_dataset.py --input /root/autodl-tmp/raw_audio
```

### 3. 一键微调训练 + 导出手机离线包 + 自动关机省钱（约 25~45 分钟）
```bash
cd /root/TavernTTS/tools/autodl-custom-voice && python3 3_train_and_export.py --name "专属声线" --epochs 100 --shutdown
```
> 注：加上 `--shutdown` 后，打包完成会自动关机停止 GPU 计费。关机后在 AutoDL 控制台点 **「更多 -> 无卡模式开机」**（仅 ¥0.1/小时），进 JupyterLab `autodl-tmp` 目录即可先双击 `preview_test.wav` 试听，再右键下载 `TavernTTS_VoicePack_专属声线.zip`！

## 导入手机 TavernTTS
1. 将 `TavernTTS` 更新至 **v1.0.9+**（在 App 顶部点「检测更新」即可一键升级）。
2. 把 `TavernTTS_VoicePack_专属声线.zip` 发送到手机。
3. 打开 `TavernTTS -> 模型库 -> 🎤 从手机导入私人训练语音包 (.zip)` 选择该压缩包，App 会自动解压校验并切换为私人声线引擎！
4. 如需旁白继续用晓晓、只让角色台词用私人声线，在 `控制台` 打开 **「🎭 仅角色对白用私人声线（旁白继续用晓晓）」** 即可。
