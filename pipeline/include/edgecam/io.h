#pragma once

// Burst folder, DNG and image I/O (M2 spec section 5). No function here throws.

#include <string>

#include "edgecam/pipeline.h"

namespace edgecam {

/** Reads burst.json and the DNGs of the first maxFrames complete frames with files (in timestamp order) into out.
 *  No other frame's DNG is opened; the first DNG's header is checked before the frame buffer is allocated.
 *  out->framesAvailable is the number of usable frames (complete, not dropped, with a file) in the burst, which may be
 *  more than the frames loaded. Errors are kInvalidInput and name the offending file. out is only written on success. */
Status loadBurstFolder(const std::string& folder, int maxFrames, BurstInput* out);

/** The merged Bayer image as a 16-bit uncompressed CFA DNG (spec 6.7): linear.pixels as stored (DN above black scaled to
 *  0..65535), BlackLevel 0, WhiteLevel 65535, CFA, colour tags, crop and make/model from burstMetadata, AsShotNeutral,
 *  ExposureTime and ISO from reference. When linear.appliedShading is set, OpcodeList2 carries one GainMap per CFA position
 *  (Top/Left the position's row and column, pitch 2, the calibration grid with MapOrigin 0 and MapSpacing 1 / (grid - 1)).
 *  kInvalidInput for a malformed LinearOutput; kInternal when the file cannot be created or written (spec 9: exit 1). */
Status writeLinearDng(const std::string& path, const BurstInput& burstMetadata, const FrameMetadata& reference,
                      const LinearOutput& linear);

/** 8-bit RGB PNG of the finished image. Errors name the path: kInvalidInput if the image is malformed, kInternal if the file
 *  cannot be written. */
Status writePng(const std::string& path, const FinishedOutput& image);
/** Baseline JPEG of the finished image, quality 1 to 100. Errors as writePng. */
Status writeJpeg(const std::string& path, const FinishedOutput& image, int quality);

}  // namespace edgecam
