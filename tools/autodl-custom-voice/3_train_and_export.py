#!/usr/bin/env python3
"""
TavernTTS 私人声线训练套件 (AutoDL 专版) - 第 3 步：一键微调训练 + 导出 sherpa-onnx 手机离线包 + 试听验证
用法：
  python3 3_train_and_export.py --name "某某博主" --epochs 100
  (可选加 --shutdown 参数：打包完 .zip 后自动关机停止 AutoDL 计费！)
"""
import argparse
import glob
import json
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from pathlib import Path
from typing import Any, Dict

import jieba
import onnx
import onnxruntime as ort
import soundfile as sf
import torch

MELO_ROOT = "/root/autodl-tmp/MeloTTS"
MELO_PKG_DIR = os.path.join(MELO_ROOT, "melo")
if MELO_ROOT not in sys.path:
    sys.path.insert(0, MELO_ROOT)
    sys.path.insert(0, MELO_PKG_DIR)


def pick_best_checkpoint(model_dir: Path) -> Path:
    final_p = model_dir / "G_final.pth"
    if final_p.is_file():
        return final_p
    candidates = list(model_dir.glob("G_*.pth"))
    if not candidates:
        raise FileNotFoundError(f"在 {model_dir} 中未找到 G_*.pth 模型权重！")

    def step_num(p: Path) -> int:
        m = re.search(r"G_(\d+)\.pth$", p.name)
        return int(m.group(1)) if m else 0

    return sorted(candidates, key=step_num)[-1]


def export_melo_to_sherpa_onnx(config_path: Path, ckpt_path: Path, export_dir: Path, voice_name: str):
    """
    严格按照 k2-fsa/sherpa-onnx v2.0.4 `scripts/melo-tts/export-onnx.py` 与 `melo-tts-lexicon.cc`
    二进制契约导出 model.onnx + lexicon.txt + tokens.txt + voice_meta.json。
    """
    from melo.api import TTS
    from melo.text import language_id_map, language_tone_start_map
    from melo.text.chinese import pinyin_to_symbol_map
    from melo.text.english import eng_dict, refine_syllables
    from pypinyin import Style, lazy_pinyin, phrases_dict, pinyin_dict

    for k, v in list(pinyin_to_symbol_map.items()):
        if isinstance(v, str):
            pinyin_to_symbol_map[k] = v.split()

    def get_initial_final_tone(word: str):
        initials = lazy_pinyin(word, neutral_tone_with_five=True, style=Style.INITIALS)
        finals = lazy_pinyin(word, neutral_tone_with_five=True, style=Style.FINALS_TONE3)
        ans_phone, ans_tone = [], []
        for c, v in zip(initials, finals):
            v_without_tone = v[:-1]
            if not v or v[-1] not in "12345":
                return [], []
            tone = v[-1]
            pinyin = c + v_without_tone
            if c:
                v_rep_map = {"uei": "ui", "iou": "iu", "uen": "un"}
                if v_without_tone in v_rep_map:
                    pinyin = c + v_rep_map[v_without_tone]
            else:
                pinyin_rep_map = {"ing": "ying", "i": "yi", "in": "yin", "u": "wu"}
                if pinyin in pinyin_rep_map:
                    pinyin = pinyin_rep_map[pinyin]
                else:
                    single_rep_map = {"v": "yu", "e": "e", "i": "y", "u": "w"}
                    if pinyin and pinyin[0] in single_rep_map:
                        pinyin = single_rep_map[pinyin[0]] + pinyin[1:]
            if pinyin not in pinyin_to_symbol_map:
                return [], []
            phone = pinyin_to_symbol_map[pinyin]
            ans_phone += phone
            ans_tone += [tone] * len(phone)
        return ans_phone, ans_tone

    export_dir.mkdir(parents=True, exist_ok=True)
    tokens_file = export_dir / "tokens.txt"
    lexicon_file = export_dir / "lexicon.txt"
    onnx_file = export_dir / "model.onnx"

    print("📦 [导出 1/3] 正在生成中英双语词典 lexicon.txt 与 tokens.txt ...")
    model = TTS(
        language="ZH",
        device="cpu",
        use_hf=False,
        config_path=str(config_path),
        ckpt_path=str(ckpt_path),
    )

    with open(tokens_file, "w", encoding="utf-8") as f:
        for idx, sym in enumerate(model.hps["symbols"]):
            f.write(f"{sym} {idx}\n")

    word_dict = pinyin_dict.pinyin_dict
    phrases = phrases_dict.phrases_dict
    written_keys = set()

    with open(lexicon_file, "w", encoding="utf-8") as f:
        for word in eng_dict:
            w_low = word.lower()
            if " " in w_low or w_low in written_keys:
                continue
            phones, tones = refine_syllables(eng_dict[word])
            tones = [str(t + language_tone_start_map["EN"]) for t in tones]
            if len(phones) == len(tones) and len(phones) > 0:
                f.write(f"{w_low} {' '.join(phones)} {' '.join(tones)}\n")
                written_keys.add(w_low)

        for key in word_dict:
            if not (0x4E00 <= key <= 0x9FA5):
                continue
            w = chr(key)
            if w in written_keys:
                continue
            phone, tone = get_initial_final_tone(w)
            if phone and len(phone) == len(tone):
                f.write(f"{w} {' '.join(phone)} {' '.join(tone)}\n")
                written_keys.add(w)

        for w in phrases:
            if " " in w or w in written_keys:
                continue
            phone, tone = get_initial_final_tone(w)
            if phone and len(phone) == len(tone):
                f.write(f"{w} {' '.join(phone)} {' '.join(tone)}\n")
                written_keys.add(w)

    class ModelWrapper(torch.nn.Module):
        def __init__(self, tts_model):
            super().__init__()
            self.model = tts_model
            self.lang_id = language_id_map[tts_model.language]

        def forward(self, x, x_lengths, tones, sid, noise_scale, length_scale, noise_scale_w):
            bert = torch.zeros(x.shape[0], 1024, x.shape[1], dtype=torch.float32)
            ja_bert = torch.zeros(x.shape[0], 768, x.shape[1], dtype=torch.float32)
            lang_id = torch.zeros_like(x)
            lang_id[:, 1::2] = self.lang_id
            return self.model.model.infer(
                x=x,
                x_lengths=x_lengths,
                sid=sid,
                tone=tones,
                language=lang_id,
                bert=bert,
                ja_bert=ja_bert,
                noise_scale=noise_scale,
                noise_scale_w=noise_scale_w,
                length_scale=length_scale,
            )[0]

    print("📦 [导出 2/3] 正在转换 PyTorch 权重至移动端 ONNX 计算图 ...")
    wrapper = ModelWrapper(model).eval()
    x = torch.randint(low=1, high=10, size=(1, 60), dtype=torch.int64)
    x_lengths = torch.tensor([60], dtype=torch.int64)
    tones = torch.zeros_like(x)
    spk_id = int(list(model.hps.data.spk2id.values())[0])
    sid = torch.tensor([spk_id], dtype=torch.int64)
    noise_scale = torch.tensor([0.6], dtype=torch.float32)
    length_scale = torch.tensor([1.0], dtype=torch.float32)
    noise_scale_w = torch.tensor([0.8], dtype=torch.float32)

    torch.onnx.export(
        wrapper,
        (x, x_lengths, tones, sid, noise_scale, length_scale, noise_scale_w),
        str(onnx_file),
        opset_version=17,
        input_names=["x", "x_lengths", "tones", "sid", "noise_scale", "length_scale", "noise_scale_w"],
        output_names=["y"],
        dynamic_axes={
            "x": {0: "N", 1: "L"},
            "x_lengths": {0: "N"},
            "tones": {0: "N", 1: "L"},
            "y": {0: "N", 1: "S", 2: "T"},
        },
    )

    meta_data: Dict[str, Any] = {
        "model_type": "melo-vits",
        "comment": "melo",
        "version": 2,
        "language": "Chinese + English",
        "add_blank": int(model.hps.data.add_blank),
        "n_speakers": int(model.hps.data.n_speakers),
        "jieba": 1,
        "sample_rate": int(model.hps.data.sampling_rate),
        "bert_dim": 1024,
        "ja_bert_dim": 768,
        "speaker_id": spk_id,
        "lang_id": language_id_map[model.language],
        "tone_start": language_tone_start_map[model.language],
        "voice_name": voice_name,
    }
    onnx_proto = onnx.load(str(onnx_file))
    while len(onnx_proto.metadata_props):
        onnx_proto.metadata_props.pop()
    for k, v in meta_data.items():
        prop = onnx_proto.metadata_props.add()
        prop.key = k
        prop.value = str(v)
    onnx.save(onnx_proto, str(onnx_file))

    (export_dir / "voice_meta.json").write_text(
        json.dumps(
            {
                "name": voice_name,
                "engine": "melo-vits",
                "sample_rate": int(model.hps.data.sampling_rate),
                "created_at": time.strftime("%Y-%m-%d %H:%M:%S"),
            },
            indent=2,
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    print("🎧 [导出 3/3] 正在用纯 CPU ONNX Runtime 合成试听音频 preview_test.wav 验证正确性 ...")
    verify_onnx_synthesis(export_dir, Path("/root/autodl-tmp/preview_test.wav"))


def verify_onnx_synthesis(export_dir: Path, out_wav: Path):
    tokens = {}
    for line in (export_dir / "tokens.txt").read_text(encoding="utf-8").splitlines():
        parts = line.split()
        if len(parts) == 2:
            tokens[parts[0]] = int(parts[1])

    lex = {}
    for line in (export_dir / "lexicon.txt").read_text(encoding="utf-8").splitlines():
        sp = line.split()
        if len(sp) >= 3 and ((len(sp) - 1) % 2 == 0):
            half = (len(sp) - 1) // 2
            lex[sp[0]] = ([tokens[p] for p in sp[1 : 1 + half]], [int(t) for t in sp[1 + half :]])
    for p in ["!", "?", "…", ",", ".", "'", "-"]:
        if p in tokens:
            lex[p] = ([tokens[p]], [0])

    sample_text = "哑光黑胡桃木房门在身后沉稳合拢，你好呀，这是专为你训练的手机本地离线声音。"
    norm = sample_text.replace("，", ",").replace("。", ".").replace("！", "!").replace("？", "?")
    ph_ids, tn_ids = [], []
    for word in jieba.cut(norm, HMM=True):
        if word in lex:
            p, t = lex[word]
            ph_ids += p
            tn_ids += t
        else:
            for ch in word:
                if ch in lex:
                    p, t = lex[ch]
                    ph_ids += p
                    tn_ids += t

    sess = ort.InferenceSession(str(export_dir / "model.onnx"), providers=["CPUExecutionProvider"])
    meta = sess.get_modelmeta().custom_metadata_map
    if int(meta.get("add_blank", "1")):
        bp = [0] * (2 * len(ph_ids) + 1)
        bt = [0] * (2 * len(tn_ids) + 1)
        bp[1::2] = ph_ids
        bt[1::2] = tn_ids
        ph_ids, tn_ids = bp, bt

    import numpy as np
    x = np.array([ph_ids], dtype=np.int64)
    tones = np.array([tn_ids], dtype=np.int64)
    x_len = np.array([x.shape[1]], dtype=np.int64)
    sid = np.array([int(meta.get("speaker_id", "0"))], dtype=np.int64)
    ns = np.array([0.6], dtype=np.float32)
    ls = np.array([1.0], dtype=np.float32)
    nsw = np.array([0.8], dtype=np.float32)

    audio = sess.run(
        ["y"],
        {
            "x": x,
            "x_lengths": x_len,
            "tones": tones,
            "sid": sid,
            "noise_scale": ns,
            "length_scale": ls,
            "noise_scale_w": nsw,
        },
    )[0][0][0]
    sf.write(str(out_wav), audio, int(meta.get("sample_rate", "44100")))
    print(f"✅ 试听文件已生成：{out_wav} (在 JupyterLab 左侧双击即可直接在浏览器试听！)")


def main():
    parser = argparse.ArgumentParser(description="一键微调 MeloTTS 并导出 TavernTTS 手机离线语音包")
    parser.add_argument("--name", default="私人定制声线", help="显示在 TavernTTS App 内的音色名称")
    parser.add_argument("--epochs", type=int, default=100, help="训练轮数 (20~45分钟素材推荐 80~120 轮)")
    parser.add_argument("--batch-size", type=int, default=16, help="24G 显存 (RTX 4090) 推荐 16；12G 显存可改 8")
    parser.add_argument("--dataset-dir", default="/root/autodl-tmp/dataset", help="第 2 步生成的数据集目录")
    parser.add_argument("--export-only", action="store_true", help="跳过训练，直接导出已有最新检查点")
    parser.add_argument("--shutdown", action="store_true", help="打包完成后自动关机停止 AutoDL 计费")
    args = parser.parse_args()

    ds_dir = Path(args.dataset_dir)
    cfg_path = ds_dir / "config.json"
    train_list = ds_dir / "train.list"
    if not cfg_path.is_file() or not train_list.is_file():
        print("❌ 未找到预处理数据集，请先运行：python3 2_prepare_dataset.py")
        sys.exit(1)

    num_train = len([l for l in train_list.read_text(encoding="utf-8").splitlines() if l.strip()])
    safe_bs = min(args.batch_size, max(2, num_train // 3))
    steps_per_epoch = max(1, num_train // safe_bs)
    total_steps = steps_per_epoch * args.epochs
    eval_interval = max(50, min(500, total_steps // 4))

    cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
    cfg["train"]["epochs"] = args.epochs
    cfg["train"]["batch_size"] = safe_bs
    cfg["train"]["eval_interval"] = eval_interval
    cfg["train"]["log_interval"] = max(10, steps_per_epoch // 2)
    cfg_path.write_text(json.dumps(cfg, indent=2, ensure_ascii=False), encoding="utf-8")

    model_name = "taverntts_custom"
    logs_model_dir = Path(MELO_PKG_DIR) / "logs" / model_name
    logs_model_dir.mkdir(parents=True, exist_ok=True)
    # 同步最新超参到 logs/<model>/config.json，防止 resume 时读取旧 epochs
    shutil.copyfile(str(cfg_path), str(logs_model_dir / "config.json"))

    if not args.export_only:
        pre_dir = Path("/root/autodl-tmp/pretrained_melo")
        cmd = [
            "torchrun",
            "--nproc_per_node=1",
            "--master_port=10955",
            "train.py",
            "-c", str(cfg_path),
            "-m", model_name,
        ]
        if (pre_dir / "G.pth").is_file():
            cmd += ["--pretrain_G", str(pre_dir / "G.pth")]
        if (pre_dir / "D.pth").is_file():
            cmd += ["--pretrain_D", str(pre_dir / "D.pth")]
        if (pre_dir / "DUR.pth").is_file():
            cmd += ["--pretrain_dur", str(pre_dir / "DUR.pth")]

        print("============================================================")
        print(f"🔥 开始 GPU 微调训练：{args.name}")
        print(f"   • 语料条数: {num_train} | BatchSize: {safe_bs} | 总轮数: {args.epochs} (约 {total_steps} 步)")
        print("============================================================")
        subprocess.run(cmd, cwd=MELO_PKG_DIR, check=True)

    best_ckpt = pick_best_checkpoint(logs_model_dir)
    print(f"✅ 选中最优检查点：{best_ckpt}，开始导出手机离线包 ...")

    safe_slug = re.sub(r"[^\w\u4e00-\u9fff\-]+", "_", args.name).strip("_") or "custom_voice"
    export_dir = Path("/root/autodl-tmp") / f"export_{safe_slug}"
    if export_dir.exists():
        shutil.rmtree(export_dir)

    export_melo_to_sherpa_onnx(cfg_path, best_ckpt, export_dir, args.name)

    zip_path = Path("/root/autodl-tmp") / f"TavernTTS_VoicePack_{safe_slug}.zip"
    if zip_path.exists():
        zip_path.unlink()

    print(f"🗜️ 正在打包手机一键导入包：{zip_path.name} ...")
    with zipfile.ZipFile(zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
        for fname in ["model.onnx", "lexicon.txt", "tokens.txt", "voice_meta.json"]:
            fpath = export_dir / fname
            if fpath.is_file():
                zf.write(fpath, arcname=fname)

    size_mb = zip_path.stat().st_size / 1048576
    print("\n============================================================")
    print(f"🎉🎉 全部大功告成！手机离线语音包已生成：")
    print(f"   📦 文件路径：{zip_path} ({size_mb:.1f} MB)")
    print(f"   🎧 试听音频：/root/autodl-tmp/preview_test.wav")
    print("👉 在 JupyterLab 左侧进入 autodl-tmp 文件夹：")
    print("   1) 双击 preview_test.wav 可先听效果；")
    print(f"   2) 右键 {zip_path.name} -> Download 下载到电脑/手机；")
    print("   3) 打开手机 TavernTTS ->「模型库」->「🎤 从手机导入私人训练语音包 (.zip)」即可！")
    print("============================================================")

    if args.shutdown:
        print("💤 已开启 --shutdown 自动关机省钱保护：5 秒后自动关闭 AutoDL 实例（后续下载文件只需在控制台点「更多 -> 无卡模式开机」每小时仅 0.1 元）...")
        time.sleep(5)
        subprocess.run(["/usr/bin/shutdown", "-h", "now"])


if __name__ == "__main__":
    main()
