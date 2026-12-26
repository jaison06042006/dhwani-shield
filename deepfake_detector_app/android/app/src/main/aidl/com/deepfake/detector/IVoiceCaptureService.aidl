package com.deepfake.detector;

import com.deepfake.detector.IStreamCallback;

interface IVoiceCaptureService {
    // Shizuku calls transaction code 16777114 when unbinding with remove=true.
    void destroy() = 16777114;

    void registerCallback(in IStreamCallback callback) = 1;
    void unregisterCallback() = 2;

    void startCapture() = 3;
    void stopCapture() = 4;
    boolean isCapturing() = 5;
    int getProcessUid() = 6;
}
