#!/usr/bin/env python3
"""
TavernTTS 私人声线训练套件 (AutoDL 专版) - 第 2 步：全自动切音 + 阿里 FunASR 高精中文转写 + 音素预处理
用法：
  python3 2_prepare_dataset.py --input /root/autodl-tmp/raw_audio
"""
import argparse
import copy
import json
import os
import random
import re
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

# ModelScope 国内直连最稳，关闭代理避免绕行海外减速
for proxy_key in ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY"):
    os.environ.pop(proxy_key, None)

import librosa
import numpy as np
import soundfile as sf
import torch
from tqdm import tqdm

MELO_ROOT = "/root/autodl-tmp/MeloTTS"
if MELO_ROOT not in sys.path:
    sys.path.insert(0, MELO_ROOT)
    sys.path.insert(0, os.path.join(MELO_ROOT, "melo"))

AUDIO_EXTS = {".mp3", ".wav", ".flac", ".m4a", ".ogg", ".aac", ".opus", ".wma"}
TARGET_SR = 44100
MIN_SEC = 2.0
MAX_SEC = 10.2  # 严格小于 MeloTTS DistributedBucketSampler 上限 11.6s (1000 frames)
READABLE_ZH_EN_RE = re.compile(r"[\u4e00-\u9fffA-Za-z]")


def unpack_zips_if_any(input_dir: Path):
    for zpath in list(input_dir.glob("*.zip")):
        extract_sub = input_dir / ("_unzipped_" + zpath.stem)
        if not extract_sub.exists():
            print(f"📦 检测到压缩包 {zpath.name}，正在自动解压 ...")
            extract_sub.mkdir(parents=True, exist_ok=True)
            with zipfile.ZipFile(zpath, "r") as zf:
                zf.extractall(extract_sub)


def collect_audio_files(input_dir: Path):
    unpack_zips_if_any(input_dir)
    files = [
        p for p in sorted(input_dir.rglob("*"))
        if p.is_file() and p.suffix.lower() in AUDIO_EXTS and not p.name.startswith("._")
    ]
    return files


def decode_to_mono_44k(src_path: Path) -> np.ndarray:
    """使用 ffmpeg 解码任意音频格式为 44.1kHz 单声道 float32，比纯 librosa 快且兼容所有 MP3/M4A。"""
    tmp_wav = Path("/tmp/_taverntts_decode_tmp.wav")
    cmd = [
        "ffmpeg", "-y", "-v", "error",
        "-i", str(src_path),
        "-ac", "1", "-ar", str(TARGET_SR),
        "-f", "wav", str(tmp_wav)
    ]
    subprocess.run(cmd, check=True)
    y, _ = sf.read(str(tmp_wav), dtype="float32")
    try:
        tmp_wav.unlink()
    except OSError:
        pass
    return y


def slice_long_waveform(y: np.ndarray, sr: int = TARGET_SR):
    """在自然停顿处智能切分为 2.0s ~ 10.2s 的干净单句，并统一音量峰值避免忽大忽小。"""
    if len(y) < int(MIN_SEC * sr):
        return []

    intervals = librosa.effects.split(y, top_db=30, frame_length=2048, hop_length=512)
    if len(intervals) == 0:
        return []

    pad = int(0.08 * sr)
    merged = []
    cur_s, cur_e = int(intervals[0][0]), int(intervals[0][1])

    for nxt_s, nxt_e in intervals[1:]:
        nxt_s, nxt_e = int(nxt_s), int(nxt_e)
        gap_sec = (nxt_s - cur_e) / sr
        combined_sec = (nxt_e - cur_s) / sr
        cur_sec = (cur_e - cur_s) / sr

        if (cur_sec < 2.6 or gap_sec < 0.35) and combined_sec <= 9.2:
            cur_e = nxt_e
        else:
            merged.append((cur_s, cur_e))
            cur_s, cur_e = nxt_s, nxt_e
    merged.append((cur_s, cur_e))

    final_clips = []
    max_samples = int(MAX_SEC * sr)
    min_samples = int(MIN_SEC * sr)

    for s, e in merged:
        s = max(0, s - pad)
        e = min(len(y), e + pad)
        seg = y[s:e]

        # 若有极少数连续不换气超过 10.2 秒的长段，在中间能量最低谷处优雅切开
        while len(seg) > max_samples:
            win_lo = int(4.0 * sr)
            win_hi = min(len(seg) - min_samples, int(9.2 * sr))
            if win_hi <= win_lo:
                cut = int(7.5 * sr)
            else:
                hop = 512
                rms = librosa.feature.rms(y=seg[win_lo:win_hi], frame_length=2048, hop_length=hop)[0]
                best_frame = int(np.argmin(rms))
                cut = win_lo + best_frame * hop
            piece = seg[:cut]
            seg = seg[cut:]
            if len(piece) >= min_samples:
                final_clips.append(piece)

        if min_samples <= len(seg) <= max_samples:
            final_clips.append(seg)

    cleaned = []
    for clip in final_clips:
        rms_val = float(np.sqrt(np.mean(np.square(clip))))
        if rms_val < 0.004:
            continue  # 跳过纯底噪/呼吸杂音段
        peak = float(np.max(np.abs(clip)))
        if peak > 1e-4:
            clip = clip * (0.85 / peak)
        cleaned.append(clip)
    return cleaned


def main():
    parser = argparse.ArgumentParser(description="全自动切音 + FunASR 转写 + MeloTTS 音素预处理")
    parser.add_argument("--input", default="/root/autodl-tmp/raw_audio", help="存放原始 MP3/WAV 或 .zip 的目录")
    parser.add_argument("--dataset-dir", default="/root/autodl-tmp/dataset", help="输出训练数据集目录")
    parser.add_argument("--speaker", default="custom", help="内部说话人标识")
    args = parser.parse_args()

    in_dir = Path(args.input)
    ds_dir = Path(args.dataset_dir)
    wav_dir = ds_dir / "wavs"

    audio_files = collect_audio_files(in_dir)
    if not audio_files:
        print(f"❌ 在 {in_dir} 中没有找到任何音频文件 (.mp3/.wav/.flac/.m4a 或 .zip)！")
        print("👉 请先通过 AutoDL JupyterLab 左侧文件栏把音频或 zip 拖进 autodl-tmp/raw_audio 文件夹。")
        sys.exit(1)

    if ds_dir.exists():
        shutil.rmtree(ds_dir)
    wav_dir.mkdir(parents=True, exist_ok=True)

    print(f"🔪 [1/3] 共发现 {len(audio_files)} 个原始音频文件，正在自动切分为 2~10 秒干净语句 ...")
    clip_paths = []
    total_sec = 0.0
    clip_idx = 0
    for src in tqdm(audio_files, desc="切分音频"):
        try:
            y = decode_to_mono_44k(src)
            clips = slice_long_waveform(y, TARGET_SR)
            for c in clips:
                clip_idx += 1
                out_wav = wav_dir / f"clip_{clip_idx:05d}.wav"
                sf.write(str(out_wav), c, TARGET_SR, subtype="PCM_16")
                clip_paths.append(out_wav)
                total_sec += len(c) / TARGET_SR
        except Exception as e:
            print(f"⚠️ 跳过损坏音频 {src.name}: {e}")

    if len(clip_paths) < 20:
        print(f"❌ 切分后有效语音片段仅 {len(clip_paths)} 条（太少），请提供至少 10~30 分钟的清晰人声录音！")
        sys.exit(1)

    print(f"✅ 切分完成：{len(clip_paths)} 条片段，总时长 {total_sec / 60:.1f} 分钟。")
    print("🧠 [2/3] 正在加载阿里达摩院 FunASR (Paraformer-zh + 标点恢复) 进行 GPU 高精中文转写 ...")

    from funasr import AutoModel
    asr_model = AutoModel(
        model="paraformer-zh",
        punc_model="ct-punc",
        device="cuda:0" if torch.cuda.is_available() else "cpu",
        disable_update=True,
    )

    raw_meta_lines = []
    for wav_p in tqdm(clip_paths, desc="ASR 转写"):
        try:
            res = asr_model.generate(input=str(wav_p), batch_size_s=60)
            text = (res[0].get("text", "") if res else "").strip()
            # 过滤纯语气词/识别失败/语速异常片段
            readable_chars = READABLE_ZH_EN_RE.findall(text)
            dur = sf.info(str(wav_p)).duration
            cps = len(readable_chars) / max(dur, 0.5)
            if len(readable_chars) < 3 or cps < 0.7 or cps > 11.0:
                wav_p.unlink(missing_ok=True)
                continue
            if text[-1] not in "。！？!?.,，":
                text += "。"
            raw_meta_lines.append((str(wav_p), args.speaker, "ZH_MIX_EN", text))
        except Exception as e:
            print(f"⚠️ 转写跳过 {wav_p.name}: {e}")
            wav_p.unlink(missing_ok=True)

    del asr_model
    torch.cuda.empty_cache()

    print(f"📖 [3/3] 正在生成 MeloTTS 音素与声调序列 (共 {len(raw_meta_lines)} 条高质量语料) ...")
    from melo.text.cleaner import clean_text
    from melo.text.symbols import symbols, num_languages, num_tones

    symbol_set = set(symbols)
    cleaned_lines = []
    valid_sec = 0.0

    for wav_str, spk, lang, text in tqdm(raw_meta_lines, desc="音素对齐"):
        try:
            norm_text, phones, tones, word2ph = clean_text(text, lang)
            if not phones or len(phones) != len(tones) or len(phones) != sum(word2ph):
                continue
            if any(p not in symbol_set for p in phones):
                continue
            line = "{}|{}|{}|{}|{}|{}|{}\n".format(
                wav_str,
                spk,
                lang,
                norm_text,
                " ".join(phones),
                " ".join(str(t) for t in tones),
                " ".join(str(w) for w in word2ph),
            )
            cleaned_lines.append(line)
            valid_sec += sf.info(wav_str).duration
        except Exception:
            continue

    if len(cleaned_lines) < 16:
        print(f"❌ 音素对齐后仅剩 {len(cleaned_lines)} 条有效句子，请检查原始音频是否为清晰中文人声！")
        sys.exit(1)

    meta_cleaned_path = ds_dir / "metadata.list.cleaned"
    meta_cleaned_path.write_text("".join(cleaned_lines), encoding="utf-8")

    random.seed(52)
    shuffled = list(cleaned_lines)
    random.shuffle(shuffled)
    val_count = min(4, max(2, len(shuffled) // 25))
    val_lines = shuffled[:val_count]
    train_lines = shuffled[val_count:]

    train_path = ds_dir / "train.list"
    val_path = ds_dir / "val.list"
    train_path.write_text("".join(train_lines), encoding="utf-8")
    val_path.write_text("".join(val_lines), encoding="utf-8")

    base_cfg_path = Path(MELO_ROOT) / "melo" / "configs" / "config.json"
    cfg = json.loads(base_cfg_path.read_text(encoding="utf-8"))
    cfg["train"]["fp16_run"] = True
    cfg["train"]["learning_rate"] = 0.0002
    cfg["train"]["keep_ckpts"] = 3
    cfg["data"]["training_files"] = str(train_path)
    cfg["data"]["validation_files"] = str(val_path)
    cfg["data"]["n_speakers"] = 1
    cfg["data"]["spk2id"] = {args.speaker: 0}
    cfg["data"]["disable_bert"] = True  # 与手机端 sherpa-onnx 零损耗对齐！
    cfg["num_languages"] = num_languages
    cfg["num_tones"] = num_tones
    cfg["symbols"] = symbols

    out_cfg_path = ds_dir / "config.json"
    out_cfg_path.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")

    print("\n============================================================")
    print(f"🎉 数据集构建成功！")
    print(f"   • 有效训练句数：{len(train_lines)} 条 (+ 验证集 {len(val_lines)} 条)")
    print(f"   • 净有效干音时长：{valid_sec / 60:.1f} 分钟")
    print(f"   • 文本抽检预览：")
    for sample_line in train_lines[:5]:
        parts = sample_line.strip().split("|")
        print(f"     [{Path(parts[0]).name}] {parts[3]}")
    print("============================================================")
    print('👉 下一步开始训练并自动打包手机语音包：')
    print('   python3 3_train_and_export.py --name "博主声线" --epochs 100')


if __name__ == "__main__":
    main()
