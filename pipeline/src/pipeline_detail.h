// Internals of runPipeline exposed for tests.
#pragma once

#include "edgecam/pipeline.h"

namespace edgecam::detail {

/** Keeps the first count frames of burst (metadata and pixels) and frees the rest at once: the used frames are moved into
 *  an exactly-sized buffer (pixels.capacity() == pixels.size() afterwards), copying them only when that is needed. */
void keepFirstFrames(BurstInput& burst, int count);

}  // namespace edgecam::detail
