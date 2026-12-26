package com.deepfake.detector;

interface IStreamCallback {
    void onStatusChanged(String status, String message);
    void onPcmChunk(in byte[] pcmBytes);
    void onError(String error);
}
