#pragma once

#include <cstdint>
#include <vector>

struct SpectrumSpan {
    int visibleBins;
    int startBin;
};

void unpackIqSamples(const int16_t* interleavedIq, int fftSize, bool swapIq, std::vector<float>& real, std::vector<float>& imag);
// FFT size for a sample rate: the same bin width (46.875 Hz) and the same line rate (a line
// every 10.7 ms with 50% overlap) at 48, 96 and 192 kHz. MainActivity.fftSizeFor must match.
int fftSizeForRate(int sampleRate);

// The band shown: 48 kHz around DC (the whole spectrum at 48 kHz, the middle quarter at 192 kHz).
// Zoom shows 1/8 of it (6 kHz) around the custom center or the tracked IF.
SpectrumSpan computeSpectrumSpan(int fftSize, int sampleRate, bool zoomEnabled, bool hasCustomZoomCenter, double customZoomCenterHz);
void computeLineMagnitudes(
    const std::vector<float>& real,
    const std::vector<float>& imag,
    int fftSize,
    int surfaceWidth,
    bool zoomEnabled,
    const SpectrumSpan& span,
    std::vector<double>& outMagnitudes,
    double& minMag,
    double& maxMag);
