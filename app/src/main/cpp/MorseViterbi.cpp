#include "MorseViterbi.h"

#include <algorithm>
#include <cmath>

namespace {

constexpr double kNone = -1e300;
constexpr float kBinsPerUnit = 4.0f;   // bins per dot
constexpr float kRebinBelow = 3.0f;    // re-bin when the dot falls outside 3..5.5 bins
constexpr float kRebinAbove = 5.5f;
constexpr float kCommitLagUnits = 24.0f;  // text is final ~2 characters after it was sent
constexpr int kMinCommitLagSamples = 1000;  // ... and at least ~2 s
constexpr int kCommitEvery = 4;           // bins between tracebacks

// Element lengths in dot units: mean, standard deviation, allowed range.
struct Timing {
    float mean, sd, lo, hi;
};
constexpr Timing kDot = {1.0f, 0.3f, 0.3f, 2.2f};
constexpr Timing kDash = {3.0f, 0.6f, 1.6f, 6.0f};
constexpr Timing kGap1 = {1.0f, 0.35f, 0.3f, 2.2f};
constexpr Timing kGap3 = {3.0f, 0.7f, 1.6f, 5.2f};
constexpr Timing kGap7 = {7.0f, 1.5f, 4.5f, 10.0f};

const char* const kCodes[][2] = {
    {".-", "A"}, {"-...", "B"}, {"-.-.", "C"}, {"-..", "D"}, {".", "E"}, {"..-.", "F"},
    {"--.", "G"}, {"....", "H"}, {"..", "I"}, {".---", "J"}, {"-.-", "K"}, {".-..", "L"},
    {"--", "M"}, {"-.", "N"}, {"---", "O"}, {".--.", "P"}, {"--.-", "Q"}, {".-.", "R"},
    {"...", "S"}, {"-", "T"}, {"..-", "U"}, {"...-", "V"}, {".--", "W"}, {"-..-", "X"},
    {"-.--", "Y"}, {"--..", "Z"},
    {"-----", "0"}, {".----", "1"}, {"..---", "2"}, {"...--", "3"}, {"....-", "4"},
    {".....", "5"}, {"-....", "6"}, {"--...", "7"}, {"---..", "8"}, {"----.", "9"},
    {".-.-.-", "."}, {"--..--", ","}, {"..--..", "?"}, {"-..-.", "/"}, {"-...-", "="},
    {".-.-.", "+"}, {"-....-", "-"}, {".----.", "'"}, {"-.--.", "("}, {"-.--.-", ")"},
    {"---...", ":"}, {"-.-.-.", ";"}, {".-..-.", "\""}, {".--.-.", "@"}, {"-.-.--", "!"},
    {"..--.-", "_"}, {".-...", "&"}, {"...-.-", "<SK>"},
};

std::vector<float> durationTable(const Timing& timing, float unitBins) {
    // Log-probability of each length in bins (Gaussian in dot units); index = bins.
    int hi = static_cast<int>(std::floor(timing.hi * unitBins));
    std::vector<float> table(hi + 1, static_cast<float>(kNone));
    for (int d = std::max(1, static_cast<int>(std::ceil(timing.lo * unitBins))); d <= hi; d++) {
        float z = (d / unitBins - timing.mean) / timing.sd;
        table[d] = -0.5f * z * z - std::log(timing.sd * unitBins);
    }
    return table;
}

}  // namespace

MorseViterbi::MorseViterbi() {
    std::fill(std::begin(nodeSymbol_), std::end(nodeSymbol_), -1);
    nodeUsed_[1] = true;
    for (const auto& code : kCodes) {
        int node = 1;
        for (const char* p = code[0]; *p; p++) {
            node = 2 * node + (*p == '-' ? 1 : 0);
            nodeUsed_[node] = true;
        }
        nodeSymbol_[node] = static_cast<int>(symbols_.size());
        symbols_.emplace_back(code[1]);
    }
    prefix_.assign(kRing, 0.0);
    scores_.assign(static_cast<size_t>(kRing) * 3 * kNodes, kNone);
    backs_.assign(static_cast<size_t>(kHistory) * 3 * kNodes, Back{});
    recent_.assign(kReplay, 0.0f);
    reset();
}

void MorseViterbi::reset() {
    samples_ = 0;
    binOrigin_ = 0;
    binSamples_ = 0;
    binFill_ = 0;
    binSum_ = 0.0;
    t_ = 0;
    committed_ = 0;
    std::fill(prefix_.begin(), prefix_.end(), 0.0);
    std::fill(scores_.begin(), scores_.end(), kNone);
    score(0, kIdle, 1) = 0.0;  // start in silence
}

double& MorseViterbi::score(int64_t t, Kind kind, int node) {
    return scores_[(static_cast<size_t>(t % kRing) * 3 + kind) * kNodes + node];
}

MorseViterbi::Back& MorseViterbi::back(int64_t t, Kind kind, int node) {
    return backs_[(static_cast<size_t>(t % kHistory) * 3 + kind) * kNodes + node];
}

void MorseViterbi::setTiming(float unitBins) {
    unitBins_ = unitBins;
    durDot_ = durationTable(kDot, unitBins);
    durDash_ = durationTable(kDash, unitBins);
    durGap1_ = durationTable(kGap1, unitBins);
    durGap3_ = durationTable(kGap3, unitBins);
    durGap7_ = durationTable(kGap7, unitBins);
    idleStep_ = 0.0f;
}

void MorseViterbi::startBins(float ditSamples) {
    binSamples_ = std::max(1, static_cast<int>(std::lround(ditSamples / kBinsPerUnit)));
    setTiming(ditSamples / binSamples_);
}

void MorseViterbi::push(float llr, float ditSamples, std::string& out) {
    if (binSamples_ == 0) {
        startBins(ditSamples);
    } else {
        float unit = ditSamples / binSamples_;
        if (unit < kRebinBelow || unit > kRebinAbove) {
            // The speed changed a lot: keep the text already out, and decode the samples after
            // it again with bins for the new speed.
            int64_t from = binOrigin_ + committed_ * binSamples_;
            from = std::max(from, samples_ - kReplay);
            const int64_t to = samples_;
            int64_t keepSamples = samples_;
            std::fill(scores_.begin(), scores_.end(), kNone);
            std::fill(prefix_.begin(), prefix_.end(), 0.0);
            t_ = 0;
            committed_ = 0;
            binFill_ = 0;
            binSum_ = 0.0;
            score(0, kIdle, 1) = 0.0;
            startBins(ditSamples);
            binOrigin_ = from;
            for (int64_t s = from; s < to; s++) {
                samples_ = s;  // addSample counts it again
                addSample(recent_[s % kReplay], out);
            }
            samples_ = keepSamples;
        } else if (std::fabs(unit - unitBins_) > 0.03f * unitBins_) {
            setTiming(unit);
        }
    }
    recent_[samples_ % kReplay] = llr;
    addSample(llr, out);
}

void MorseViterbi::addSample(float llr, std::string& out) {
    samples_++;
    binSum_ += llr;
    if (++binFill_ < binSamples_) return;
    binFill_ = 0;
    double binLlr = binSum_;
    binSum_ = 0.0;

    t_++;
    prefix_[t_ % kRing] = prefix_[(t_ - 1) % kRing] + binLlr;
    step();
    if (t_ % kCommitEvery == 0) {
        // At least ~2 s late (1000 envelope samples): long enough for the speed estimate to
        // settle at the start of a transmission, so a wrong first guess can still be redone.
        int64_t lag = std::max(static_cast<int64_t>(kCommitLagUnits * unitBins_),
                               static_cast<int64_t>(kMinCommitLagSamples / binSamples_));
        int64_t upTo = t_ - lag;
        if (upTo > committed_) commit(upTo, out);
    }
}

void MorseViterbi::step() {
    const int64_t t = t_;
    const double pt = prefix_[t % kRing];
    auto sum = [&](int d) { return pt - prefix_[(t - d) % kRing]; };  // LLR of bins t-d+1..t
    const int maxBack = static_cast<int>(std::min<int64_t>(t, kRing - 1));

    for (int kind = 0; kind < 3; kind++) {
        for (int n = 0; n < kNodes; n++) score(t, static_cast<Kind>(kind), n) = kNone;
    }

    // Marks: from a mark start at the parent (or idle, at the root) to a gap start at the child.
    for (int n = 2; n < kNodes; n++) {
        if (!nodeUsed_[n]) continue;
        int parent = n / 2;
        const std::vector<float>& dur = (n & 1) ? durDash_ : durDot_;
        double best = kNone;
        Back bestBack;
        int maxD = std::min(maxBack, static_cast<int>(dur.size()) - 1);
        for (int d = 1; d <= maxD; d++) {
            if (dur[d] <= kNone) continue;
            double from = score(t - d, kMarkStart, parent);
            Kind fromKind = kMarkStart;
            if (parent == 1) {
                double idle = score(t - d, kIdle, 1);
                if (idle > from) {
                    from = idle;
                    fromKind = kIdle;
                }
            }
            if (from <= kNone) continue;
            double s = from + sum(d) + dur[d];
            if (s > best) {
                best = s;
                bestBack = {static_cast<int16_t>(d), static_cast<uint8_t>(fromKind), static_cast<uint8_t>(parent), -1, false};
            }
        }
        if (best > kNone) {
            score(t, kGapStart, n) = best;
            back(t, kGapStart, n) = bestBack;
        }
    }

    // Gaps: inside a character (back to a mark start at the same node), after a character
    // (to the root), or after a word (to idle).
    double bestRoot = kNone, bestIdle = kNone;
    Back rootBack, idleBack;
    for (int n = 2; n < kNodes; n++) {
        if (!nodeUsed_[n]) continue;
        double bestHere = kNone;
        Back hereBack;
        auto scan = [&](const std::vector<float>& dur, double& best, Back& bestBack, int16_t symbol, bool space) {
            int maxD = std::min(maxBack, static_cast<int>(dur.size()) - 1);
            for (int d = 1; d <= maxD; d++) {
                if (dur[d] <= kNone) continue;
                double from = score(t - d, kGapStart, n);
                if (from <= kNone) continue;
                double s = from - sum(d) + dur[d];
                if (s > best) {
                    best = s;
                    bestBack = {static_cast<int16_t>(d), kGapStart, static_cast<uint8_t>(n), symbol, space};
                }
            }
        };
        scan(durGap1_, bestHere, hereBack, -1, false);
        if (bestHere > kNone) {
            score(t, kMarkStart, n) = bestHere;
            back(t, kMarkStart, n) = hereBack;
        }
        int symbol = nodeSymbol_[n];
        if (symbol >= 0) {
            scan(durGap3_, bestRoot, rootBack, static_cast<int16_t>(symbol), false);
            scan(durGap7_, bestIdle, idleBack, static_cast<int16_t>(symbol), true);
        }
    }
    if (bestRoot > kNone) {
        score(t, kMarkStart, 1) = bestRoot;
        back(t, kMarkStart, 1) = rootBack;
    }
    // Idle continues for any length of silence.
    double stay = score(t - 1, kIdle, 1);
    if (stay > kNone) {
        double s = stay - (pt - prefix_[(t - 1) % kRing]) + idleStep_;
        if (s > bestIdle) {
            bestIdle = s;
            idleBack = {1, kIdle, 1, -1, false};
        }
    }
    if (bestIdle > kNone) {
        score(t, kIdle, 1) = bestIdle;
        back(t, kIdle, 1) = idleBack;
    }

    // Keep the numbers small: shift every stored score by the same amount now and then.
    double top = kNone;
    for (int kind = 0; kind < 3; kind++) {
        for (int n = 0; n < kNodes; n++) top = std::max(top, score(t, static_cast<Kind>(kind), n));
    }
    if (std::fabs(top) > 1e9) {
        for (double& s : scores_) if (s > kNone) s -= top;
    }
}

void MorseViterbi::commit(int64_t upTo, std::string& out) {
    // Best state now, then back along its path, collecting the characters decided after
    // `committed_` and up to `upTo`.
    const int64_t t = t_;
    Kind bestKind = kIdle;
    int bestNode = 1;
    double best = kNone;
    for (int kind = 0; kind < 3; kind++) {
        for (int n = 0; n < kNodes; n++) {
            double s = score(t, static_cast<Kind>(kind), n);
            if (s > best) {
                best = s;
                bestKind = static_cast<Kind>(kind);
                bestNode = n;
            }
        }
    }
    if (best <= kNone) return;

    struct Event { int16_t symbol; bool space; };
    std::vector<Event> events;
    int64_t time = t;
    Kind kind = bestKind;
    int node = bestNode;
    const int64_t oldest = std::max<int64_t>(committed_, t - kHistory + 1);
    while (time > oldest) {
        const Back& b = back(time, kind, node);
        if (b.ago <= 0) break;
        if (b.symbol >= 0 && time <= upTo) events.push_back({b.symbol, b.space});
        time -= b.ago;
        kind = static_cast<Kind>(b.kind);
        node = b.node;
    }
    for (auto it = events.rbegin(); it != events.rend(); ++it) {
        out += symbols_[it->symbol];
        if (it->space) out += ' ';
    }
    committed_ = upTo;
}

void MorseViterbi::flush(std::string& out) {
    if (t_ > committed_) commit(t_, out);
}
