#pragma once

#include <complex>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <vector>

#include "DspBlocks.h"
#include "HfdlProtocol.h"

struct HfdlStatus {
    int framesOk = 0;      // frames that passed the CRC
    int framesBad = 0;     // preambles found, but the frame did not decode
    int bitRate = 0;       // of the last good frame
    float snrDb = 0.0f;    // of the last good frame
    float freqErrHz = 0.0f;  // signal offset from the marker at the last preamble
    bool inFrame = false;  // a preamble was found and its frame is still being received
    float levelDb = -120.0f;  // channel power (dBFS), smoothed
};

// HFDL (ARINC 753 / ICAO Doc 9741) decoder for the complex I/Q stream, centered on the marker.
//
// HFDL bursts: 1800 symbols/s PSK around 1440 Hz above the (USB) carrier frequency; the
// marker goes on the middle of the ~2.4 kHz wide signal. Burst layout (symbols):
//   prekey 448 | A 127 | A 127 | M1 127 | M2 15 | 9 x T 15 | N x (30 data + 15 T)
// N = 72 (single slot, 1.8 s of data) or 168 (double slot, 4.2 s); M1 (one of 8 shifts of a
// 127-bit sequence) gives the data modulation (BPSK, 4-PSK or 8-PSK), code rate and N.
//
// Signal path (audio thread):
//   I/Q -> mix the marker to 0 Hz -> decimate to ~12 kHz -> 3/5 polyphase resampler with the
//   channel filter (+-1.65 kHz) -> 7200 Hz, 4 samples per symbol
//   -> preamble search: differential correlation with the two A sequences (tolerates a few
//      hundred Hz of mistuning), which also gives the frequency offset
//   -> the burst is demodulated from the buffered samples: timing and frequency refined on
//      the A sequences, T/2-spaced LMS equalizer with a phase loop, trained on the known
//      symbols (A, M2, T) and decision-directed on the data
//   -> descrambling, soft PSK demapping, deinterleaving (40 rows), Viterbi (K=7, r=1/2,
//      1/4 by repetition) -> frame octets -> HfdlProtocol (CRC, text, map events).
//
// Thread safety: configure/process/reset run on the audio thread; take*/status from any thread.
class HfdlDecoder {
public:
    using cf = std::complex<float>;

    void configure(int sampleRate, double centerHz);
    void process(const float* inI, const float* inQ, int count);
    void reset();          // DSP state and pending frames
    void clearAircraft();  // forgets the AC ID -> ICAO address mapping

    std::string takeText();
    std::string takeEvents();
    HfdlStatus status() const;

    static constexpr double kSymbolRate = 1800.0;
    static constexpr double kRate = 7200.0;           // internal sample rate, 4 samples per symbol
    static constexpr double kHalfBandwidthHz = 1250.0;

private:
    // Polyphase rational resampler (complex), L/M with its own low-pass.
    struct Resampler {
        int L = 1, M = 1, K = 1;
        std::vector<std::vector<float>> phases;  // [L][K], oldest input first
        std::vector<cf> buf;                     // each sample twice: contiguous window
        int pos = 0;
        int64_t inCount = 0, outCount = 0;
        void design(int up, int down, double fsIn, double cutoffHz, double transitionHz);
        void clear();
        template <typename F> void push(cf x, F&& out);
    };

    struct Pending {
        int64_t start;  // sample index of the first A1 symbol
        double freqHz;  // frequency offset estimate
        int m1 = -1;    // frame type once known
        int tries = 0;
    };

    struct BurstResult {
        int m1 = -1;
        bool decided = false;  // M1 found
        bool falseAlarm = false;  // the training sequences were missing: not a frame
        std::vector<uint8_t> octets;
        std::vector<uint8_t> bits;  // decoded data bits (for a second pass)
        float snrDb = 0.0f;
        float freqHz = 0.0f;
    };

    void pushSample(cf s);
    void serviceBursts();
    bool runBurst(const Pending& p, bool decideOnly, BurstResult& out, int variant = 0,
                  const std::vector<cf>* dataRef = nullptr);
    void decodeData(int m1, const std::vector<cf>& data, const std::vector<float>& frameNoise,
                    std::vector<uint8_t>& octets, std::vector<uint8_t>& bits);
    cf at(int64_t i) const { return ring_[static_cast<size_t>(i) & kRingMask]; }
    cf interp(double t) const;

    static constexpr int kRingSize = 1 << 17;  // 18 s at 7200 Hz
    static constexpr int kRingMask = kRingSize - 1;
    static constexpr int kHistSize = 1024;     // correlation history (> 2 A sequences)

    // Front end.
    int sampleRate_ = 0;
    double centerHz_ = 0.0;
    Oscillator osc_;
    int oscCount_ = 0;
    ComplexFirDecimator dec1_;
    Resampler resampler_;

    // Sample ring at 7200 Hz.
    std::vector<cf> ring_ = std::vector<cf>(kRingSize);
    std::vector<cf> diff_ = std::vector<cf>(kRingSize);     // s[n] * conj(s[n-4])
    std::vector<float> diffMag_ = std::vector<float>(kRingSize);
    int64_t count_ = 0;

    // Preamble search.
    std::vector<cf> corrHist_ = std::vector<cf>(kHistSize);
    std::vector<float> magHist_ = std::vector<float>(kHistSize);
    bool peakActive_ = false;
    float peakRho_ = 0.0f;
    int64_t peakIdx_ = 0;
    cf peakCorr_{};
    int64_t holdoffUntil_ = 0;
    std::deque<Pending> pending_;
    float powerAvg_ = 0.0f;

    HfdlProtocol protocol_;

    mutable std::mutex mutex_;
    std::string text_, events_;
    HfdlStatus status_;
};
