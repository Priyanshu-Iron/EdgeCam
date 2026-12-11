#include <gtest/gtest.h>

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
