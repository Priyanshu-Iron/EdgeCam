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
    std::array<float, 3> asShotNeutral{};
    std::vector<double> blackLevel;               // as stored (repeat 2x2 gives 4)
    int whiteLevel = 0;
    DngColorInfo color;
};

Status readDngHeader(const std::string& path, DngHeader* out);

/** Reads the CFA image (IFD0 or the SubIFD with photometric 32803) into dest (width * height samples, row-major).
 *  Supports uncompressed 16-bit strips or tiles, either byte order. Reads straight into dest, no full-file buffer. */
Status readDngPixels(const std::string& path, const DngHeader& header, uint16_t* dest);

std::optional<Cfa> cfaFromPattern(const std::array<uint8_t, 4>& pattern);

struct GainMapPlane { int top = 0, left = 0; int pointsV = 0, pointsH = 0; std::vector<float> gains; };   // one per CFA position

struct DngWriteSpec {
    int width = 0, height = 0; Cfa cfa = Cfa::kRGGB;
    const uint16_t* pixels = nullptr; int whiteLevel = 65535;
    std::array<float, 3> asShotNeutral{}; DngColorInfo color;
    double exposureSeconds = 0; int iso = 0; std::string software;
    std::vector<GainMapPlane> gainMaps;           // empty = no OpcodeList2
};

Status writeDng(const std::string& path, const DngWriteSpec& spec);   // little-endian, one IFD, one strip per 64 rows

std::vector<uint8_t> encodeGainMapOpcodes(const std::vector<GainMapPlane>& planes, int width, int height);   // big-endian per the DNG spec

}  // namespace edgecam::tiff
