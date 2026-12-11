#pragma once

// Burst folder, DNG and image I/O (M2 spec section 5). No function here throws.

#include <string>

#include "edgecam/pipeline.h"

namespace edgecam {

/** Reads burst.json and the DNGs of the first maxFrames complete frames with files (in timestamp order) into out.
 *  No other frame's DNG is opened. Errors are kInvalidInput and name the offending file. out is only written on success. */
Status loadBurstFolder(const std::string& folder, int maxFrames, BurstInput* out);

/** 8-bit RGB PNG of the finished image. kInvalidInput (naming the path) if the image is malformed or the file cannot be
 *  written. */
Status writePng(const std::string& path, const FinishedOutput& image);
/** Baseline JPEG of the finished image, quality 1 to 100. Errors as writePng. */
Status writeJpeg(const std::string& path, const FinishedOutput& image, int quality);

}  // namespace edgecam
