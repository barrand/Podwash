package com.barrandfarm.podwash.analysis.vosk;

import android.os.Bundle;

interface IVoskRecognition {
    int open(int sampleRate, double startSeconds);
    Bundle accept(int sessionId, in byte[] pcm, int length);
    Bundle finish(int sessionId);
    void close(int sessionId);
}
