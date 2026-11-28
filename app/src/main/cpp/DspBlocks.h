#pragma once

#include <vector>

// Small DSP building blocks shared by the decoders (audio thread only, not thread-safe).

// Decimating FIR low-pass for complex samples (windowed sinc, unity gain at 0 Hz).
struct ComplexFirDecimator {
    std::vector<float> taps;
    std::vector<float> bufI, bufQ;  // each sample stored twice: the window is always contiguous
    int pos = 0;
    int phase = 0;
    int decim = 1;
    // Blackman window if `blackman`, otherwise Hann.
    void design(double fs, double cutoffHz, int numTaps, int decimation, bool blackman);
    void clear();
    // Returns true when an output sample is produced.
    bool push(float i, float q, float& outI, float& outQ);
};

// Complex oscillator (phasor), double precision; normalize() now and then keeps it on the unit circle.
struct Oscillator {
    double re = 1.0, im = 0.0, stepRe = 1.0, stepIm = 0.0;
    void setFrequency(double hz, double fs);
    // Multiplies (i, q) by the oscillator and advances it.
    void mix(float i, float q, float& outI, float& outQ);
    void normalize();
};
