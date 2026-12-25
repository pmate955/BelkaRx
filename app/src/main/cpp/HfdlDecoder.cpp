#include "HfdlDecoder.h"

#include <algorithm>
#include <cmath>
#include <numeric>

#ifdef HFDL_DEBUG
#include <cstdio>
#include <cstdlib>
#define HFDL_LOG(...) std::fprintf(stderr, __VA_ARGS__)
// Bench only: HFDL_<NAME>=value overrides a tuning constant.
#define TUNE(name, value) (std::getenv("HFDL_" #name) ? static_cast<float>(std::atof(std::getenv("HFDL_" #name))) : (value))
#else
#define HFDL_LOG(...) ((void)0)
#define TUNE(name, value) (value)
#endif

namespace {

using cf = std::complex<float>;

constexpr double kPi = 3.14159265358979323846;
constexpr int kSps = 4;               // samples per symbol at kRate
constexpr int kALen = 127;
constexpr int kM1Len = 127;
constexpr int kM2Len = 15;
constexpr int kTLen = 15;
constexpr int kDataLen = 30;
constexpr int kPreambleSyms = 2 * kALen + kM1Len + kM2Len + 9 * kTLen;  // 531, from the first A
constexpr int kM1Start = 2 * kALen;                                      // 254
constexpr int kM2Start = kM1Start + kM1Len;                              // 381
constexpr int kTrainStart = kM2Start + kM2Len;                           // 396
constexpr float kDetectThreshold = 0.28f;
#define kDetectThresholdT TUNE(DET, kDetectThreshold)   // |sum| / sum|.| of the differential A correlation
constexpr float kHalfThreshold = 0.2f; 
#define kHalfThresholdT TUNE(HALF, kHalfThreshold)     // the same for each A on its own
constexpr float kM1Threshold = 0.5f;       // normalized agreement with the best M1 sequence
constexpr float kMaxTrainingError = 2.0f;  // mean |error|^2 over M2 + 9 T (-3 dB SNR): else no frame
constexpr double kMaxFreqOffsetHz = 450.0; // the channel filter passes the burst up to about this offset
constexpr int kEqTaps = 11;               // T/2 spaced
constexpr int kEqCenter = kEqTaps / 2;
constexpr int kVariants = 4;              // demodulation attempts for a frame that fails its CRC
constexpr int kIterations = 2;            // then passes with the re-encoded data as the reference
constexpr int kPad = 40;                   // T/2 samples kept around the burst for the equalizer

// A sequence (127 bits, first bit = MSB of the first octet; the last bit is padding).
constexpr uint8_t kAOctets[16] = {0x5B, 0xBC, 0x74, 0x57, 0x03, 0xD9, 0x89, 0x39,
                                  0xF2, 0x08, 0xD5, 0x36, 0x94, 0x2C, 0x32, 0xFE};
// M1/M2: shifts of this 127-bit sequence select the frame type.
constexpr uint8_t kM1Bits[kM1Len] = {
    0,1,1,1,0,1,1,0,1,1,1,1,0,1,0,0,0,1,0,1,1,0,0,
    1,0,1,1,1,1,1,0,0,0,1,0,0,0,0,0,0,1,1,0,0,1,1,0,1,1,
    0,0,0,1,1,1,0,0,1,1,1,0,1,0,1,1,1,0,0,0,0,1,0,0,1,1,
    0,0,0,0,0,1,0,1,0,1,0,1,1,0,1,0,0,1,0,0,1,0,1,0,0,1,
    1,1,1,0,0,1,0,0,0,1,1,0,1,0,1,0,0,0,0,1,1,1,1,1,1,1};
constexpr int kM1Shifts[8] = {72, 82, 113, 123, 61, 103, 93, 9};
constexpr uint32_t kTBits = 0x9AF;  // training sequence, 15 bits, first bit = MSB

struct FrameType {
    int bitsPerSymbol;  // 1 BPSK, 2 4-PSK, 3 8-PSK
    int dataFrames;     // 72 single slot, 168 double slot
    int codeRate;       // 2: r=1/2, 4: r=1/4 (each coded bit sent twice)
    int columnShift;    // interleaver
};
constexpr FrameType kFrameTypes[8] = {
    {1, 72, 4, 17}, {1, 72, 2, 17}, {2, 72, 2, 17}, {3, 72, 2, 17},
    {1, 168, 4, 23}, {1, 168, 2, 23}, {2, 168, 2, 23}, {3, 168, 2, 23},
};

int bitRateOf(int m1) {
    const FrameType& t = kFrameTypes[m1];
    return static_cast<int>(1800 * t.bitsPerSymbol / t.codeRate * kDataLen / (kDataLen + kTLen));
}

struct Sequences {
    float a[kALen];
    float m1[8][kM1Len];
    float t[kTLen];
    float diffSign[kALen];  // a[k] * a[k-1]
    Sequences() {
        for (int k = 0; k < kALen; k++) {
            int bit = (kAOctets[k / 8] >> (7 - k % 8)) & 1;
            a[k] = bit ? -1.0f : 1.0f;  // bit 0 = +1
        }
        diffSign[0] = 0.0f;
        for (int k = 1; k < kALen; k++) diffSign[k] = a[k] * a[k - 1];
        for (int s = 0; s < 8; s++) {
            for (int j = 0; j < kM1Len; j++) m1[s][j] = kM1Bits[(kM1Shifts[s] + j) % kM1Len] ? -1.0f : 1.0f;
        }
        for (int j = 0; j < kTLen; j++) t[j] = ((kTBits >> (kTLen - 1 - j)) & 1) ? -1.0f : 1.0f;
    }
};
const Sequences& seq() {
    static const Sequences s;
    return s;
}

int parity(uint32_t x) {
    x ^= x >> 16;
    x ^= x >> 8;
    x ^= x >> 4;
    x ^= x >> 2;
    x ^= x >> 1;
    return static_cast<int>(x & 1);
}

// Data scrambler: 15-bit LFSR, restarted every 120 symbols; a 1 flips the symbol by 180 degrees.
struct Scrambler {
    uint32_t v = 0x4D4B;
    int pos = 0;
    int next() {
        if (pos == 120) {
            pos = 0;
            v = 0x4D4B;
        }
        pos++;
        int b = parity(v & 0x4001);
        v = ((v << 1) | static_cast<uint32_t>(b)) & 0x7FFF;
        return b;
    }
};

// Nearest M-PSK point (point m at m * 360/M degrees).
cf nearestPsk(cf z, int bps) {
    if (bps == 1) return cf(z.real() >= 0.0f ? 1.0f : -1.0f, 0.0f);
    int m = 1 << bps;
    double step = 2.0 * kPi / m;
    int idx = static_cast<int>(std::lround(std::arg(z) / step));
    idx = ((idx % m) + m) % m;
    return cf(static_cast<float>(std::cos(idx * step)), static_cast<float>(std::sin(idx * step)));
}

// K=7, r=1/2 soft Viterbi decoder. Coded bits: 0..255 (255 = sure 1), two per data bit, the
// first from polynomial 0x6D, the second from 0x4F (register: newest bit at the LSB).
void viterbiDecode(const std::vector<uint8_t>& soft, int dataBits, std::vector<uint8_t>& bits) {
    static uint8_t outputs[128];
    static bool init = false;
    if (!init) {
        for (int r = 0; r < 128; r++) outputs[r] = static_cast<uint8_t>(parity(r & 0x6D) << 1 | parity(r & 0x4F));
        init = true;
    }
    std::vector<uint64_t> decisions(dataBits);
    uint32_t metric[64], next[64];
    for (int s = 0; s < 64; s++) metric[s] = s == 0 ? 0u : 1u << 20;
    for (int t = 0; t < dataBits; t++) {
        int s0 = soft[2 * t], s1 = soft[2 * t + 1];
        uint32_t cost[4];
        for (int o = 0; o < 4; o++) {
            cost[o] = static_cast<uint32_t>(((o & 2) ? 255 - s0 : s0) + ((o & 1) ? 255 - s1 : s1));
        }
        uint64_t dec = 0;
        uint32_t best = UINT32_MAX;
        for (int ns = 0; ns < 64; ns++) {
            int b = ns & 1;
            int p0 = ns >> 1, p1 = p0 | 32;
            uint32_t m0 = metric[p0] + cost[outputs[(p0 << 1 | b) & 127]];
            uint32_t m1 = metric[p1] + cost[outputs[(p1 << 1 | b) & 127]];
            if (m1 < m0) {
                next[ns] = m1;
                dec |= 1ull << ns;
            } else {
                next[ns] = m0;
            }
            best = std::min(best, next[ns]);
        }
        for (int s = 0; s < 64; s++) metric[s] = next[s] - best;
        decisions[t] = dec;
    }
    int state = 0;
    for (int s = 1; s < 64; s++) {
        if (metric[s] < metric[state]) state = s;
    }
    bits.assign(dataBits, 0);
    for (int t = dataBits - 1; t >= 0; t--) {
        bits[t] = static_cast<uint8_t>(state & 1);
        int pred = static_cast<int>((decisions[t] >> state) & 1);
        state = (state >> 1) | (pred << 5);
    }
}

// Coded bit order: for the q-th bit read out of the deinterleaver, the index of the received bit
// (symbol * bitsPerSymbol + bit, MSB first) it came from.
std::vector<int> interleaverMap(const FrameType& type, int nBits) {
    constexpr int kRows = 40;
    const int cols = nBits / kRows;
    std::vector<int> cellToBit(static_cast<size_t>(kRows) * cols, 0);
    int row = 0, col = 0;
    for (int bit = 0; bit < kRows * cols; bit++) {
        cellToBit[static_cast<size_t>(row) * cols + col] = bit;
        if (++row == kRows) {
            row = 0;
            col++;
        }
        col -= type.columnShift;
        if (col < 0) col += cols;
    }
    std::vector<int> map(static_cast<size_t>(kRows) * cols);
    row = col = 0;
    for (size_t q = 0; q < map.size(); q++) {
        map[q] = cellToBit[static_cast<size_t>(row) * cols + col];
        row = (row + 9) % kRows;
        if (row == 0) col++;
    }
    return map;
}

// The data symbols (before scrambling) that carry `bits`: convolutional code, repetition (r=1/4),
// interleaver, Gray-coded PSK. Used as the reference for a second demodulation pass.
std::vector<cf> reencode(const FrameType& type, const std::vector<uint8_t>& bits, int symbols) {
    const int bps = type.bitsPerSymbol;
    const int nBits = symbols * bps;
    std::vector<uint8_t> coded;
    coded.reserve(static_cast<size_t>(nBits));
    int reg = 0;
    for (uint8_t b : bits) {
        reg = ((reg << 1) | b) & 127;
        uint8_t c0 = static_cast<uint8_t>(parity(static_cast<uint32_t>(reg & 0x6D)));
        uint8_t c1 = static_cast<uint8_t>(parity(static_cast<uint32_t>(reg & 0x4F)));
        coded.push_back(c0);
        if (type.codeRate == 4) coded.push_back(c0);
        coded.push_back(c1);
        if (type.codeRate == 4) coded.push_back(c1);
    }
    std::vector<int> map = interleaverMap(type, nBits);
    std::vector<uint8_t> rx(static_cast<size_t>(nBits), 0);
    for (size_t q = 0; q < map.size() && q < coded.size(); q++) rx[static_cast<size_t>(map[q])] = coded[q];
    const int points = 1 << bps;
    std::vector<cf> out(static_cast<size_t>(symbols));
    for (int sIdx = 0; sIdx < symbols; sIdx++) {
        int sym = 0;
        for (int j = 0; j < bps; j++) sym = (sym << 1) | rx[static_cast<size_t>(sIdx * bps + j)];
        int m = sym;
        for (int g = sym >> 1; g != 0; g >>= 1) m ^= g;  // Gray decode
        double a = 2.0 * kPi * m / points;
        out[static_cast<size_t>(sIdx)] = cf(static_cast<float>(std::cos(a)), static_cast<float>(std::sin(a)));
    }
    return out;
}

}  // namespace

// ---------------------------------------------------------------------------------------------
// Resampler

void HfdlDecoder::Resampler::design(int up, int down, double fsIn, double cutoffHz, double transitionHz) {
    L = std::max(1, up);
    M = std::max(1, down);
    double fsProto = fsIn * L;
    int n = static_cast<int>(std::ceil(5.5 * fsProto / transitionHz));
    K = (n + L - 1) / L;
    n = K * L;
    std::vector<double> h(n);
    double fc = cutoffHz / fsProto;
    double mid = 0.5 * (n - 1);
    double sum = 0.0;
    for (int i = 0; i < n; i++) {
        double t = i - mid;
        double sinc = std::fabs(t) < 1e-9 ? 2.0 * fc : std::sin(2.0 * kPi * fc * t) / (kPi * t);
        double x = n > 1 ? static_cast<double>(i) / (n - 1) : 0.5;
        double w = 0.42 - 0.5 * std::cos(2.0 * kPi * x) + 0.08 * std::cos(4.0 * kPi * x);
        h[i] = sinc * w;
        sum += h[i];
    }
    phases.assign(L, std::vector<float>(K, 0.0f));
    for (int p = 0; p < L; p++) {
        for (int j = 0; j < K; j++) {
            phases[p][K - 1 - j] = static_cast<float>(h[p + j * L] * L / sum);
        }
    }
    clear();
}

void HfdlDecoder::Resampler::clear() {
    buf.assign(2 * K, cf{});
    pos = 0;
    inCount = outCount = 0;
}

template <typename F>
void HfdlDecoder::Resampler::push(cf x, F&& out) {
    buf[pos] = buf[pos + K] = x;
    pos = pos + 1 == K ? 0 : pos + 1;
    int64_t cur = inCount++;
    while (outCount * M / L <= cur) {
        const std::vector<float>& h = phases[static_cast<size_t>(outCount * M % L)];
        const cf* w = &buf[pos];
        float re = 0.0f, im = 0.0f;
        for (int k = 0; k < K; k++) {
            re += h[k] * w[k].real();
            im += h[k] * w[k].imag();
        }
        outCount++;
        out(cf(re, im));
    }
}

// ---------------------------------------------------------------------------------------------
// Audio thread

void HfdlDecoder::configure(int sampleRate, double centerHz) {
    if (sampleRate <= 0) return;
    if (sampleRate != sampleRate_) {
        sampleRate_ = sampleRate;
        int d1 = std::max(1, static_cast<int>(std::lround(sampleRate / 12000.0)));
        double fs1 = static_cast<double>(sampleRate) / d1;
        double transition1 = std::max(1000.0, fs1 - 2.0 * 1900.0);
        int taps1 = d1 > 1 ? static_cast<int>(std::ceil(5.5 * sampleRate / transition1)) : 1;
        dec1_.design(sampleRate, 0.5 * fs1, taps1, d1, true);
        long fsi = std::lround(fs1);
        long g = std::gcd(7200L, fsi);
        resampler_.design(static_cast<int>(7200 / g), static_cast<int>(fsi / g), fs1, 1650.0, 700.0);
        centerHz_ = centerHz + 1e9;  // force the oscillator update below
        reset();
    }
    if (std::fabs(centerHz - centerHz_) > 1e-6) {
        centerHz_ = centerHz;
        osc_.setFrequency(-centerHz, sampleRate_);
    }
}

void HfdlDecoder::reset() {
    osc_.re = 1.0;
    osc_.im = 0.0;
    dec1_.clear();
    resampler_.clear();
    std::fill(ring_.begin(), ring_.end(), cf{});
    std::fill(diff_.begin(), diff_.end(), cf{});
    std::fill(diffMag_.begin(), diffMag_.end(), 0.0f);
    std::fill(corrHist_.begin(), corrHist_.end(), cf{});
    std::fill(magHist_.begin(), magHist_.end(), 0.0f);
    count_ = 0;
    peakActive_ = false;
    holdoffUntil_ = 0;
    pending_.clear();
    powerAvg_ = 0.0f;
    std::lock_guard<std::mutex> lock(mutex_);
    status_.inFrame = false;
}

void HfdlDecoder::clearAircraft() {
    std::lock_guard<std::mutex> lock(mutex_);
    protocol_.clear();
}

void HfdlDecoder::process(const float* inI, const float* inQ, int count) {
    if (sampleRate_ <= 0) return;
    for (int n = 0; n < count; n++) {
        float i, q;
        osc_.mix(inI[n], inQ[n], i, q);
        float di, dq;
        if (dec1_.push(i, q, di, dq)) {
            resampler_.push(cf(di, dq), [this](cf s) { pushSample(s); });
        }
    }
    osc_.normalize();
    serviceBursts();
    std::lock_guard<std::mutex> lock(mutex_);
    status_.levelDb = 10.0f * std::log10(powerAvg_ + 1e-12f);
}

void HfdlDecoder::pushSample(cf s) {
    const Sequences& sq = seq();
    int64_t n = count_;
    size_t slot = static_cast<size_t>(n) & kRingMask;
    ring_[slot] = s;
    powerAvg_ += (std::norm(s) - powerAvg_) * 2e-4f;
    cf d = n >= kSps ? s * std::conj(at(n - kSps)) : cf{};
    diff_[slot] = d;
    diffMag_[slot] = std::abs(d);
    count_ = n + 1;

    // Differential correlation with one A sequence ending at n (symbol k at n - 4 (126 - k)).
    cf acc{};
    float mag = 0.0f;
    for (int k = 1; k < kALen; k++) {
        size_t idx = static_cast<size_t>(n - kSps * (kALen - 1 - k)) & kRingMask;
        acc += sq.diffSign[k] * diff_[idx];
        mag += diffMag_[idx];
    }
    size_t h = static_cast<size_t>(n) % kHistSize;
    corrHist_[h] = acc;
    magHist_[h] = mag;
    if (n < kSps * (3 * kALen)) return;

    // Both A sequences: A1 ends 127 symbols before A2.
    size_t h1 = static_cast<size_t>(n - kSps * kALen) % kHistSize;
    cf corr1 = corrHist_[h1];
    float mag1 = magHist_[h1];
    cf corr = acc + corr1;
    float total = mag + mag1;
    float rho = total > 1e-20f ? std::abs(corr) / total : 0.0f;
    // Each A on its own must match too, at a similar level and frequency: a single A (or one
    // after silence) is not a preamble.
    if (rho > kDetectThresholdT) {
        float rho1 = mag1 > 1e-20f ? std::abs(corr1) / mag1 : 0.0f;
        float rho2 = mag > 1e-20f ? std::abs(acc) / mag : 0.0f;
        float agree = std::real(acc * std::conj(corr1)) / (std::abs(acc) * std::abs(corr1) + 1e-30f);
        if (rho1 < kHalfThresholdT || rho2 < kHalfThresholdT || mag > 4.0f * mag1 || mag1 > 4.0f * mag ||
            agree < 0.7f) {
            rho = 0.0f;
        }
    }

    if (peakActive_) {
        if (rho > peakRho_) {
            peakRho_ = rho;
            peakIdx_ = n;
            peakCorr_ = corr;
        } else if (n - peakIdx_ >= 16 * kSps) {
            peakActive_ = false;
            holdoffUntil_ = peakIdx_ + kSps * 8;
            int64_t start = peakIdx_ - kSps * (2 * kALen - 1);
            bool duplicate = false;
            for (const Pending& p : pending_) duplicate |= std::llabs(p.start - start) < 64;
            double freqHz = std::arg(peakCorr_) * kSymbolRate / (2.0 * kPi);
            // Further off, the burst would not fit through the channel filter.
            if (!duplicate && std::fabs(freqHz) < kMaxFreqOffsetHz) {
                Pending p;
                p.start = start;
                p.freqHz = freqHz;
                pending_.push_back(p);
                HFDL_LOG("preamble at %.3f s rho %.3f freq %+.1f Hz\n", start / kRate, peakRho_, p.freqHz);
            }
        }
    } else if (n >= holdoffUntil_ && rho > kDetectThresholdT) {
        peakActive_ = true;
        peakRho_ = rho;
        peakIdx_ = n;
        peakCorr_ = corr;
    }
}

HfdlDecoder::cf HfdlDecoder::interp(double t) const {
    double fl = std::floor(t);
    int64_t i = static_cast<int64_t>(fl);
    float mu = static_cast<float>(t - fl);
    cf y0 = at(i - 1), y1 = at(i), y2 = at(i + 1), y3 = at(i + 2);
    cf a = -0.5f * y0 + 1.5f * y1 - 1.5f * y2 + 0.5f * y3;
    cf b = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    cf c = -0.5f * y0 + 0.5f * y2;
    return ((a * mu + b) * mu + c) * mu + y1;
}

void HfdlDecoder::serviceBursts() {
    while (!pending_.empty()) {
        Pending& p = pending_.front();
        if (p.start - 4 * kPad < count_ - kRingSize + 1024) {  // overwritten (should not happen)
            pending_.pop_front();
            continue;
        }
        if (p.m1 < 0) {
            if (count_ < p.start + kSps * (kM2Start + 8) + 4 * kPad) break;
            BurstResult r;
            runBurst(p, true, r);
            if (!r.decided) {  // not a preamble after all
                pending_.pop_front();
                continue;
            }
            p.m1 = r.m1;
            std::lock_guard<std::mutex> lock(mutex_);
            status_.inFrame = true;
            status_.freqErrHz = r.freqHz;
        }
        int totalSyms = kPreambleSyms + kFrameTypes[p.m1].dataFrames * (kDataLen + kTLen);
        if (count_ < p.start + kSps * (totalSyms + 8) + 4 * kPad) break;
        Pending done = p;
        pending_.pop_front();

        // A weak frame that fails its CRC is demodulated again with slightly different timing and
        // loop settings; the CRC tells which attempt (if any) is right.
        HfdlFrameInfo info;
        info.bitRate = bitRateOf(done.m1);
        info.doubleSlot = kFrameTypes[done.m1].dataFrames > 72;
        BurstResult r;
        std::vector<uint8_t> firstBits;
        bool decoded = false;
        for (int variant = 0; variant < kVariants + kIterations && !decoded; variant++) {
            r = BurstResult();
            bool ok;
            if (variant < kVariants) {
                ok = runBurst(done, false, r, variant);
                if (variant == 0) firstBits = r.bits;
            } else {
                // Second pass: the first attempt's decoded bits, encoded again, are the reference
                // for the data symbols (most are right even when the CRC failed).
                if (firstBits.empty()) break;
                const FrameType& type = kFrameTypes[done.m1];
                std::vector<cf> ref = reencode(type, firstBits, type.dataFrames * kDataLen);
                ok = runBurst(done, false, r, 0, &ref);
                firstBits = r.bits;
            }
            if (!ok && r.falseAlarm) break;
            info.snrDb = r.snrDb;
            info.freqErrHz = r.freqHz;
            std::lock_guard<std::mutex> lock(mutex_);
            decoded = ok && protocol_.parse(r.octets.data(), r.octets.size(), info, text_, events_);
            if (decoded && variant > 0) HFDL_LOG("  decoded on attempt %d\n", variant + 1);
        }

        std::lock_guard<std::mutex> lock(mutex_);
        status_.inFrame = false;
        for (const Pending& q : pending_) status_.inFrame |= q.m1 >= 0;
        if (decoded) {
            status_.framesOk++;
            status_.bitRate = info.bitRate;
            status_.snrDb = r.snrDb;
        } else if (r.falseAlarm) {
            HFDL_LOG("  not a frame (training symbols not received)\n");
        } else {
            status_.framesBad++;
            HFDL_LOG("  CRC failed:");
            for (size_t i = 0; i < r.octets.size() && i < 24; i++) HFDL_LOG(" %02X", r.octets[i]);
            HFDL_LOG("\n");
        }
        if (text_.size() > 200000) text_.erase(0, text_.size() - 100000);
        if (events_.size() > 200000) events_.erase(0, events_.size() - 100000);
    }
}

bool HfdlDecoder::runBurst(const Pending& p, bool decideOnly, BurstResult& out, int variant,
                           const std::vector<cf>* dataRef) {
    // Attempts: 0 normal, 1 / 2 timing a fifth of a symbol later / earlier, 3 faster phase loop.
    const double deltaShift = variant == 1 ? 0.8 : variant == 2 ? -0.8 : 0.0;
    const float pllA = variant == 3 ? 0.06f : TUNE(PLL_A, 0.03f);
    const float pllB = variant == 3 ? 0.0015f : TUNE(PLL_B, 0.0002f);
    const Sequences& sq = seq();
    const double t0 = static_cast<double>(p.start);
    double freq = p.freqHz;
    auto rot = [&](double t, double f) {
        double ph = -2.0 * kPi * f * (t - t0) / kRate;
        return cf(static_cast<float>(std::cos(ph)), static_cast<float>(std::sin(ph)));
    };

    // 1. Timing and frequency from the two A sequences (8 blocks of 31 symbols).
    constexpr int kBlocks = 8, kBlockLen = 31;
    auto blocks = [&](double delta, double f, cf* b) {
        for (int j = 0; j < kBlocks; j++) {
            cf acc{};
            for (int k = j * kBlockLen; k < (j + 1) * kBlockLen; k++) {
                double t = t0 + delta + kSps * k;
                acc += interp(t) * rot(t, f) * sq.a[k % kALen];
            }
            b[j] = acc;
        }
    };
    cf b[kBlocks];
    // Grid search: timing (+-half a symbol) x frequency (+-99 Hz around the preamble search's
    // estimate, which can be off by tens of Hz on weak signals; the block refinement below only
    // pulls in about +-29 Hz). Metric: energy of the coherent 31-symbol blocks.
    constexpr int kDeltas = 9, kFreqSteps = 19;
    constexpr double kFreqStepHz = 11.0;
    constexpr int kSearchSyms = kBlocks * kBlockLen;
    float metric[kDeltas][kFreqSteps];
    int bestDelta = 0, bestFreq = kFreqSteps / 2;
    {
        std::vector<cf> v(kSearchSyms);
        for (int i = 0; i < kDeltas; i++) {
            double d = -2.0 + 0.5 * i;
            for (int k = 0; k < kSearchSyms; k++) v[k] = interp(t0 + d + kSps * k) * sq.a[k % kALen];
            for (int fi = 0; fi < kFreqSteps; fi++) {
                double f = freq + (fi - kFreqSteps / 2) * kFreqStepHz;
                double step = -2.0 * kPi * f * kSps / kRate;
                cf ph(1.0f, 0.0f);
                cf stepPh(static_cast<float>(std::cos(step)), static_cast<float>(std::sin(step)));
                float m = 0.0f;
                for (int j = 0; j < kBlocks; j++) {
                    cf acc{};
                    for (int k = j * kBlockLen; k < (j + 1) * kBlockLen; k++) {
                        acc += v[k] * ph;
                        ph *= stepPh;
                    }
                    m += std::norm(acc);
                }
                metric[i][fi] = m;
                if (m > metric[bestDelta][bestFreq] || (i == 0 && fi == 0)) {
                    bestDelta = i;
                    bestFreq = fi;
                }
            }
        }
    }
    freq += (bestFreq - kFreqSteps / 2) * kFreqStepHz;
    float metricAt[kDeltas];
    for (int i = 0; i < kDeltas; i++) metricAt[i] = metric[i][bestFreq];
    int best = bestDelta;
    float* m9 = metricAt;
    double delta = -2.0 + 0.5 * best;
    if (best > 0 && best < 8) {
        double den = m9[best - 1] - 2.0 * m9[best] + m9[best + 1];
        if (den < 0.0) delta += 0.5 * 0.5 * (m9[best - 1] - m9[best + 1]) / den;
    }
    delta += deltaShift;
    for (int pass = 0; pass < 2; pass++) {
        blocks(delta, freq, b);
        cf acc{};
        for (int j = 0; j + 1 < kBlocks; j++) acc += b[j + 1] * std::conj(b[j]);
        freq += std::arg(acc) / (2.0 * kPi * kBlockLen / kSymbolRate);
    }
    cf z{};
    for (int k = 0; k < 2 * kALen; k++) {
        double t = t0 + delta + kSps * k;
        z += interp(t) * rot(t, freq) * sq.a[k % kALen];
    }
    float amp = std::abs(z) / (2 * kALen);
    if (amp < 1e-12f) return false;
    cf gain = std::conj(z) / std::abs(z) / amp;
    out.freqHz = static_cast<float>(freq);

    // 2. T/2 samples of the whole burst.
    int m1 = decideOnly ? -1 : p.m1;
    int totalSyms = decideOnly ? kM2Start : kPreambleSyms + kFrameTypes[m1].dataFrames * (kDataLen + kTLen);
    std::vector<cf> r(static_cast<size_t>(2 * totalSyms + 2 * kPad));
    for (size_t m = 0; m < r.size(); m++) {
        double t = t0 + delta + 2.0 * (static_cast<double>(m) - kPad);
        r[m] = interp(t) * rot(t, freq) * gain;
    }

    // 3. Equalizer and phase loop over the symbols.
    cf w[kEqTaps] = {};
    w[kEqCenter] = 1.0f;
    int shift = 0;  // window offset, T/2 samples (keeps the taps centered)
    double phi = 0.0, nu = 0.0;
    int bps = m1 >= 0 ? kFrameTypes[m1].bitsPerSymbol : 1;
    Scrambler scrambler;
    std::vector<cf> m1Out;
    std::vector<cf> data;
    if (m1 >= 0) data.reserve(static_cast<size_t>(kFrameTypes[m1].dataFrames) * kDataLen);
    double errSum = 0.0;
    int errCount = 0;
    std::vector<float> segErr(m1 >= 0 ? static_cast<size_t>(kFrameTypes[m1].dataFrames) + 1 : 0, 0.0f);
    for (int k = 0; k < totalSyms; k++) {
        int base = 2 * k + shift + kPad - kEqCenter;
        if (base < 0 || base + kEqTaps > static_cast<int>(r.size())) return false;
        cf y{};
        float power = 1e-6f;
        for (int i = 0; i < kEqTaps; i++) {
            y += w[i] * r[static_cast<size_t>(base + i)];
            power += std::norm(r[static_cast<size_t>(base + i)]);
        }
        cf derot(static_cast<float>(std::cos(phi)), static_cast<float>(-std::sin(phi)));
        cf yr = y * derot;

        bool known = true;
        cf d;
        if (k < kM1Start) {
            d = sq.a[k % kALen];
        } else if (k < kM2Start) {
            known = false;
            d = cf(yr.real() >= 0.0f ? 1.0f : -1.0f, 0.0f);
            m1Out.push_back(yr);
        } else if (k < kTrainStart) {
            d = sq.m1[m1][k - kM2Start];
        } else if (k < kPreambleSyms) {
            d = sq.t[(k - kTrainStart) % kTLen];
        } else {
            int j = (k - kPreambleSyms) % (kDataLen + kTLen);
            if (j < kDataLen) {
                known = false;
                float flip = scrambler.next() ? -1.0f : 1.0f;
                cf zz = yr * flip;
                size_t idx = data.size();
                data.push_back(zz);
                d = (dataRef != nullptr && idx < dataRef->size() ? (*dataRef)[idx] : nearestPsk(zz, bps)) * flip;
            } else {
                d = sq.t[j - kDataLen];
            }
        }
        cf e = d - yr;
        if (known && k >= kM2Start) {
            errSum += std::norm(e);
            errCount++;
            // Training sequence error per segment: [0] the last preamble T, [i + 1] the T after
            // data frame i (local noise, for the soft bits).
            if (k >= kPreambleSyms - kTLen && m1 >= 0) {
                int seg = k < kPreambleSyms ? 0 : (k - kPreambleSyms) / (kDataLen + kTLen) + 1;
                segErr[static_cast<size_t>(seg)] += std::norm(e);
            }
        }
        float mu = known ? (k < kM1Start ? TUNE(MU_A, 0.04f) : TUNE(MU_T, 0.025f)) : TUNE(MU_D, 0.008f);
        cf eu = e * std::conj(derot) * (mu / power);
        for (int i = 0; i < kEqTaps; i++) w[i] += eu * std::conj(r[static_cast<size_t>(base + i)]);
        double pe = std::arg(yr * std::conj(d));
        nu += pllB * pe;
        phi += pllA * pe + nu;

        if (k == kM2Start - 1) {
            // Frame type: the M1 sequence that matches best.
            // Normalized by the symbol magnitudes, so noise lifted by the gain cannot pass; the
            // symbols must also have about the level the A sequences trained.
            float level = 0.0f;
            for (int j = 0; j < kM1Len; j++) level += std::fabs(m1Out[j].real());
            float bestCorr = 0.0f;
            int bestType = -1;
            for (int s = 0; s < 8; s++) {
                float c = 0.0f;
                for (int j = 0; j < kM1Len; j++) c += m1Out[j].real() * sq.m1[s][j];
                c /= std::max(level, 1e-6f);
                if (c > bestCorr) {
                    bestCorr = c;
                    bestType = s;
                }
            }
            level /= kM1Len;
            out.decided = bestCorr > kM1Threshold && level > 0.4f && level < 2.5f;
            out.m1 = bestType;
            HFDL_LOG("  M1 %d corr %.3f level %.2f delta %.2f freq %+.1f\n", bestType, bestCorr, level, delta, freq);
            if (decideOnly || !out.decided || bestType != m1) return out.decided && decideOnly;
        }
        if (k == kPreambleSyms - 1 && errCount > 0 && errSum / errCount > kMaxTrainingError) {
            out.falseAlarm = true;  // M2 and the training sequences were not there
            return false;
        }
        // Keep the equalizer centered: follow the timing drift in whole T/2 steps.
        if (k >= kTrainStart && (k - kTrainStart) % (kDataLen + kTLen) == 0) {
            float e2 = 0.0f, c = 0.0f;
            for (int i = 0; i < kEqTaps; i++) {
                e2 += std::norm(w[i]);
                c += (i - kEqCenter) * std::norm(w[i]);
            }
            c = e2 > 0.0f ? c / e2 : 0.0f;
            if (c > 1.2f && shift < kPad - kEqTaps) {
                shift++;
                for (int i = 0; i + 1 < kEqTaps; i++) w[i] = w[i + 1];
                w[kEqTaps - 1] = cf{};
            } else if (c < -1.2f && shift > -(kPad - kEqTaps)) {
                shift--;
                for (int i = kEqTaps - 1; i > 0; i--) w[i] = w[i - 1];
                w[0] = cf{};
            }
        }
    }
    float noiseVar = errCount > 0 ? static_cast<float>(errSum / errCount) : 1.0f;
    out.snrDb = 10.0f * std::log10(1.0f / std::max(noiseVar, 1e-4f));
    HFDL_LOG("  burst M1 %d: %zu data symbols, SNR %.1f dB, shift %d\n", m1, data.size(), out.snrDb, shift);
#ifdef HFDL_DEBUG
    if (const char* dump = std::getenv("HFDL_DUMP")) {
        // Data symbols with the scrambler removed again (raw), for offline analysis.
        static int burstNo = 0;
        char name[512];
        std::snprintf(name, sizeof(name), "%s_%d_m%d.cf32", dump, burstNo++, m1);
        if (FILE* f = std::fopen(name, "wb")) {
            Scrambler s2;
            for (cf z : data) {
                cf raw = z * (s2.next() ? -1.0f : 1.0f);
                std::fwrite(&raw, sizeof(cf), 1, f);
            }
            std::fclose(f);
        }
    }
#endif
    // Noise of each data frame from the training sequences around it (HF fades: the soft bits
    // of a faded stretch get less weight in the Viterbi decoder).
    int frames = kFrameTypes[m1].dataFrames;
    std::vector<float> frameNoise(static_cast<size_t>(frames), noiseVar);
    if (TUNE(LOCAL, 1.0f) > 0.5f) {
        auto segAt = [&](int i) { return segErr[static_cast<size_t>(std::clamp(i, 0, frames))] / kTLen; };
        for (int i = 0; i < frames; i++) {
            float local = (segAt(i) + segAt(i + 1) + 0.5f * (segAt(i - 1) + segAt(i + 2))) / 3.0f;
            frameNoise[static_cast<size_t>(i)] = std::max(local, 0.3f * noiseVar);
        }
    }
    decodeData(m1, data, frameNoise, out.octets, out.bits);
#ifdef HFDL_DEBUG
    {
        // The re-encoded decision should match the received symbols where they were right.
        std::vector<cf> ref = reencode(kFrameTypes[m1], out.bits, static_cast<int>(data.size()));
        int agree = 0;
        for (size_t i = 0; i < data.size(); i++) agree += std::norm(nearestPsk(data[i], bps) - ref[i]) < 1e-3f;
        HFDL_LOG("  re-encoded symbols agree with the received ones: %.1f%%%s\n", 100.0 * agree / data.size(),
                 dataRef ? " (second pass)" : "");
    }
#endif
    return true;
}

void HfdlDecoder::decodeData(int m1, const std::vector<cf>& data, const std::vector<float>& frameNoise,
                             std::vector<uint8_t>& octets, std::vector<uint8_t>& bits) {
    const FrameType& type = kFrameTypes[m1];
    const int bps = type.bitsPerSymbol;
    const int nBits = static_cast<int>(data.size()) * bps;
    constexpr int kRows = 40;
    const int cols = nBits / kRows;
    std::vector<uint8_t> table(static_cast<size_t>(kRows) * cols, 128);

    // Soft demapping (max-log), bits MSB first; point m carries the Gray code of m.
    const int points = 1 << bps;
    cf constellation[8];
    for (int m = 0; m < points; m++) {
        double a = 2.0 * kPi * m / points;
        constellation[m] = cf(static_cast<float>(std::cos(a)), static_cast<float>(std::sin(a)));
    }
    const float soft8 = TUNE(SOFT, 8.0f);
    size_t symbolIndex = 0;
    int row = 0, col = 0;
    for (cf z : data) {
        const float scale = soft8 / std::max(frameNoise[std::min(symbolIndex++ / kDataLen, frameNoise.size() - 1)], 0.02f);
        float dist[8];
        for (int m = 0; m < points; m++) dist[m] = std::norm(z - constellation[m]);
        for (int j = 0; j < bps; j++) {
            int bit = bps - 1 - j;
            float d0 = 1e9f, d1 = 1e9f;
            for (int m = 0; m < points; m++) {
                int sym = m ^ (m >> 1);
                if ((sym >> bit) & 1) d1 = std::min(d1, dist[m]);
                else d0 = std::min(d0, dist[m]);
            }
            float soft = 128.0f + (d0 - d1) * scale;
            uint8_t v = static_cast<uint8_t>(std::clamp(soft, 0.0f, 255.0f));
            if (col < cols) table[static_cast<size_t>(row) * cols + col] = v;
            if (++row == kRows) {
                row = 0;
                col++;
            }
            col -= type.columnShift;
            if (col < 0) col += cols;
        }
    }
    // Read out: the row steps by 9, the column by one after each pass over the rows.
    std::vector<uint8_t> coded;
    coded.reserve(static_cast<size_t>(nBits));
    row = col = 0;
    for (int i = 0; i < kRows * cols; i++) {
        coded.push_back(table[static_cast<size_t>(row) * cols + col]);
        row = (row + 9) % kRows;
        if (row == 0) col++;
    }
#ifdef HFDL_DEBUG
    if (type.codeRate == 4) {
        int agree = 0;
        for (size_t i = 0; i + 1 < coded.size(); i += 2) agree += (coded[i] >= 128) == (coded[i + 1] >= 128);
        HFDL_LOG("  repeated coded bits agree: %.1f%%\n", 100.0 * agree / (coded.size() / 2));
    }
#endif
    if (type.codeRate == 4) {  // each coded bit was sent twice
        std::vector<uint8_t> merged(coded.size() / 2);
        for (size_t i = 0; i < merged.size(); i++) {
            merged[i] = static_cast<uint8_t>((coded[2 * i] + coded[2 * i + 1] + 1) / 2);
        }
        coded.swap(merged);
    }
    int dataBits = static_cast<int>(coded.size() / 2);
    viterbiDecode(coded, dataBits, bits);
#ifdef HFDL_DEBUG
    {
        int reg = 0, errors = 0;
        for (int t = 0; t < dataBits; t++) {
            reg = ((reg << 1) | bits[t]) & 127;
            errors += parity(reg & 0x6D) != (coded[2 * t] >= 128);
            errors += parity(reg & 0x4F) != (coded[2 * t + 1] >= 128);
        }
        HFDL_LOG("  Viterbi: %.1f%% of the coded bits corrected\n", 50.0 * errors / dataBits);
    }
#endif
    octets.assign(static_cast<size_t>((dataBits + 7) / 8), 0);
    for (int i = 0; i < dataBits; i++) {
        if (bits[i]) octets[static_cast<size_t>(i / 8)] |= static_cast<uint8_t>(1u << (i % 8));  // LSB first
    }
}

// ---------------------------------------------------------------------------------------------
// Any thread

std::string HfdlDecoder::takeText() {
    std::lock_guard<std::mutex> lock(mutex_);
    std::string out;
    out.swap(text_);
    return out;
}

std::string HfdlDecoder::takeEvents() {
    std::lock_guard<std::mutex> lock(mutex_);
    std::string out;
    out.swap(events_);
    return out;
}

HfdlStatus HfdlDecoder::status() const {
    std::lock_guard<std::mutex> lock(mutex_);
    return status_;
}
