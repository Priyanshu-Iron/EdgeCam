#pragma once

// Minimal TIFF/DNG reader and writer (M2 spec section 5). The reader accepts uncompressed 16-bit
// CFA images in strips or tiles, either byte order; every offset and count is bounds-checked
// against the file size. The writer emits a little-endian single-IFD DNG.

#include <array>
#include <cstdint>
#include <optional>
#include <string>
#include <vector>

#include "edgecam/pipeline.h"

namespace edgecam::tiff {

struct DngHeader {
    int width = 0, height = 0, bitsPerSample = 0;
    std::array<uint8_t, 4> cfaPattern{};          // CFAPattern bytes, 0 = R, 1 = G, 2 = B, CFA position order
    bool hasAsShotNeutral = false;                // false when the file has no AsShotNeutral tag (asShotNeutral is then zeros)
    std::array<float, 3> asShotNeutral{};         // finite and positive when hasAsShotNeutral
    std::vector<double> blackLevel;               // as stored (repeat 2x2 gives 4)
    int whiteLevel = 0;
    DngColorInfo color;
    std::optional<double> fNumber;                // FNumber (33437, RATIONAL), finite and positive; empty when absent or unusable (M4)
};

Status readDngHeader(const std::string& path, DngHeader* out);

/** Reads the CFA image (IFD0 or the SubIFD with photometric 32803) into dest (width * height samples, row-major).
 *  Supports uncompressed 16-bit strips or tiles, either byte order. Reads straight into dest, no full-file buffer. */
Status readDngPixels(const std::string& path, const DngHeader& header, uint16_t* dest);

std::optional<Cfa> cfaFromPattern(const std::array<uint8_t, 4>& pattern);

struct GainMapPlane { int top = 0, left = 0; int pointsV = 0, pointsH = 0; std::vector<float> gains; };   // one per CFA position

struct DngWriteSpec {
    int width = 0, height = 0; Cfa cfa = Cfa::kRGGB;
    const uint16_t* pixels = nullptr;
    // Pixels are the DN stored in the file. blackLevel (CFA position order, default 0) is written as BlackLevel with
    // BlackLevelRepeatDim 2x2 and whiteLevel as WhiteLevel, both in the same DN scale as the pixels. A GainMap in
    // OpcodeList2 applies after black subtraction, per the DNG spec, so merged output (black 0) uses blackLevel 0.
    std::array<double, 4> blackLevel{};
    int whiteLevel = 65535;
    std::array<float, 3> asShotNeutral{}; DngColorInfo color;
    double exposureSeconds = 0; int iso = 0; std::string software;
    std::optional<double> fNumber;                // written as FNumber (33437, RATIONAL) when set (M4)
    std::vector<GainMapPlane> gainMaps;           // empty = no OpcodeList2
};

/** Little-endian, one IFD, one strip per 64 rows, written to path + ".tmp" and renamed. kInvalidInput for a malformed
 *  spec, kInternal when the file cannot be created, written or renamed. */
Status writeDng(const std::string& path, const DngWriteSpec& spec);

std::vector<uint8_t> encodeGainMapOpcodes(const std::vector<GainMapPlane>& planes, int width, int height);   // big-endian per the DNG spec

}  // namespace edgecam::tiff
