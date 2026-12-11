// PNG and JPEG output of the finished image (spec 6.7) through stb_image_write. No function here throws.
//
// stb_image_write keeps a few file-scope settings (PNG compression level, forced PNG filter, TGA RLE, vertical flip);
// with STB_IMAGE_WRITE_STATIC they are private to this file, and this file never changes them, so they act as constants.
#include <cstdint>
#include <string>

#include "edgecam/io.h"

#if defined(__clang__) || defined(__GNUC__)
#pragma GCC diagnostic push
#pragma GCC diagnostic ignored "-Wmissing-field-initializers"
#pragma GCC diagnostic ignored "-Wunused-function"
#endif
#define STB_IMAGE_WRITE_STATIC
#define STB_IMAGE_WRITE_IMPLEMENTATION
#include <stb_image_write.h>
#if defined(__clang__) || defined(__GNUC__)
#pragma GCC diagnostic pop
#endif

namespace edgecam {

namespace {

Status invalid(const std::string& path, const std::string& message) {
    return {StatusCode::kInvalidInput, path + ": " + message};
}

Status writeFailed(const std::string& path, const std::string& message) {
    return {StatusCode::kInternal, path + ": " + message};
}

Status checkImage(const std::string& path, const FinishedOutput& image) {
    if (image.width <= 0 || image.height <= 0)
        return invalid(path, "image size " + std::to_string(image.width) + "x" + std::to_string(image.height) + " is empty");
    // stb takes int sizes and an int row stride.
    if (image.width > (1 << 24) / 3 || image.height > (1 << 24))
        return invalid(path, "image size " + std::to_string(image.width) + "x" + std::to_string(image.height) + " is too large");
    if (image.rgb.size() != size_t(image.width) * size_t(image.height) * 3)
        return invalid(path, "image has " + std::to_string(image.rgb.size()) + " bytes, expected width x height x 3 = " +
                                 std::to_string(size_t(image.width) * size_t(image.height) * 3));
    return {};
}

}  // namespace

Status writePng(const std::string& path, const FinishedOutput& image) {
    if (Status s = checkImage(path, image); !s.ok()) return s;
    if (stbi_write_png(path.c_str(), image.width, image.height, 3, image.rgb.data(), image.width * 3) == 0)
        return writeFailed(path, "cannot write the PNG file");
    return {};
}

Status writeJpeg(const std::string& path, const FinishedOutput& image, int quality) {
    if (quality < 1 || quality > 100) return invalid(path, "JPEG quality " + std::to_string(quality) + " is not in 1..100");
    if (Status s = checkImage(path, image); !s.ok()) return s;
    if (stbi_write_jpg(path.c_str(), image.width, image.height, 3, image.rgb.data(), quality) == 0)
        return writeFailed(path, "cannot write the JPEG file");
    return {};
}

}  // namespace edgecam
