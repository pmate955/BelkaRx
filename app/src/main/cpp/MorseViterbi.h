#pragma once

#include <cstdint>
#include <string>
#include <vector>

// Soft-decision Morse decoder: finds the most probable sequence of dots, dashes and gaps.
//
// Input: one log-likelihood ratio per envelope sample, log p(sample | key down) / p(sample |
// key up). Nothing is decided per sample. Instead, a Viterbi search over a semi-Markov model
// weighs whole elements: each candidate mark or gap scores the evidence of all its samples plus
// how well its length fits the timing (dot 1, dash 3, gaps 1 / 3 / 7 units), and the elements
// have to spell valid characters (a walk in the Morse tree). So a dash broken by a noise spike,
// or a gap filled by one, is still read as what fits best overall.
//
// The samples are summed into bins of about 1/4 dot; the speed comes from outside (the dot
// length estimate). Text is committed with a delay of a few characters, once the best path
// can no longer change it. When the speed changes a lot (the start of a transmission: the
// estimate settles only after a few elements), the undecided samples are decoded again with
// the new bins, so the first characters are not lost.
class MorseViterbi {
public:
    MorseViterbi();

    // ditSamples: current dot length in envelope samples. Text decided so far is appended to out.
    void push(float llr, float ditSamples, std::string& out);
    // Commits all text of the best path (end of a transmission, or before a reset).
    void flush(std::string& out);
    void reset();

private:
    // States: a mark may start at tree node n (kMarkStart), a gap may start after the element
    // that led to node n (kGapStart), or idle (between words, any length of silence).
    enum Kind : uint8_t { kMarkStart = 0, kGapStart = 1, kIdle = 2 };
    struct Back {
        int16_t ago = 0;      // bins back to the previous state
        uint8_t kind = 0;     // previous state's kind
        uint8_t node = 0;     // previous state's node
        int16_t symbol = -1;  // character decided on this transition (index into symbols_), or -1
        bool space = false;   // ... followed by a word space
    };

    static constexpr int kNodes = 128;     // Morse tree as a heap: root 1, dot 2n, dash 2n+1
    static constexpr int kRing = 128;      // scores kept for the longest element (bins)
    static constexpr int kHistory = 1024;  // back pointers kept for the traceback (bins)

    void setTiming(float unitBins);
    void startBins(float ditSamples);
    void addSample(float llr, std::string& out);
    void step();
    void commit(int64_t upTo, std::string& out);
    double& score(int64_t t, Kind kind, int node);
    Back& back(int64_t t, Kind kind, int node);

    // Tree: which nodes lie on the way to a character, and the character at each node.
    bool nodeUsed_[kNodes] = {};
    int nodeSymbol_[kNodes];
    std::vector<std::string> symbols_;

    // Binning.
    int binSamples_ = 0;      // 0: not started
    float unitBins_ = 4.0f;   // dot length in bins
    int binFill_ = 0;
    double binSum_ = 0.0;

    // Duration log-priors per length in bins: dot, dash, gap in a character, between
    // characters, between words.
    std::vector<float> durDot_, durDash_, durGap1_, durGap3_, durGap7_;
    float idleStep_ = 0.0f;

    int64_t t_ = 0;                 // bins processed
    std::vector<double> prefix_;    // ring: sum of the bin LLRs up to bin t
    std::vector<double> scores_;    // ring of [kind][node] per bin
    std::vector<Back> backs_;       // history of [kind][node] per bin
    int64_t committed_ = 0;         // text up to this bin is out

    // Recent samples, for decoding them again after a speed change.
    static constexpr int kReplay = 4096;
    std::vector<float> recent_;
    int64_t samples_ = 0;           // samples received
    int64_t binOrigin_ = 0;         // sample where bin 0 of the current binning starts
};
