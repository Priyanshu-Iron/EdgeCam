#include <gtest/gtest.h>

#include <algorithm>
#include <atomic>
#include <thread>
#include <utility>
#include <vector>

#include "edgecam/pipeline.h"
#include "memory.h"

using namespace edgecam;

TEST(Memory, ReserveAndPeak) {
    MemoryBudget b(100);
    EXPECT_TRUE(b.reserve(60));
    EXPECT_FALSE(b.reserve(50));
    EXPECT_EQ(b.current(), 60u);
    b.release(60);
    EXPECT_TRUE(b.reserve(90));
    EXPECT_EQ(b.peak(), 90u);
    EXPECT_EQ(b.limit(), 100u);
}

TEST(Memory, ImageReleasesOnceOnMove) {
    MemoryBudget b(10000);
    {
        auto a = Image<float>::allocate(b, 10, 10);
        ASSERT_TRUE(a.has_value());
        EXPECT_EQ(b.current(), 400u);
        Image<float> m1 = std::move(*a);
        Image<float> m2 = std::move(m1);
        EXPECT_EQ(b.current(), 400u);
        EXPECT_EQ(m2.width(), 10);
        EXPECT_EQ(m2.channels(), 1);
    }
    EXPECT_EQ(b.current(), 0u);
    EXPECT_EQ(b.peak(), 400u);
}

TEST(Memory, ResetFreesNow) {
    MemoryBudget b(10000);
    auto a = Image<uint16_t>::allocate(b, 8, 4, 3);
    ASSERT_TRUE(a.has_value());
    EXPECT_EQ(b.current(), 8u * 4 * 3 * 2);
    a->reset();
    EXPECT_EQ(b.current(), 0u);
    a->reset();
    EXPECT_EQ(b.current(), 0u);
}

TEST(Memory, AllocateFailsOverBudget) {
    MemoryBudget b(100);
    EXPECT_FALSE(Image<float>::allocate(b, 10, 10).has_value());
    EXPECT_EQ(b.current(), 0u);
}

TEST(Memory, AdoptCountsMayExceed) {
    MemoryBudget b(100);
    {
        auto img = Image<float>::adopt(b, std::vector<float>(100, 1.f), 10, 10, 1);
        EXPECT_EQ(b.current(), 400u);
        EXPECT_EQ(img.data()[99], 1.f);
    }
    EXPECT_EQ(b.current(), 0u);
}

TEST(Memory, BufferViewDimsAndAliasing) {
    MemoryBudget b(10000);
    auto img = Image<float>::allocate(b, 5, 4, 3);
    ASSERT_TRUE(img.has_value());
    auto buf = img->buffer();
    EXPECT_EQ(buf.dimensions(), 3);
    EXPECT_EQ(buf.width(), 5);
    EXPECT_EQ(buf.height(), 4);
    EXPECT_EQ(buf.channels(), 3);
    buf(2, 3, 1) = 7.f;
    EXPECT_EQ(img->data()[(1 * 4 + 3) * 5 + 2], 7.f);
    auto gray = Image<float>::allocate(b, 5, 4);
    EXPECT_EQ(gray->buffer().dimensions(), 2);
}

TEST(Memory, ConcurrentReserveNeverExceedsLimit) {
    MemoryBudget b(1000);
    std::atomic<int> granted{0};
    std::vector<std::thread> ts;
    for (int t = 0; t < 8; ++t)
        ts.emplace_back([&] {
            for (int i = 0; i < 2000; ++i)
                if (b.reserve(10)) {
                    ++granted;
                    EXPECT_LE(b.current(), 1000u);
                    b.release(10);
                }
        });
    for (auto& t : ts) t.join();
    EXPECT_GT(granted.load(), 0);
    EXPECT_EQ(b.current(), 0u);
    EXPECT_LE(b.peak(), 1000u);
    // Without releases exactly limit/10 reservations succeed.
    std::atomic<int> ok{0};
    ts.clear();
    for (int t = 0; t < 8; ++t)
        ts.emplace_back([&] {
            for (int i = 0; i < 100; ++i)
                if (b.reserve(10)) ++ok;
        });
    for (auto& t : ts) t.join();
    EXPECT_EQ(ok.load(), 100);
    EXPECT_EQ(b.current(), 1000u);
}

TEST(Memory, EstimateMatchesSpec) {
    ModeParams p;
    p.gainMap.enabled = false;   // M2's figures (M3 adds the gain map to stage B: Memory.StageBWithGainMap)
    const double MB = 1e6;
    EXPECT_NEAR(double(estimatePeakBytes(4096, 3072, 15, p)), 582664960.0, MB);
    EXPECT_EQ(estimatePeakBytes(4096, 3072, 15, p), estimateStageBBytes(4096, 3072, p));
    EXPECT_NEAR(double(estimatePeakBytes(4096, 3072, 30, p)), 833.1 * MB, MB);
    EXPECT_EQ(estimatePeakBytes(4096, 3072, 30, p), estimateStageABytes(4096, 3072, 30));
    EXPECT_LE(estimatePeakBytes(4096, 3072, 47, p), p.memoryBudgetBytes);
    EXPECT_GT(estimatePeakBytes(4096, 3072, 48, p), p.memoryBudgetBytes);
    ModeParams q = p;
    q.produceLinear = false;
    EXPECT_EQ(estimatePeakBytes(4096, 3072, 15, p) - estimatePeakBytes(4096, 3072, 15, q), 25165824u);
    EXPECT_EQ(maxFramesWithinBudget(4096, 3072, p), 47);
    ModeParams tiny;
    tiny.memoryBudgetBytes = 1000;
    EXPECT_EQ(maxFramesWithinBudget(4096, 3072, tiny), 0);
}

// M3 spec 6.4: stages A, B and C with a long frame. Stage C counts what runPipeline holds during bracketMerge:
// merged 4P, long frame 2P and one offset field F = 257 x 193 x 8 throughout; during an alignment pass the reference
// pyramid R plus the larger of (normalised long 2P + the long pyramid while it is built, R + its /2 intermediate H) and
// (long pyramid R + alignment temporaries T); during fusion (both pyramids released) the fused image 4P and the per-row
// weight statistics S = 3 x (H / 2) x 4. At 4096x3072 fusion is the peak: 10P + F + S = 126,244,360.
TEST(Memory, StagesMainCamera) {
    ModeParams p;
    p.gainMap.enabled = false;
    const size_t P = size_t(4096) * 3072;
    const PeakStages s = estimatePeakStages(4096, 3072, 8, 1, p);
    EXPECT_EQ(s.c, 126'244'360u);
    EXPECT_EQ(s.c, 10 * P + size_t(257) * 193 * 8 + size_t(3) * 1536 * 4);
    EXPECT_EQ(s.a, estimatePeakStages(4096, 3072, 9, 0, p).a);
    EXPECT_NEAR(double(s.a), 296332872.0, 1e6);
    EXPECT_EQ(s.b, estimateStageBBytes(4096, 3072, p));
    EXPECT_EQ(estimatePeakBytes(4096, 3072, 8, 1, p), std::max({s.a, s.b, s.c}));
    EXPECT_EQ(estimatePeakStages(4096, 3072, 8, 0, p).c, 0u);
    ModeParams off = p;
    off.bracket.enabled = false;
    EXPECT_EQ(estimatePeakStages(4096, 3072, 8, 1, off).c, 0u);
    // M2's estimate is the overload without a long frame.
    for (int n : {1, 8, 15, 30}) EXPECT_EQ(estimatePeakBytes(4096, 3072, n, p), estimatePeakBytes(4096, 3072, n, 0, p)) << n;
    // The align pass, for the record: 6P + R + F + 2P + R + H.
    const size_t R = 2 * (P / 4 + P / 16 + P / 256 + P / 4096), H = P / 32;
    EXPECT_EQ(pyramidBytes(4096, 3072), R);
    EXPECT_LT(6 * P + R + size_t(257) * 193 * 8 + 2 * P + R + H, s.c);
}

// M3 spec 6.4: stage B grows by the gain map, ceil(cropW / d) x ceil(cropH / d) bytes with the estimate's crop
// (W - 16) x (H - 16): 1020 x 764 = 779,280 at 4096x3072. Stages A and C do not change.
TEST(Memory, StageBWithGainMap) {
    ModeParams on;
    ModeParams off = on;
    off.gainMap.enabled = false;
    const PeakStages a = estimatePeakStages(4096, 3072, 15, 0, on), b = estimatePeakStages(4096, 3072, 15, 0, off);
    EXPECT_EQ(a.b, b.b + 779'280u);
    EXPECT_EQ(a.b, 583'444'240u);
    EXPECT_EQ(b.b, 582'664'960u);
    EXPECT_EQ(a.a, b.a);
    EXPECT_EQ(estimatePeakStages(4096, 3072, 8, 1, on).c, estimatePeakStages(4096, 3072, 8, 1, off).c);
    // A coarser downscale: ceil(4080 / 3) x ceil(3056 / 3) = 1360 x 1019.
    ModeParams three = on;
    three.gainMap.downscale = 3;
    EXPECT_EQ(estimatePeakStages(4096, 3072, 15, 0, three).b, b.b + size_t(1360) * 1019);
    // Small images round the crop up per axis: 512x384 -> 496x368 -> 124 x 92.
    EXPECT_EQ(estimateStageBBytes(512, 384, on), estimateStageBBytes(512, 384, off) + size_t(124) * 92);
}

TEST(Memory, AlignTransientBytes) {
    // 96 bytes per tile over the four levels (49,601 + 12,288 + 768 + 48 tiles) plus 8 per L0 tile.
    EXPECT_EQ(alignTransientBytes(2048, 1536), size_t(96) * 62'705 + size_t(8) * 49'601);
}

// M4 spec 6.8: stage R (sharpness) holds the frames 2NP, grey P and band P bytes when blur rescue or the sharpestAll
// reference rule runs; 0 otherwise. The peak is the maximum of the four stages.
TEST(Memory, StageR) {
    ModeParams on;
    on.blurRescue.enabled = true;
    const PeakStages s = estimatePeakStages(4096, 3072, 15, 0, on);
    EXPECT_EQ(s.r, 402'653'184u);
    EXPECT_EQ(estimatePeakBytes(4096, 3072, 15, 0, on), std::max({s.a, s.b, s.c, s.r}));
    const ModeParams d;
    EXPECT_EQ(estimatePeakStages(4096, 3072, 15, 0, d).r, 0u);
    ModeParams sharpest;
    sharpest.referenceRule = ReferenceRule::kSharpestAll;
    EXPECT_EQ(estimatePeakStages(4096, 3072, 15, 0, sharpest).r, 402'653'184u);
    // Other sizes: 2 N P + 2 P.
    ModeParams big = on;
    big.produceLinear = false;
    big.gainMap.enabled = false;
    const PeakStages t = estimatePeakStages(64, 48, 1000, 0, big);
    EXPECT_EQ(t.r, size_t(2) * 1000 * 64 * 48 + 2 * 64 * 48);
    EXPECT_EQ(estimatePeakBytes(64, 48, 1000, 0, big), std::max({t.a, t.b, t.c, t.r}));
}
