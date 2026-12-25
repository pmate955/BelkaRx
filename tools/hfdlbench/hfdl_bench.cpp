// HFDL decoder bench: feeds a recording (raw float32 mono or stereo I/Q, 48 kHz) through
// HfdlDecoder and prints the decoded text and map events.
// Usage: hfdl_bench <file.f32> [center Hz] [iq]
//   Make a mono file from an audio recording: ffmpeg -i rec.mp3 -ac 1 -ar 48000 -f f32le rec.f32
// Environment: HFDL_NOISE=<rms> adds white noise (HFDL_SEED picks the noise); with -DHFDL_DEBUG
// the decoder logs each stage, and HFDL_<NAME> overrides its tuning constants (see TUNE).
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <random>
#include <vector>

#include "HfdlDecoder.h"

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s file.f32 [centerHz] [iq]\n", argv[0]);
        return 1;
    }
    double center = argc > 2 ? std::atof(argv[2]) : 1440.0;
    bool iq = argc > 3 && std::strcmp(argv[3], "iq") == 0;
    FILE* f = std::fopen(argv[1], "rb");
    if (!f) return 1;
    std::vector<float> raw;
    float buf[4096];
    size_t n;
    while ((n = std::fread(buf, sizeof(float), 4096, f)) > 0) raw.insert(raw.end(), buf, buf + n);
    std::fclose(f);
    size_t frames = iq ? raw.size() / 2 : raw.size();
    std::vector<float> I(frames), Q(frames);
    for (size_t k = 0; k < frames; k++) {
        I[k] = iq ? raw[2 * k] : raw[k];
        Q[k] = iq ? raw[2 * k + 1] : 0.0f;
    }
    // A few seconds of silence after the recording, so the last frame completes.
    I.resize(frames + 48000 * 6, 0.0f);
    Q.resize(frames + 48000 * 6, 0.0f);
    // HFDL_NOISE=<rms>: white noise added to I and Q (sensitivity / false alarm tests).
    if (const char* noise = std::getenv("HFDL_NOISE")) {
        std::mt19937 rng(std::getenv("HFDL_SEED") ? std::atoi(std::getenv("HFDL_SEED")) : 1);
        std::normal_distribution<float> g(0.0f, static_cast<float>(std::atof(noise)));
        for (size_t k = 0; k < I.size(); k++) {
            I[k] += g(rng);
            Q[k] += g(rng);
        }
    }
    static HfdlDecoder dec;
    const int hop = 512;
    auto t0 = std::chrono::steady_clock::now();
    for (size_t pos = 0; pos + hop <= I.size(); pos += hop) {
        dec.configure(48000, center);
        dec.process(&I[pos], &Q[pos], hop);
        std::string t = dec.takeText();
        if (!t.empty()) std::printf("%s", t.c_str());
        std::string e = dec.takeEvents();
        if (!e.empty()) std::printf("EVENTS:\n%s", e.c_str());
    }
    double secs = std::chrono::duration<double>(std::chrono::steady_clock::now() - t0).count();
    std::printf("processed %.1f s of audio in %.3f s (%.1f%% of real time)\n", I.size() / 48000.0, secs,
                100.0 * secs / (I.size() / 48000.0));
    HfdlStatus s = dec.status();
    std::printf("frames ok %d bad %d\n", s.framesOk, s.framesBad);
    return 0;
}
