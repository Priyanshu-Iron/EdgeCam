// Internals of runPipeline exposed for tests.
#pragma once

#include <cstdint>
#include <vector>

#include "edgecam/pipeline.h"

namespace edgecam::detail {

/** Keeps the first count frames of burst (metadata and pixels) and frees the rest at once: the used frames are moved into
 *  an exactly-sized buffer (pixels.capacity() == pixels.size() afterwards), copying them only when that is needed. */
void keepFirstFrames(BurstInput& burst, int count);

/** The long frame of a bracket, in a buffer of its own (M3). */
struct LongFrame {
    FrameMetadata meta;
    std::vector<uint16_t> pixels;   // width * height
};

/** Keeps the frames at positions (ascending, each a valid frame) in that order and frees the rest at once, as
 *  keepFirstFrames (exactly-sized buffer, copied only when needed). When longPosition >= 0, that frame is first taken
 *  into *longOut (metadata moved; pixels copied into an exactly-sized buffer, the only way out of the shared buffer, which
 *  is freed before this returns, so the frame exists once afterwards). Positions must be valid for burst.frames and burst.pixels. */
void selectFrames(BurstInput& burst, const std::vector<int>& positions, int longPosition, LongFrame* longOut);

}  // namespace edgecam::detail
