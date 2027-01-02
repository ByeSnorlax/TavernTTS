#!/usr/bin/env bash
# ==============================================================================
# TavernTTS 私人声线训练套件 (AutoDL 专版) - 第 1 步：一键安装环境与预训练底模
# 适用镜像：AutoDL 官方 PyTorch 2.3.0 / 2.4.0 (Python 3.10+, CUDA 12.1)
# ==============================================================================
set -e

echo "============================================================"
echo "🚀 [1/4] 安装系统音频解码组件 (ffmpeg / libsndfile1) ..."
echo "============================================================"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq && apt-get install -y -qq ffmpeg libsndfile1 git curl unzip

echo "============================================================"
echo "🚀 [2/4] 配置清华 PyPI 国内高速镜像并安装 Python 依赖 ..."
echo "============================================================"
pip config set global.index-url https://pypi.tuna.tsinghua.edu.cn/simple

pip install --upgrade pip -q
pip install -q \
  "numpy<2.0" \
  scipy librosa soundfile audioread \
  pypinyin jieba cn2an inflect eng_to_ipa g2p_en unidic-lite nltk pyyaml \
  numba tensorboard loguru tqdm click cached_path \
  transformers huggingface_hub \
  onnx onnxruntime \
  modelscope funasr

mkdir -p /root/autodl-tmp/pretrained_melo
mkdir -p /root/autodl-tmp/raw_audio

echo "============================================================"
echo "🚀 [3/4] 拉取并补丁适配 MeloTTS 训练框架 (适配 PyTorch 2.4+ 与纯离线 ONNX) ..."
echo "============================================================"
MELO_DIR="/root/autodl-tmp/MeloTTS"
if [ ! -d "$MELO_DIR/.git" ]; then
  rm -rf "$MELO_DIR"
  if [ -f /etc/network_turbo ]; then
    source /etc/network_turbo || true
  fi
  git clone --depth=1 https://ghfast.top/https://github.com/myshell-ai/MeloTTS.git "$MELO_DIR" \
    || git clone --depth=1 https://github.com/myshell-ai/MeloTTS.git "$MELO_DIR"
fi

pip install -e "$MELO_DIR" --no-deps -q

# 自动修复 MeloTTS 在新版 PyTorch 2.4+ / 纯离线 ONNX 导出下的 3 个核心兼容问题：
python3 - <<'PY'
import os, re

melo_root = "/root/autodl-tmp/MeloTTS/melo"

# 1. 修复 PyTorch 2.4+/2.5+ torch.backends.cuda.sdp_kernel("flash") 报错，并确保训练结束必存 G_final.pth
train_py = os.path.join(melo_root, "train.py")
txt = open(train_py, "r", encoding="utf-8").read()
txt = txt.replace(
    'torch.backends.cuda.sdp_kernel("flash")',
    'getattr(torch.backends.cuda, "enable_flash_sdp", lambda x: None)(True)'
)
if "G_final.pth" not in txt:
    anchor = "for epoch in range(epoch_str, hps.train.epochs + 1):"
    # Append guaranteed final checkpoint save after epoch loop finishes on rank 0
    txt = txt.replace(
        'if __name__ == "__main__":',
        '''def _save_final_if_rank0(rank, net_g, optim_g, lr, epoch, model_dir):
    if rank == 0:
        utils.save_checkpoint(net_g, optim_g, lr, epoch, os.path.join(model_dir, "G_final.pth"))

if __name__ == "__main__":'''
    )
    # Hook right after the epoch for-loop
    lines = txt.splitlines()
    out_lines = []
    loop_indent = "    "
    in_epoch_loop = False
    inserted = False
    for line in lines:
        if "for epoch in range(epoch_str, hps.train.epochs + 1):" in line:
            in_epoch_loop = True
            loop_indent = line[:len(line) - len(line.lstrip())]
        elif in_epoch_loop and not inserted and (line.startswith("def ") or line.startswith("if __name__")):
            out_lines.append(f"{loop_indent}_save_final_if_rank0(rank, net_g, optim_g, hps.train.learning_rate, hps.train.epochs, hps.model_dir)")
            out_lines.append("")
            inserted = True
            in_epoch_loop = False
        out_lines.append(line)
    txt = "\n".join(out_lines)
open(train_py, "w", encoding="utf-8").write(txt)

# 2. 优化 data_utils.py: 当 disable_bert=True 时直接零向量短路，与手机端 sherpa-onnx 100% 零偏差对齐且免下 1.3GB BERT
du_py = os.path.join(melo_root, "data_utils.py")
du = open(du_py, "r", encoding="utf-8").read()
old_block = "        bert_path = wav_path.replace(\".wav\", \".bert.pt\")"
new_block = """        if self.disable_bert:
            bert = torch.zeros(1024, len(phone))
            ja_bert = torch.zeros(768, len(phone))
            return bert, ja_bert, torch.LongTensor(phone), torch.LongTensor(tone), torch.LongTensor(language)
        bert_path = wav_path.replace(".wav", ".bert.pt")"""
if "if self.disable_bert:\n            bert = torch.zeros(1024, len(phone))\n            ja_bert = torch.zeros(768, len(phone))\n            return" not in du:
    du = du.replace(old_block, new_block, 1)
    open(du_py, "w", encoding="utf-8").write(du)

print("✅ MeloTTS 源码补丁完成！")
PY

echo "============================================================"
echo "🚀 [4/4] 预下载 NLTK 英文词典与 MeloTTS 官方预训练底模 (G/D/DUR.pth) ..."
echo "============================================================"
if [ -f /etc/network_turbo ]; then
  source /etc/network_turbo || true
fi

python3 - <<'PY'
import os, urllib.request, nltk

for pkg in ["averaged_perceptron_tagger", "averaged_perceptron_tagger_eng", "cmudict"]:
    try:
        nltk.download(pkg, quiet=True)
    except Exception as e:
        print("nltk optional note:", pkg, e)

pre_dir = "/root/autodl-tmp/pretrained_melo"
os.makedirs(pre_dir, exist_ok=True)
urls = {
    "G.pth": "https://myshell-public-repo-host.s3.amazonaws.com/openvoice/basespeakers/pretrained/G.pth",
    "D.pth": "https://myshell-public-repo-host.s3.amazonaws.com/openvoice/basespeakers/pretrained/D.pth",
    "DUR.pth": "https://myshell-public-repo-host.s3.amazonaws.com/openvoice/basespeakers/pretrained/DUR.pth",
}
for name, url in urls.items():
    dest = os.path.join(pre_dir, name)
    if os.path.isfile(dest) and os.path.getsize(dest) > 10_000_000:
        print(f"  ✓ 已存在 {name} ({os.path.getsize(dest)//1048576} MB)")
        continue
    print(f"  ⬇️ 正在下载官方底模 {name} ...")
    urllib.request.urlretrieve(url, dest)
    print(f"  ✓ 下载完成 {name} ({os.path.getsize(dest)//1048576} MB)")
PY

echo ""
echo "🎉 环境安装全部完成！"
echo "👉 下一步：把清洗好无 BGM 的博主干音 MP3/WAV（或压缩包 .zip）上传到 /root/autodl-tmp/raw_audio/ 目录，"
echo "   然后运行：python3 2_prepare_dataset.py"
