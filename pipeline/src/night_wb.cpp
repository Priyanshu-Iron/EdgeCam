#include "night_wb.h"

#include <algorithm>
#include <cmath>
#include <numeric>

#include "colour.h"

namespace edgecam {

NightWb nightWhiteBalance(const Image<float>& merged, Cfa cfa, double white, double black,
                          const std::array<float, 3>& neutral, const WhiteBalanceParams& params) {
    NightWb result;
    result.source = "hal";
    std::copy(neutral.begin(), neutral.end(), result.halNeutral.begin());
    result.finalNeutral = result.halNeutral;
    if (params.mode == "hal") {
        result.gains = {double(neutral[1]) / neutral[0], 1, double(neutral[1]) / neutral[2]};
        return result;
    }

    using Rgb = std::array<double, 3>;
    const int width = merged.width();
    const int blocks = (width / 16) * (merged.height() / 16);
    const double scale = 1 / (64 * (white - black));
    Rgb powers{};
    int usable = 0;
    for (int y = 0; y + 16 <= merged.height(); y += 16) {
        for (int x = 0; x + 16 <= width; x += 16) {
            // Accumulate each CFA position separately, then average the two greens.
            double sums[4]{};
            for (int dy = 0; dy < 16; ++dy) {
                const float* row = merged.data() + size_t(y + dy) * size_t(width) + x;
                double* pair = sums + 2 * (dy % 2);
                for (int dx = 0; dx < 16; dx += 2) {
                    pair[0] += row[dx];
                    pair[1] += row[dx + 1];
                }
            }
            Rgb mean{};
            for (int i = 0; i < 4; ++i) mean[size_t(cfaColour(cfa, i))] += sums[i] * scale;
            mean[1] *= 0.5;
            if (!std::all_of(mean.begin(), mean.end(), [&](double v) {
                    return v >= params.minSignal && v <= params.maxSignal;
                })) continue;
            ++usable;
            for (size_t i = 0; i < 3; ++i) powers[i] += std::pow(mean[i], params.minkowskiP);
        }
    }
    result.blockFraction = blocks ? double(usable) / blocks : 0;
    if (result.blockFraction < params.minBlockFraction || *std::min_element(powers.begin(), powers.end()) <= 0) {
        result.warnings.emplace_back("night white balance: too few usable blocks, HAL white balance used");
    } else {
        result.source = "blend";
        result.blendUsed = params.blend;
        for (double& v : powers) v = std::pow(v / usable, 1 / params.minkowskiP);
        const auto& hal = result.halNeutral;
        auto& sog = result.sogNeutral;
        for (size_t i = 0; i < 3; ++i) {
            sog[i] = powers[i] / powers[1];
            result.finalNeutral[i] = std::exp((1 - params.blend) * std::log(hal[i]) + params.blend * std::log(sog[i]));
        }
        auto dot = [](const Rgb& a, const Rgb& b) { return std::inner_product(a.begin(), a.end(), b.begin(), 0.0); };
        const double cosine = dot(hal, sog) / std::sqrt(dot(hal, hal) * dot(sog, sog));
        result.angleDeg = std::acos(std::clamp(cosine, -1.0, 1.0)) * 180 / std::acos(-1.0);
    }
    for (size_t i = 0; i < 3; ++i)
        result.gains[i] = std::pow(result.finalNeutral[1] / result.finalNeutral[i], 1 - params.retainCast);
    return result;
}

}  // namespace edgecam
