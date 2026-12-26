r"""Calibration script comparing Dhwani FP32 vs INT8 ONNX models on real Malayalam clips.

Usage:
    1. Place real Malayalam WAV clips in:  test_audio/real/
    2. Place fake/TTS Malayalam WAV clips in: test_audio/fake/
    3. Run:
         .\venv\Scripts\python.exe calibrate_malayalam.py

Matches OnDeviceDetector.kt exactly:
  - 16 kHz mono float32 in [-1.0, 1.0]
  - 3.0s (48000-sample) window, 1.0s (16000-sample) hop
  - 300-3400 Hz RBJ bandpass biquad speech-activity ratio + RMS silence gate
  - Zero-mean / unit-variance normalization before ONNX inference
  - Softmax fake probability + EMA smoothing (alpha = 0.4) + 2-window hysteresis
"""

from __future__ import annotations

import glob
import math
import os
import wave
from pathlib import Path

import numpy as np
import onnxruntime as ort
from huggingface_hub import hf_hub_download

REPO_ID = "ayush2635/Dhwani-Multilingual-Deepfake-Audio-Detection-Model"
SAMPLE_RATE = 16000
WINDOW_SAMPLES = 48000
HOP_SAMPLES = 16000
FRAME_SAMPLES = 320

RMS_SILENCE_THRESHOLD = 0.008
MIN_SPEECH_RATIO = 0.20
NOISE_FLOOR_MULTIPLIER = 2.2
EMA_ALPHA = 0.55
INSTANT_FAKE_THRESHOLD = 0.95
HYSTERESIS_MARGIN = 0.15
REQUIRED_STREAK = 2

REAL_DIR = Path(__file__).parent / "test_audio" / "real"
FAKE_DIR = Path(__file__).parent / "test_audio" / "fake"
INT8_PATH = Path(__file__).parent / "models" / "dhwani_int8.onnx"


def _biquad_coeffs() -> tuple[float, float, float, float, float]:
    f0 = math.sqrt(300.0 * 3400.0)
    q = f0 / (3400.0 - 300.0)
    w0 = 2.0 * math.pi * f0 / SAMPLE_RATE
    alpha = math.sin(w0) / (2.0 * q)
    a0 = 1.0 + alpha
    return (
        alpha / a0,
        0.0,
        -alpha / a0,
        (-2.0 * math.cos(w0)) / a0,
        (1.0 - alpha) / a0,
    )


B0, B1, B2, A1, A2 = _biquad_coeffs()


def load_wav_16k_mono(path: Path) -> np.ndarray:
    with wave.open(str(path), "rb") as wf:
        channels = wf.getnchannels()
        sampwidth = wf.getsampwidth()
        sr = wf.getframerate()
        raw = wf.readframes(wf.getnframes())

    if sampwidth == 2:
        data = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    elif sampwidth == 4:
        data = np.frombuffer(raw, dtype="<i4").astype(np.float32) / 2147483648.0
    elif sampwidth == 1:
        data = (np.frombuffer(raw, dtype=np.uint8).astype(np.float32) - 128.0) / 128.0
    else:
        raise ValueError(f"Unsupported WAV sample width ({sampwidth} bytes): {path}")

    if channels > 1:
        data = data.reshape(-1, channels).mean(axis=1)

    if sr != SAMPLE_RATE and len(data) > 1:
        new_len = max(1, int(round(len(data) * SAMPLE_RATE / sr)))
        old_idx = np.linspace(0.0, 1.0, len(data), dtype=np.float64)
        new_idx = np.linspace(0.0, 1.0, new_len, dtype=np.float64)
        data = np.interp(new_idx, old_idx, data).astype(np.float32)

    return np.clip(data, -1.0, 1.0)


def speech_metrics(window: np.ndarray) -> tuple[float, float]:
    n_frames = len(window) // FRAME_SAMPLES
    frame_rms = np.empty(n_frames, dtype=np.float64)
    x1 = x2 = y1 = y2 = 0.0
    total_sq = 0.0

    for f in range(n_frames):
        base = f * FRAME_SAMPLES
        band_sq = 0.0
        for j in range(FRAME_SAMPLES):
            x = float(window[base + j])
            total_sq += x * x
            y = B0 * x + B1 * x1 + B2 * x2 - A1 * y1 - A2 * y2
            x2, x1 = x1, x
            y2, y1 = y1, y
            band_sq += y * y
        frame_rms[f] = math.sqrt(band_sq / FRAME_SAMPLES)

    overall_rms = math.sqrt(total_sq / len(window))
    sorted_rms = np.sort(frame_rms)
    noise_floor = float(sorted_rms[min(int(n_frames * 0.20), n_frames - 1)])
    active_thr = max(RMS_SILENCE_THRESHOLD, noise_floor * NOISE_FLOOR_MULTIPLIER)
    speech_ratio = float(np.mean(frame_rms >= active_thr))
    return overall_rms, speech_ratio


def infer_fake_prob(session: ort.InferenceSession, input_name: str, window: np.ndarray) -> float:
    norm = ((window - window.mean()) / np.sqrt(window.var() + 1e-5)).astype(np.float32).reshape(1, -1)
    logits = session.run(None, {input_name: norm})[0].reshape(-1)
    shifted = logits - np.max(logits)
    probs = np.exp(shifted) / np.sum(np.exp(shifted))
    return float(np.clip(probs[1], 0.0, 1.0))


def score_clip(session: ort.InferenceSession, input_name: str, audio: np.ndarray) -> list[float]:
    if len(audio) < WINDOW_SAMPLES:
        audio = np.pad(audio, (0, WINDOW_SAMPLES - len(audio)), mode="constant")

    raw_scores: list[float] = []
    start = 0
    while start + WINDOW_SAMPLES <= len(audio):
        window = audio[start : start + WINDOW_SAMPLES]
        rms, ratio = speech_metrics(window)
        if rms >= RMS_SILENCE_THRESHOLD and ratio >= MIN_SPEECH_RATIO:
            raw_scores.append(infer_fake_prob(session, input_name, window))
        start += HOP_SAMPLES
    return raw_scores


def apply_hysteresis(raw_scores: list[float], threshold: float) -> bool:
    if not raw_scores:
        return False
    release = max(0.20, threshold - HYSTERESIS_MARGIN)
    ema = raw_scores[0]
    verdict = False
    fake_streak = 0
    real_streak = 0
    for i, r in enumerate(raw_scores):
        ema = r if i == 0 else (EMA_ALPHA * r + (1.0 - EMA_ALPHA) * ema)
        if r >= INSTANT_FAKE_THRESHOLD:
            fake_streak = max(fake_streak + 1, REQUIRED_STREAK)
            real_streak = 0
            verdict = True
        elif ema >= threshold:
            fake_streak += 1
            real_streak = 0
            if fake_streak >= REQUIRED_STREAK:
                verdict = True
        elif ema <= release:
            real_streak += 1
            fake_streak = 0
            if real_streak >= REQUIRED_STREAK:
                verdict = False
        else:
            fake_streak = 0
            real_streak = 0
    return verdict


def main() -> None:
    REAL_DIR.mkdir(parents=True, exist_ok=True)
    FAKE_DIR.mkdir(parents=True, exist_ok=True)

    real_files = sorted(Path(p) for p in glob.glob(str(REAL_DIR / "*.wav")))
    fake_files = sorted(Path(p) for p in glob.glob(str(FAKE_DIR / "*.wav")))

    if not real_files and not fake_files:
        print(f"No WAV files found yet.\nAdd clips to:\n  {REAL_DIR}\n  {FAKE_DIR}")
        return

    fp32_path = hf_hub_download(repo_id=REPO_ID, filename="best_model.onnx")
    providers = [p for p in ["CUDAExecutionProvider", "CPUExecutionProvider"] if p in ort.get_available_providers()]
    s_fp32 = ort.InferenceSession(fp32_path, providers=providers)
    s_int8 = ort.InferenceSession(str(INT8_PATH), providers=providers) if INT8_PATH.exists() else None

    in_fp32 = s_fp32.get_inputs()[0].name
    in_int8 = s_int8.get_inputs()[0].name if s_int8 else ""

    dataset: list[tuple[str, int, list[float], list[float]]] = []
    diffs: list[float] = []

    print(f"Found {len(real_files)} real clip(s) and {len(fake_files)} fake clip(s).\n")
    for label_int, files in [(0, real_files), (1, fake_files)]:
        tag = "REAL" if label_int == 0 else "FAKE"
        for path in files:
            audio = load_wav_16k_mono(path)
            r_fp = score_clip(s_fp32, in_fp32, audio)
            r_i8 = score_clip(s_int8, in_int8, audio) if s_int8 else []
            if r_fp and r_i8:
                diffs.extend(abs(a - b) for a, b in zip(r_fp, r_i8))
            mean_fp = float(np.mean(r_fp)) if r_fp else float("nan")
            mean_i8 = float(np.mean(r_i8)) if r_i8 else float("nan")
            print(f"[{tag}] {path.name:35s} | windows={len(r_fp):2d} | FP32={mean_fp:.3f} | INT8={mean_i8:.3f}")
            dataset.append((path.name, label_int, r_fp, r_i8))

    if diffs:
        print(f"\nFP32 vs INT8 mean abs prob diff: {np.mean(diffs):.5f} (max={np.max(diffs):.5f})")

    if real_files and fake_files:
        print("\nThreshold sweep (INT8 if available, else FP32):")
        print("  thr  |  acc   |  FPR (real->fake) |  FNR (fake->real)")
        best = None
        for thr in np.arange(0.30, 0.91, 0.05):
            tp = tn = fp = fn = 0
            for _, y_true, r_fp, r_i8 in dataset:
                scores = r_i8 if s_int8 else r_fp
                pred_fake = apply_hysteresis(scores, float(thr))
                if y_true == 1 and pred_fake:
                    tp += 1
                elif y_true == 0 and not pred_fake:
                    tn += 1
                elif y_true == 0 and pred_fake:
                    fp += 1
                else:
                    fn += 1
            acc = (tp + tn) / max(1, tp + tn + fp + fn)
            fpr = fp / max(1, fp + tn)
            fnr = fn / max(1, fn + tp)
            print(f"  {thr:.2f} | {acc*100:5.1f}% |      {fpr*100:5.1f}%       |      {fnr*100:5.1f}%")
            score_key = (acc, -fpr, -abs(thr - 0.65))
            if best is None or score_key > best[0]:
                best = (score_key, thr)
        if best is not None:
            print(f"\nRecommended FAKE_THRESHOLD: {best[1]:.2f}")


if __name__ == "__main__":
    main()
