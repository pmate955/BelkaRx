#include "DspBlocks.h"

#include <algorithm>
#include <cmath>

void ComplexFirDecimator::design(double fs, double cutoffHz, int numTaps, int decimation, bool blackman) {
    numTaps = std::max(1, numTaps | 1);  // odd: symmetric around a center tap
    taps.assign(numTaps, 0.0f);
    double fc = cutoffHz / fs;
    double mid = 0.5 * (numTaps - 1);
    double sum = 0.0;
    for (int n = 0; n < numTaps; n++) {
        double t = n - mid;
        double sinc = (std::fabs(t) < 1e-9) ? 2.0 * fc : std::sin(2.0 * M_PI * fc * t) / (M_PI * t);
        double x = numTaps > 1 ? static_cast<double>(n) / (numTaps - 1) : 0.5;
        double window = blackman
            ? 0.42 - 0.5 * std::cos(2.0 * M_PI * x) + 0.08 * std::cos(4.0 * M_PI * x)
            : 0.5 - 0.5 * std::cos(2.0 * M_PI * x);
        if (numTaps > 1 && !blackman && (n == 0 || n == numTaps - 1)) window = 0.0;
        double h = sinc * window;
        taps[n] = static_cast<float>(h);
        sum += h;
    }
    if (std::fabs(sum) > 1e-12) {
        for (float& h : taps) h = static_cast<float>(h / sum);  // unity gain at 0 Hz
    }
    decim = std::max(1, decimation);
    bufI.assign(2 * numTaps, 0.0f);
    bufQ.assign(2 * numTaps, 0.0f);
    pos = 0;
    phase = 0;
}

void ComplexFirDecimator::clear() {
    std::fill(bufI.begin(), bufI.end(), 0.0f);
    std::fill(bufQ.begin(), bufQ.end(), 0.0f);
    pos = 0;
    phase = 0;
}

bool ComplexFirDecimator::push(float i, float q, float& outI, float& outQ) {
    const int n = static_cast<int>(taps.size());
    bufI[pos] = bufI[pos + n] = i;
    bufQ[pos] = bufQ[pos + n] = q;
    pos = (pos + 1 == n) ? 0 : pos + 1;
    if (++phase < decim) return false;
    phase = 0;
    // bufX[pos .. pos + n - 1]: the last n samples, oldest first. The taps are symmetric.
    const float* wi = &bufI[pos];
    const float* wq = &bufQ[pos];
    const float* h = taps.data();
    float accI = 0.0f, accQ = 0.0f;
    for (int k = 0; k < n; k++) {
        accI += h[k] * wi[k];
        accQ += h[k] * wq[k];
    }
    outI = accI;
    outQ = accQ;
    return true;
}

void Oscillator::setFrequency(double hz, double fs) {
    double angle = 2.0 * M_PI * hz / fs;
    stepRe = std::cos(angle);
    stepIm = std::sin(angle);
}

void Oscillator::mix(float i, float q, float& outI, float& outQ) {
    float oRe = static_cast<float>(re);
    float oIm = static_cast<float>(im);
    outI = i * oRe - q * oIm;
    outQ = i * oIm + q * oRe;
    double nextRe = re * stepRe - im * stepIm;
    im = re * stepIm + im * stepRe;
    re = nextRe;
}

void Oscillator::normalize() {
    double mag = std::sqrt(re * re + im * im);
    if (mag > 0.0) {
        re /= mag;
        im /= mag;
    }
}
