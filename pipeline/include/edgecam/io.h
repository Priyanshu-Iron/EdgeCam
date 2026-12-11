#pragma once

// Burst folder, DNG and image I/O (M2 spec section 5). No function here throws.

#include <string>

#include "edgecam/pipeline.h"

namespace edgecam {

/** Reads burst.json and the DNGs of the usable frames (complete, not dropped, with a file) into out, in timestamp order:
 *  the first maxFrames base frames and every long frame (per-frame "bracketRole": "base" | "long", absent means base;
 *  maxFrames counts base frames only). No other frame's DNG is opened; the first DNG's header is checked before the
 *  frame buffer is allocated. out->framesAvailable is the number of usable base frames in the burst, which may be more
 *  than the base frames loaded. Each frame's fNumber is its DNG's FNumber (33437), else burst.json "lensAperture" (M4),
 *  else empty; an unusable FNumber (0/0, 0/1, not one finite positive number) counts as absent. Errors are kInvalidInput and name the offending file. out is only written on success. */
Status loadBurstFolder(const std::string& folder, int maxFrames, BurstInput* out);

/** Parses a burst.json document (M0 schema 1 plus the optional per-frame "bracketRole": "base" | "long") into out,
 *  without pixels: cameraId, model, buildFingerprint, size, CFA, every frame's metadata (manifestIndex = its position in
 *  "frames", role, fNumber from the optional "lensAperture", a number; null or <= 0 is absent, a non-number refused), framesAvailable (the base
 *  frames) and color as given. Every frame must be complete ("memory frames
 *  must be complete (frame i)"), not dropped, and in strictly ascending timestamp order ("frames not in timestamp
 *  order"). File names are not read. Errors are kInvalidInput; out is only written on success. */
Status burstInputFromManifest(const std::string& burstJson, const DngColorInfo& color, BurstInput* out);

/** DngColorInfo from the JSON of dngColorInfoToJson. Every key is required: colorMatrix1, colorMatrix2, forwardMatrix1,
 *  forwardMatrix2 (arrays of 9 numbers or null), calibrationIlluminant1, calibrationIlluminant2 (integers),
 *  defaultCropOrigin ([x, y]), defaultCropSize ([w, h]), make, model, uniqueCameraModel (strings). kInvalidInput naming
 *  the key; out is only written on success. */
Status dngColorInfoFromJson(const std::string& json, DngColorInfo* out);
/** The JSON object read by dngColorInfoFromJson; doubles are written so that they read back exactly. Empty only if
 *  memory runs out. */
std::string dngColorInfoToJson(const DngColorInfo& color);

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
