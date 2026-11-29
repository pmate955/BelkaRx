#include "WefaxDecoder.h"

#include <algorithm>
#include <cmath>

namespace {

constexpr double kStage1RateHz = 8000.0;
constexpr double kStage1PassHz = 1400.0;   // kept free of aliases by stage 1
constexpr double kChannelHz = 1200.0;      // channel low-pass: center +-1.2 kHz
constexpr double kChannelTransitionHz = 400.0;
constexpr double kAptBlockSeconds = 0.5;
constexpr float kAptToneRatio = 0.35f;     // tone power / total variance (square wave: 0.81)
constexpr int kAptBlocksNeeded = 5;        // 2.5 s of tone
constexpr int kStartToneMaxBlocks = 24;    // start recording at the latest 12 s after detection
constexpr double kPhasingPulse = 0.05;     // white pulse: 5% of the line
constexpr int kPhasingLockLines = 10;      // phasing lines needed to align
constexpr int kPhasingEndLines = 5;        // non-phasing lines that end the phasing
constexpr double kRenderBudgetSeconds = 60.0;  // per service() call, in recorded seconds

// Stored code (0..255 over +-500 Hz) -> gray (0..255 over +-400 Hz).
inline float codeToGray(float code) {
    double hz = code * (2.0 * WefaxDecoder::kRawRangeHz / 255.0) - WefaxDecoder::kRawRangeHz;
    double gray = (hz + WefaxDecoder::kDeviationHz) * (255.0 / (2.0 * WefaxDecoder::kDeviationHz));
    return static_cast<float>(std::clamp(gray, 0.0, 255.0));
}

}  // namespace

// ---------------------------------------------------------------------------------------------
// Audio thread

void WefaxDecoder::configure(int sampleRate, double centerHz) {
    if (sampleRate <= 0) return;
    if (sampleRate != sampleRate_) {
        sampleRate_ = sampleRate;
        int d1 = std::max(1, static_cast<int>(std::lround(sampleRate / kStage1RateHz)));
        fs1_ = static_cast<double>(sampleRate) / d1;
        double transition1 = std::max(500.0, fs1_ - 2.0 * kStage1PassHz);
        int taps1 = d1 > 1 ? static_cast<int>(std::ceil(5.5 * sampleRate / transition1)) : 1;
        dec1_.design(sampleRate, 0.5 * fs1_, taps1, d1, true);
        channel_.design(fs1_, kChannelHz, static_cast<int>(std::ceil(5.5 * fs1_ / kChannelTransitionHz)), 1, true);
        centerHz_ = centerHz + 1e9;  // force the oscillator update below
        std::lock_guard<std::mutex> lock(mutex_);
        if (rawRate_ != fs1_) {
            // Samples recorded at another rate cannot be mixed with the new ones.
            if (!raw_.empty()) {
                raw_.clear();
                if (state_ == WefaxState::Stopped) state_ = WefaxState::Idle;
            }
            rawRate_ = fs1_;
            invalidateRenderLocked();
            invalidateAnalysisLocked();
        }
        blockLength_ = static_cast<int>(std::lround(kAptBlockSeconds * fs1_));
        const int toneHz[3] = {300, 450, 675};
        for (int k = 0; k < 3; k++) {
            tones_[k].hz = toneHz[k];
            tones_[k].cosW = std::cos(2.0 * M_PI * toneHz[k] / fs1_);
        }
    }
    if (std::fabs(centerHz - centerHz_) > 1e-6) {
        centerHz_ = centerHz;
        centerOsc_.setFrequency(-centerHz, sampleRate_);
    }
}

void WefaxDecoder::resetDsp() {
    centerOsc_.re = 1.0;
    centerOsc_.im = 0.0;
    dec1_.clear();
    channel_.clear();
    prevI_ = prevQ_ = 0.0f;
    std::lock_guard<std::mutex> lock(mutex_);
    blockFill_ = 0;
    blockSum_ = blockSumSq_ = 0.0;
    for (Tone& t : tones_) t.s1 = t.s2 = 0.0, t.run = 0;
    aptTone_ = 0;
    blockRawStart_.clear();
}

void WefaxDecoder::process(const float* inI, const float* inQ, int count) {
    if (sampleRate_ <= 0) return;
    {
        std::lock_guard<std::mutex> lock(mutex_);
        for (int n = 0; n < count; n++) {
            float i0, q0, i1, q1, i2, q2;
            centerOsc_.mix(inI[n], inQ[n], i0, q0);
            if (!dec1_.push(i0, q0, i1, q1)) continue;
            channel_.push(i1, q1, i2, q2);
            processSampleLocked(i2, q2);
        }
    }
    centerOsc_.normalize();
    service();
}

void WefaxDecoder::processSampleLocked(float i, float q) {
    // FM discriminator: phase step between neighbouring samples.
    float re = i * prevI_ + q * prevQ_;
    float im = q * prevI_ - i * prevQ_;
    prevI_ = i;
    prevQ_ = q;
    float hz = (re == 0.0f && im == 0.0f) ? 0.0f
                                          : static_cast<float>(std::atan2(im, re) * fs1_ / (2.0 * M_PI));

    if (state_ == WefaxState::Receiving) {
        double code = (hz + kRawRangeHz) * (255.0 / (2.0 * kRawRangeHz));
        raw_.push_back(static_cast<uint8_t>(std::clamp(std::lround(code), 0L, 255L)));
        if (raw_.size() >= static_cast<size_t>(kMaxSeconds * rawRate_)) state_ = WefaxState::Stopped;
    }

    // APT tones: Goertzel on the discriminator output, clipped like the image (+-500 Hz).
    if (blockFill_ == 0) {
        blockRawStart_.push_back(raw_.size());
        if (blockRawStart_.size() > kAptBlocksNeeded + 2) blockRawStart_.erase(blockRawStart_.begin());
    }
    double x = std::clamp(static_cast<double>(hz), -kRawRangeHz, kRawRangeHz);
    blockSum_ += x;
    blockSumSq_ += x * x;
    for (Tone& t : tones_) {
        double s = x + 2.0 * t.cosW * t.s1 - t.s2;
        t.s2 = t.s1;
        t.s1 = s;
    }
    if (++blockFill_ >= blockLength_) aptBlockLocked();
}

void WefaxDecoder::aptBlockLocked() {
    const double n = blockFill_;
    double mean = blockSum_ / n;
    double variance = blockSumSq_ / n - mean * mean;
    int heard = 0;
    for (Tone& t : tones_) {
        double power = t.s1 * t.s1 + t.s2 * t.s2 - 2.0 * t.cosW * t.s1 * t.s2;  // |X|^2
        double tonePower = 2.0 * power / (n * n);                               // sine power
        bool present = variance > 400.0 && tonePower > kAptToneRatio * variance;
        t.run = present ? t.run + 1 : 0;
        if (t.run >= kAptBlocksNeeded) heard = t.hz;
        t.s1 = t.s2 = 0.0;
    }
    blockFill_ = 0;
    blockSum_ = blockSumSq_ = 0.0;
    aptTone_ = heard;

    if (!auto_) {
        startToneBlocks_ = 0;
        if (state_ == WefaxState::StartTone) state_ = WefaxState::Idle;
        return;
    }
    if ((heard == 300 || heard == 675) &&
        (state_ == WefaxState::Idle || state_ == WefaxState::Stopped)) {
        state_ = WefaxState::StartTone;
        startToneBlocks_ = 0;
        int ioc = heard == 300 ? 576 : 288;
        if (ioc != ioc_) {
            ioc_ = ioc;
            invalidateRenderLocked();
        }
    } else if (state_ == WefaxState::StartTone) {
        // Phasing follows the start tone: record from the first block without the tone.
        if (heard == 0 || ++startToneBlocks_ >= kStartToneMaxBlocks) beginRecordingLocked();
    } else if (heard == 450 && state_ == WefaxState::Receiving) {
        // Stop tone: drop the tone itself from the end of the image.
        size_t toneStart = blockRawStart_.size() > kAptBlocksNeeded
                               ? blockRawStart_[blockRawStart_.size() - 1 - kAptBlocksNeeded]
                               : raw_.size();
        if (toneStart < raw_.size()) raw_.resize(toneStart);
        state_ = WefaxState::Stopped;
        stopTones_++;
        invalidateRenderLocked();  // the last lines may be gone
    }
}

// ---------------------------------------------------------------------------------------------
// Any thread

void WefaxDecoder::setRenderParams(int lpm, int ioc, bool invert, float slantPpm, float shift) {
    std::lock_guard<std::mutex> lock(mutex_);
    lpm = std::clamp(lpm, 30, 480);
    ioc = std::clamp(ioc, 100, 1000);
    slantPpm = std::clamp(slantPpm, -2000.0f, 2000.0f);
    shift = std::clamp(shift, -0.5f, 0.5f);
    bool timing = lpm != lpm_ || slantPpm != slantPpm_;
    if (!timing && ioc == ioc_ && invert == invert_ && shift == shift_) return;
    lpm_ = lpm;
    ioc_ = ioc;
    invert_ = invert;
    slantPpm_ = slantPpm;
    shift_ = shift;
    invalidateRenderLocked();
    if (timing) invalidateAnalysisLocked();
}

void WefaxDecoder::setAuto(bool enabled) {
    std::lock_guard<std::mutex> lock(mutex_);
    auto_ = enabled;
    if (!enabled && state_ == WefaxState::StartTone) state_ = WefaxState::Idle;
}

void WefaxDecoder::start() {
    std::lock_guard<std::mutex> lock(mutex_);
    beginRecordingLocked();
}

void WefaxDecoder::stop() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (state_ == WefaxState::Receiving) {
        state_ = WefaxState::Stopped;
    } else if (state_ == WefaxState::StartTone) {
        state_ = WefaxState::Idle;
    }
}

void WefaxDecoder::clear() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (state_ == WefaxState::Receiving) {
        beginRecordingLocked();
        return;
    }
    raw_.clear();
    raw_.shrink_to_fit();
    if (state_ == WefaxState::Stopped) state_ = WefaxState::Idle;
    anchor_ = 0.0;
    manualAnchor_ = false;
    invalidateRenderLocked();
    invalidateAnalysisLocked();
}

void WefaxDecoder::beginRecordingLocked() {
    raw_.clear();
    raw_.reserve(static_cast<size_t>(std::max(1.0, rawRate_) * 60.0 * 12.0));
    state_ = WefaxState::Receiving;
    startToneBlocks_ = 0;
    blockRawStart_.clear();
    anchor_ = 0.0;
    manualAnchor_ = false;
    invalidateRenderLocked();
    invalidateAnalysisLocked();
}

void WefaxDecoder::setLineStart(int generation, int line, float fraction) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!renderValid_ || generation != generation_) return;
    anchor_ = firstLineStart_ + (line + static_cast<double>(fraction) - shift_) * samplesPerLine_;
    manualAnchor_ = true;
    invalidateRenderLocked();
}

void WefaxDecoder::invalidateRenderLocked() {
    renderValid_ = false;
}

void WefaxDecoder::invalidateAnalysisLocked() {
    analysisValid_ = false;
}

void WefaxDecoder::service() {
    std::lock_guard<std::mutex> lock(mutex_);
    if (rawRate_ <= 0.0) return;
    double budget = kRenderBudgetSeconds * rawRate_;
    analyzeLocked(budget);
    renderLocked(budget);
}

WefaxStatus WefaxDecoder::status() const {
    std::lock_guard<std::mutex> lock(mutex_);
    int phasing = 0;
    if (phasingDone_) {
        phasing = 3;
    } else if (phasingLocked_) {
        phasing = 2;
    } else if (phasingCount_ > 0) {
        phasing = 1;
    }
    return {state_,
            phasing,
            renderValid_ ? renderedLines_ : 0,
            width_,
            generation_,
            aptTone_,
            ioc_,
            rawRate_ > 0.0 ? static_cast<float>(raw_.size() / rawRate_) : 0.0f,
            stopTones_};
}

int WefaxDecoder::copyRows(int generation, int firstLine, uint8_t* out, int maxLines) const {
    std::lock_guard<std::mutex> lock(mutex_);
    if (!renderValid_ || generation != generation_) return -1;
    int count = std::clamp(renderedLines_ - firstLine, 0, std::max(0, maxLines));
    if (count > 0) {
        std::copy_n(rows_.begin() + static_cast<size_t>(firstLine) * width_,
                    static_cast<size_t>(count) * width_, out);
    }
    return count;
}

// ---------------------------------------------------------------------------------------------
// Rendering

float WefaxDecoder::grayAt(double a, double b) const {
    const double size = static_cast<double>(raw_.size());
    a = std::max(0.0, a);
    b = std::min(size, b);
    if (b <= a) return 0.0f;
    long ia = static_cast<long>(a);
    long ib = static_cast<long>(b);
    double sum;
    if (ia == ib) {
        sum = raw_[ia] * (b - a);
    } else {
        sum = raw_[ia] * (ia + 1 - a);
        for (long k = ia + 1; k < ib; k++) sum += raw_[k];
        if (ib < static_cast<long>(raw_.size())) sum += raw_[ib] * (b - ib);
    }
    return codeToGray(static_cast<float>(sum / (b - a)));
}

void WefaxDecoder::renderLocked(double budgetSamples) {
    if (!renderValid_) {
        width_ = static_cast<int>(std::lround(ioc_ * M_PI));
        samplesPerLine_ = rawRate_ * 60.0 / lpm_ * (1.0 + slantPpm_ * 1e-6);
        firstLineStart_ = std::fmod(anchor_ + shift_ * samplesPerLine_, samplesPerLine_);
        if (firstLineStart_ < 0.0) firstLineStart_ += samplesPerLine_;
        renderedLines_ = 0;
        rows_.clear();
        generation_++;
        renderValid_ = true;
    }
    const double size = static_cast<double>(raw_.size());
    const double step = samplesPerLine_ / width_;
    while (budgetSamples > 0.0) {
        double start = firstLineStart_ + renderedLines_ * samplesPerLine_;
        if (start + samplesPerLine_ > size) break;
        size_t offset = static_cast<size_t>(renderedLines_) * width_;
        rows_.resize(offset + width_);
        for (int p = 0; p < width_; p++) {
            float gray = grayAt(start + p * step, start + (p + 1) * step);
            if (invert_) gray = 255.0f - gray;
            rows_[offset + p] = static_cast<uint8_t>(gray + 0.5f);
        }
        renderedLines_++;
        budgetSamples -= samplesPerLine_;
    }
}

// Phasing: lines that are mostly black with one short white pulse (or the inverse). Their
// profiles are added up; the pulse position gives the line start.
void WefaxDecoder::analyzeLocked(double budgetSamples) {
    if (!analysisValid_) {
        analysisSpl_ = rawRate_ * 60.0 / lpm_ * (1.0 + slantPpm_ * 1e-6);
        analysisLine_ = 0;
        phasingCount_ = 0;
        nonPhasingRun_ = 0;
        phasingPolarity_ = 0;
        phasingLocked_ = false;
        phasingDone_ = false;
        phasingAcc_.assign(kProfileBins, 0.0);
        profile_.assign(kProfileBins, 0.0f);
        analysisValid_ = true;
    }
    if (phasingDone_ || manualAnchor_) return;
    const double size = static_cast<double>(raw_.size());
    const double binLength = analysisSpl_ / kProfileBins;
    const int pulseBins = static_cast<int>(std::lround(kPhasingPulse * kProfileBins));
    while (budgetSamples > 0.0 && !phasingDone_) {
        double start = analysisLine_ * analysisSpl_;
        if (start + analysisSpl_ > size) break;
        analysisLine_++;
        budgetSamples -= analysisSpl_;

        int white = 0, black = 0;
        for (int b = 0; b < kProfileBins; b++) {
            float g = grayAt(start + b * binLength, start + (b + 1) * binLength);
            profile_[b] = g;
            if (g > 170.0f) white++;
            if (g < 85.0f) black++;
        }
        // Polarity: +1 = black line with a white pulse, -1 = white line with a black pulse.
        int polarity = 0;
        if (black >= 0.75 * kProfileBins && white >= 0.02 * kProfileBins && white <= 0.10 * kProfileBins) {
            polarity = 1;
        } else if (white >= 0.75 * kProfileBins && black >= 0.02 * kProfileBins && black <= 0.10 * kProfileBins) {
            polarity = -1;
        }
        bool phasing = false;
        if (polarity != 0 && (phasingPolarity_ == 0 || polarity == phasingPolarity_)) {
            // The pulse must be in one place: most of it inside a window twice the pulse width.
            int window = 2 * pulseBins;
            int pulseTotal = polarity > 0 ? white : black;
            int best = 0, run = 0;
            auto isPulse = [&](int b) { return polarity > 0 ? profile_[b] > 170.0f : profile_[b] < 85.0f; };
            for (int b = 0; b < window; b++) run += isPulse(b);
            for (int b = 0; b < kProfileBins; b++) {
                best = std::max(best, run);
                run += isPulse((b + window) % kProfileBins) - isPulse(b);
            }
            phasing = best >= 0.8 * pulseTotal;
        }

        if (phasing) {
            phasingPolarity_ = polarity;
            for (int b = 0; b < kProfileBins; b++) {
                phasingAcc_[b] += polarity > 0 ? profile_[b] : 255.0f - profile_[b];
            }
            phasingCount_++;
            nonPhasingRun_ = 0;
            if (phasingCount_ == kPhasingLockLines) applyPhasingLocked();
        } else if (phasingCount_ > 0) {
            if (++nonPhasingRun_ >= kPhasingEndLines) {
                if (phasingCount_ >= kPhasingLockLines) {
                    applyPhasingLocked();  // final, from all phasing lines
                    phasingDone_ = true;
                } else {
                    // A few stray lines, not a phasing signal: start over.
                    phasingCount_ = 0;
                    phasingPolarity_ = 0;
                    std::fill(phasingAcc_.begin(), phasingAcc_.end(), 0.0);
                }
            }
        }
    }
}

void WefaxDecoder::applyPhasingLocked() {
    const int n = kProfileBins;
    const int pulseBins = static_cast<int>(std::lround(kPhasingPulse * n));
    // Window of the pulse width with the most "pulse" in it.
    double sum = 0.0;
    for (int b = 0; b < pulseBins; b++) sum += phasingAcc_[b];
    double bestSum = sum;
    int bestStart = 0;
    for (int b = 1; b < n; b++) {
        sum += phasingAcc_[(b + pulseBins - 1) % n] - phasingAcc_[b - 1];
        if (sum > bestSum) {
            bestSum = sum;
            bestStart = b;
        }
    }
    // Sub-bin center: centroid over the window and half a pulse on both sides, above the
    // average level outside it.
    double outside = 0.0;
    int outsideCount = 0;
    for (int b = 0; b < n; b++) {
        int d = ((b - bestStart) % n + n) % n;
        if (d >= 2 * pulseBins && d < n - pulseBins) {
            outside += phasingAcc_[b];
            outsideCount++;
        }
    }
    double base = outsideCount > 0 ? outside / outsideCount : 0.0;
    double weightSum = 0.0, moment = 0.0;
    for (int k = -pulseBins / 2; k < pulseBins + pulseBins / 2; k++) {
        double w = std::max(0.0, phasingAcc_[((bestStart + k) % n + n) % n] - base);
        weightSum += w;
        moment += w * (k + 0.5);
    }
    double center = bestStart + (weightSum > 0.0 ? moment / weightSum : 0.5 * pulseBins);
    // The pulse goes to the left edge of the image: its center at half a pulse width.
    double startFraction = center / n - 0.5 * kPhasingPulse;
    anchor_ = startFraction * analysisSpl_;
    phasingLocked_ = true;
    invalidateRenderLocked();
}
