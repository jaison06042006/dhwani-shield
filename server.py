import asyncio
from collections import deque

import numpy as np
import onnxruntime as ort
from fastapi import FastAPI, WebSocket, WebSocketDisconnect
from huggingface_hub import hf_hub_download

# --- Configurable parameters ---
REPO_ID = "ayush2635/Dhwani-Multilingual-Deepfake-Audio-Detection-Model"
MODEL_FILENAME = "best_model.onnx"

SAMPLE_RATE = 16000
WINDOW_SECONDS = 3.0
HOP_SECONDS = 1.0
WINDOW_SAMPLES = int(SAMPLE_RATE * WINDOW_SECONDS)  # 48000 samples (3.0s)
HOP_SAMPLES = int(SAMPLE_RATE * HOP_SECONDS)        # 16000 samples (1.0s)

RMS_SILENCE_THRESHOLD = 0.008
EMA_ALPHA = 0.4
FAKE_THRESHOLD = 0.65

app = FastAPI()

# 1. Download and load the Dhwani ONNX model once at startup
print(f"Downloading/locating {MODEL_FILENAME} from {REPO_ID} ...")
MODEL_PATH = hf_hub_download(repo_id=REPO_ID, filename=MODEL_FILENAME)

available_providers = ort.get_available_providers()
preferred_providers = ["CUDAExecutionProvider", "CPUExecutionProvider"]
selected_providers = [p for p in preferred_providers if p in available_providers]
if not selected_providers:
    selected_providers = available_providers

session = ort.InferenceSession(MODEL_PATH, providers=selected_providers)
input_meta = session.get_inputs()[0]
output_meta = session.get_outputs()[0]
INPUT_NAME = input_meta.name
INPUT_SHAPE = input_meta.shape
OUTPUT_SHAPE = output_meta.shape

print(f"Model loaded from: {MODEL_PATH}")
print(f"Active ONNX providers: {session.get_providers()}")
print(f"Input tensor: name={INPUT_NAME!r}, shape={INPUT_SHAPE}, type={input_meta.type}")
print(f"Output tensor: name={output_meta.name!r}, shape={OUTPUT_SHAPE}, type={output_meta.type}")
print(f"Thresholds: FAKE_THRESHOLD={FAKE_THRESHOLD}, EMA_ALPHA={EMA_ALPHA}, RMS_SILENCE_THRESHOLD={RMS_SILENCE_THRESHOLD}")


def _prepare_input(audio_f32: np.ndarray) -> np.ndarray:
    """Standardize a 3s float32 waveform and reshape to match session.get_inputs()[0]."""
    # Zero-mean / unit-variance normalization matching the Dhwani model card
    mean = float(np.mean(audio_f32))
    var = float(np.var(audio_f32))
    norm = ((audio_f32 - mean) / np.sqrt(var + 1e-5)).astype(np.float32)

    if len(INPUT_SHAPE) == 3:
        # Handle models expecting (batch, channels, time) or (batch, time, channels)
        if INPUT_SHAPE[1] == 1:
            return norm.reshape(1, 1, -1)
        return norm.reshape(1, -1, 1)
    if len(INPUT_SHAPE) == 1:
        return norm.reshape(-1)
    # Default: (batch_size, time) -> (1, 48000)
    return norm.reshape(1, -1)


def _extract_fake_prob(raw_output: np.ndarray) -> float:
    """Convert ONNX model output logits or probabilities into a scalar fake probability."""
    arr = np.asarray(raw_output, dtype=np.float32).squeeze()

    if arr.ndim == 0:
        val = float(arr)
        if 0.0 <= val <= 1.0:
            return val
        return float(1.0 / (1.0 + np.exp(-np.clip(val, -88.0, 88.0))))

    if arr.size == 1:
        val = float(arr.reshape(-1)[0])
        if 0.0 <= val <= 1.0:
            return val
        return float(1.0 / (1.0 + np.exp(-np.clip(val, -88.0, 88.0))))

    # Binary classification: Dhwani outputs logits [real_logit, fake_logit]
    logits = arr.reshape(-1)
    is_prob = bool(
        np.all(logits >= 0.0)
        and np.all(logits <= 1.0)
        and np.isclose(np.sum(logits), 1.0, atol=1e-2)
    )
    if is_prob:
        probs = logits
    else:
        shifted = logits - np.max(logits)
        exp_vals = np.exp(shifted)
        probs = exp_vals / np.sum(exp_vals)

    return float(np.clip(probs[1], 0.0, 1.0))


def predict_fake_prob(audio_f32: np.ndarray) -> float:
    """Run Dhwani ONNX inference on a 3.0s 16 kHz mono float32 window."""
    model_input = _prepare_input(audio_f32)
    outputs = session.run(None, {INPUT_NAME: model_input})
    return _extract_fake_prob(outputs[0])


@app.get("/")
def home():
    return {
        "status": "Deepfake Detector Server is running!",
        "model": REPO_ID,
        "onnx_file": MODEL_FILENAME,
        "providers": session.get_providers(),
        "input_shape": INPUT_SHAPE,
        "output_shape": OUTPUT_SHAPE,
        "fake_threshold": FAKE_THRESHOLD,
        "ema_alpha": EMA_ALPHA,
        "rms_silence_threshold": RMS_SILENCE_THRESHOLD,
    }


@app.websocket("/ws/live-call")
async def live_call_endpoint(ws: WebSocket):
    await ws.accept()
    print("[CONNECTED] Phone is streaming live call audio...")

    audio_buffer: deque[float] = deque(maxlen=WINDOW_SAMPLES)
    carry_byte = b""
    samples_since_last = 0
    ema_score = 0.0
    first_pass = True

    try:
        while True:
            pcm_bytes = await ws.receive_bytes()
            if carry_byte:
                pcm_bytes = carry_byte + pcm_bytes
                carry_byte = b""

            if len(pcm_bytes) % 2 != 0:
                carry_byte = pcm_bytes[-1:]
                pcm_bytes = pcm_bytes[:-1]

            if not pcm_bytes:
                continue

            # Raw 16 kHz mono signed 16-bit little-endian PCM -> float32 in [-1.0, 1.0]
            samples_i16 = np.frombuffer(pcm_bytes, dtype="<i2")
            samples_f32 = samples_i16.astype(np.float32) / 32768.0

            audio_buffer.extend(samples_f32.tolist())
            samples_since_last += len(samples_f32)

            if len(audio_buffer) >= WINDOW_SAMPLES and samples_since_last >= HOP_SAMPLES:
                samples_since_last = 0
                window = np.array(audio_buffer, dtype=np.float32)
                rms = float(np.sqrt(np.mean(window ** 2)))

                if rms < RMS_SILENCE_THRESHOLD:
                    await ws.send_json({"label": "SILENCE", "score": 0.0})
                    continue

                raw_fake_prob = await asyncio.to_thread(predict_fake_prob, window)
                ema_score = (
                    raw_fake_prob
                    if first_pass
                    else (EMA_ALPHA * raw_fake_prob + (1.0 - EMA_ALPHA) * ema_score)
                )
                first_pass = False

                verdict = "DEEPFAKE" if ema_score >= FAKE_THRESHOLD else "REAL"
                print(
                    f"[{verdict}] smoothed={ema_score:.3f} "
                    f"(raw={raw_fake_prob:.3f}, rms={rms:.4f})"
                )
                await ws.send_json({"label": verdict, "score": round(ema_score, 3)})

    except WebSocketDisconnect:
        print("[DISCONNECTED] Call ended.")


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host="0.0.0.0", port=8000)
