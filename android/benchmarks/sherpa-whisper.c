/* Standalone Android shell probe for the short-clip ASR comparison. */
#include <stdio.h>
#include <sys/resource.h>
#include <time.h>

#include "c-api.h"

int main(int argc, char **argv) {
    if (argc != 5) {
        fprintf(stderr, "usage: %s encoder.onnx decoder.onnx tokens.txt input.wav\n", argv[0]);
        return 2;
    }

    struct timespec started, finished;
    clock_gettime(CLOCK_MONOTONIC, &started);
    const SherpaOnnxWave *wav = SherpaOnnxReadWave(argv[4]);
    if (!wav || wav->sample_rate != 16000 || wav->num_samples == 0) {
        fprintf(stderr, "Expected a nonempty 16 kHz mono WAV fixture\n");
        if (wav) SherpaOnnxFreeWave(wav);
        return 1;
    }

    const SherpaOnnxOfflineRecognizerConfig config = {
        .feat_config = {.sample_rate = 16000, .feature_dim = 80},
        .model_config = {
            .whisper = {
                .encoder = argv[1], .decoder = argv[2], .language = "en",
                .task = "transcribe", .tail_paddings = 1000, .enable_token_timestamps = 1,
            },
            .tokens = argv[3], .provider = "cpu", .num_threads = 4,
        },
        .decoding_method = "greedy_search",
    };
    const SherpaOnnxOfflineRecognizer *recognizer = SherpaOnnxCreateOfflineRecognizer(&config);
    const SherpaOnnxOfflineStream *stream = recognizer ? SherpaOnnxCreateOfflineStream(recognizer) : NULL;
    const char *json = NULL;
    if (stream) {
        SherpaOnnxAcceptWaveformOffline(stream, wav->sample_rate, wav->samples, wav->num_samples);
        SherpaOnnxDecodeOfflineStream(recognizer, stream);
        json = SherpaOnnxGetOfflineStreamResultAsJson(stream);
    }

    int status = 1;
    if (json && puts(json) >= 0 && fflush(stdout) == 0) {
        clock_gettime(CLOCK_MONOTONIC, &finished);
        const double elapsed = (finished.tv_sec - started.tv_sec)
            + (finished.tv_nsec - started.tv_nsec) / 1e9;
        struct rusage usage;
        fprintf(stderr, "elapsed_s=%.3f", elapsed);
        if (getrusage(RUSAGE_SELF, &usage) == 0) fprintf(stderr, " peak_rss_kib=%ld", usage.ru_maxrss);
        fputc('\n', stderr);
        status = 0;
    } else {
        fprintf(stderr, "The recognizer did not produce a result\n");
    }

    if (json) SherpaOnnxDestroyOfflineStreamResultJson(json);
    if (stream) SherpaOnnxDestroyOfflineStream(stream);
    if (recognizer) SherpaOnnxDestroyOfflineRecognizer(recognizer);
    SherpaOnnxFreeWave(wav);
    return status;
}
