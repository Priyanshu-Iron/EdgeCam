#include "tiff.h"

#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <limits>
#include <map>
#include <memory>

namespace edgecam::tiff {
namespace {

constexpr uint16_t kTagNewSubfileType = 254, kTagWidth = 256, kTagHeight = 257, kTagBits = 258, kTagCompression = 259,
                   kTagPhotometric = 262, kTagMake = 271, kTagModel = 272, kTagStripOffsets = 273,
                   kTagOrientation = 274, kTagSamples = 277, kTagRowsPerStrip = 278, kTagStripCounts = 279,
                   kTagPlanar = 284, kTagSoftware = 305, kTagTileWidth = 322, kTagTileLength = 323,
                   kTagTileOffsets = 324, kTagTileCounts = 325, kTagSubIfds = 330, kTagSampleFormat = 339,
                   kTagPredictor = 317, kTagCfaRepeat = 33421, kTagCfaPattern = 33422, kTagExposureTime = 33434,
                   kTagFNumber = 33437,
                   kTagIso = 34855, kTagDngVersion = 50706, kTagDngBackward = 50707, kTagUniqueModel = 50708,
                   kTagCfaPlaneColor = 50710, kTagCfaLayout = 50711, kTagBlackRepeat = 50713, kTagBlackLevel = 50714,
                   kTagWhiteLevel = 50717, kTagCropOrigin = 50719, kTagCropSize = 50720, kTagColorMatrix1 = 50721,
                   kTagColorMatrix2 = 50722, kTagAsShotNeutral = 50728, kTagIlluminant1 = 50778,
                   kTagIlluminant2 = 50779, kTagForwardMatrix1 = 50964, kTagForwardMatrix2 = 50965,
                   kTagOpcodeList2 = 51009;
constexpr int kPhotometricCfa = 32803;
constexpr uint64_t kMaxPixels = uint64_t(1) << 28;
constexpr int kMaxDim = 1 << 16;
constexpr uint32_t kMaxArray = uint32_t(1) << 24;

Status fail(const std::string& msg) { return Status{StatusCode::kInvalidInput, msg}; }
Status internalFail(const std::string& msg) { return Status{StatusCode::kInternal, msg}; }

uint32_t typeSize(uint16_t type) {
    switch (type) {
        case 1: case 2: case 6: case 7: return 1;
        case 3: case 8: return 2;
        case 4: case 9: case 11: return 4;
        case 5: case 10: case 12: return 8;
        default: return 0;
    }
}

struct FileCloser { void operator()(FILE* f) const { if (f) std::fclose(f); } };

struct Entry { uint16_t type = 0; uint32_t count = 0; uint64_t dataOff = 0; };
using Ifd = std::map<uint16_t, Entry>;

class Tiff {
  public:
    Status open(const std::string& path) {
        f_.reset(std::fopen(path.c_str(), "rb"));
        if (!f_) return fail("cannot open " + path);
        if (fseeko(f_.get(), 0, SEEK_END) != 0) return fail("cannot size " + path);
        const off_t sz = ftello(f_.get());
        if (sz < 8) return fail("file too short to be a TIFF: " + path);
        size_ = uint64_t(sz);
        uint8_t h[8];
        if (!read(0, h, 8)) return fail("cannot read TIFF header");
        if (h[0] == 'I' && h[1] == 'I') be_ = false;
        else if (h[0] == 'M' && h[1] == 'M') be_ = true;
        else return fail("not a TIFF file (bad byte-order mark)");
        if (u16(h + 2) != 42) return fail("not a classic TIFF (magic != 42)");
        firstIfd_ = u32(h + 4);
        return {};
    }

    bool be() const { return be_; }
    uint64_t firstIfd() const { return firstIfd_; }

    bool read(uint64_t off, void* dst, uint64_t n) const {
        if (n > size_ || off > size_ - n) return false;
        if (n == 0) return true;
        if (fseeko(f_.get(), off_t(off), SEEK_SET) != 0) return false;
        return std::fread(dst, 1, size_t(n), f_.get()) == size_t(n);
    }

    uint16_t u16(const uint8_t* p) const { return be_ ? uint16_t((p[0] << 8) | p[1]) : uint16_t(p[0] | (p[1] << 8)); }
    uint32_t u32(const uint8_t* p) const {
        return be_ ? (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3]
                   : (uint32_t(p[3]) << 24) | (uint32_t(p[2]) << 16) | (uint32_t(p[1]) << 8) | p[0];
    }

    Status parseIfd(uint64_t off, Ifd* out) const {
        out->clear();
        uint8_t nb[2];
        if (!read(off, nb, 2)) return fail("IFD offset outside the file");
        const uint32_t n = u16(nb);
        if (n == 0) return fail("empty IFD");
        std::vector<uint8_t> raw(size_t(n) * 12);
        if (!read(off + 2, raw.data(), raw.size())) return fail("IFD entries run past the end of the file");
        for (uint32_t i = 0; i < n; ++i) {
            const uint8_t* e = raw.data() + size_t(i) * 12;
            const uint16_t tag = u16(e), type = u16(e + 2);
            const uint32_t count = u32(e + 4);
            const uint32_t ts = typeSize(type);
            if (ts == 0) continue;   // unknown type: ignore the entry
            const uint64_t total = uint64_t(count) * ts;
            Entry en{type, count, 0};
            if (total <= 4) en.dataOff = off + 2 + uint64_t(i) * 12 + 8;
            else en.dataOff = u32(e + 8);
            if (en.dataOff > size_ || total > size_ - en.dataOff) return fail("tag " + std::to_string(tag) + " value lies outside the file");
            (*out)[tag] = en;
        }
        return {};
    }

    /** Numeric values as doubles (any numeric type); at most maxCount of them. */
    bool numbers(const Entry& e, uint32_t maxCount, std::vector<double>* out) const {
        if (e.type == 2 || e.type == 7 || e.count > maxCount) return false;
        const uint32_t ts = typeSize(e.type);
        std::vector<uint8_t> raw(size_t(e.count) * ts);
        if (!read(e.dataOff, raw.data(), raw.size())) return false;
        out->resize(e.count);
        for (uint32_t i = 0; i < e.count; ++i) {
            const uint8_t* p = raw.data() + size_t(i) * ts;
            double v = 0;
            switch (e.type) {
                case 1: v = p[0]; break;
                case 6: v = int8_t(p[0]); break;
                case 3: v = u16(p); break;
                case 8: v = int16_t(u16(p)); break;
                case 4: v = u32(p); break;
                case 9: v = int32_t(u32(p)); break;
                case 11: { const uint32_t b = u32(p); float f; std::memcpy(&f, &b, 4); v = f; break; }
                case 12: {
                    uint64_t b = be_ ? (uint64_t(u32(p)) << 32) | u32(p + 4) : (uint64_t(u32(p + 4)) << 32) | u32(p);
                    std::memcpy(&v, &b, 8);
                    break;
                }
                case 5: { const uint32_t d = u32(p + 4); if (d == 0) return false; v = double(u32(p)) / d; break; }
                case 10: { const int32_t d = int32_t(u32(p + 4)); if (d == 0) return false; v = double(int32_t(u32(p))) / d; break; }
                default: return false;
            }
            (*out)[i] = v;
        }
        return true;
    }

    /** Unsigned integers (BYTE, SHORT, LONG only), exact. */
    bool uints(const Entry& e, uint32_t maxCount, std::vector<uint64_t>* out) const {
        if (e.count > maxCount || (e.type != 1 && e.type != 3 && e.type != 4)) return false;
        const uint32_t ts = typeSize(e.type);
        std::vector<uint8_t> raw(size_t(e.count) * ts);
        if (!read(e.dataOff, raw.data(), raw.size())) return false;
        out->resize(e.count);
        for (uint32_t i = 0; i < e.count; ++i) {
            const uint8_t* p = raw.data() + size_t(i) * ts;
            (*out)[i] = e.type == 1 ? p[0] : e.type == 3 ? u16(p) : u32(p);
        }
        return true;
    }

    bool text(const Entry& e, std::string* out) const {
        if (e.type != 2 || e.count > 4096) return false;
        out->assign(e.count, '\0');
        if (!read(e.dataOff, out->data(), e.count)) return false;
        const size_t z = out->find('\0');
        if (z != std::string::npos) out->resize(z);
        return true;
    }

  private:
    std::unique_ptr<FILE, FileCloser> f_;
    uint64_t size_ = 0, firstIfd_ = 0;
    bool be_ = false;
};

const Entry* find(const Ifd& ifd, uint16_t tag) {
    const auto it = ifd.find(tag);
    return it == ifd.end() ? nullptr : &it->second;
}

/** Looks the tag up in the CFA IFD first, then in IFD0. */
struct Ifds {
    Ifd ifd0, cfa;
    const Entry* get(uint16_t tag) const {
        if (const Entry* e = find(cfa, tag)) return e;
        return find(ifd0, tag);
    }
};

std::string tagName(uint16_t tag) {
    switch (tag) {
        case kTagWidth: return "ImageWidth (256)";
        case kTagHeight: return "ImageLength (257)";
        case kTagBits: return "BitsPerSample (258)";
        case kTagCompression: return "Compression (259)";
        case kTagPhotometric: return "PhotometricInterpretation (262)";
        case kTagSamples: return "SamplesPerPixel (277)";
        case kTagStripOffsets: return "StripOffsets (273)";
        case kTagStripCounts: return "StripByteCounts (279)";
        case kTagTileOffsets: return "TileOffsets (324)";
        case kTagTileCounts: return "TileByteCounts (325)";
        case kTagTileWidth: return "TileWidth (322)";
        case kTagTileLength: return "TileLength (323)";
        case kTagRowsPerStrip: return "RowsPerStrip (278)";
        case kTagCfaPattern: return "CFAPattern (33422)";
        case kTagCfaRepeat: return "CFARepeatPatternDim (33421)";
        case kTagPlanar: return "PlanarConfiguration (284)";
        case kTagSampleFormat: return "SampleFormat (339)";
        case kTagPredictor: return "Predictor (317)";
        default: return "tag " + std::to_string(tag);
    }
}

bool uintTag(const Tiff& t, const Ifd& ifd, uint16_t tag, uint64_t* v) {
    const Entry* e = find(ifd, tag);
    std::vector<uint64_t> a;
    if (e == nullptr || e->count < 1 || !t.uints(*e, 16, &a)) return false;
    *v = a[0];
    return true;
}

Status openAndFindCfa(const std::string& path, Tiff* t, Ifds* ifds) {
    Status st = t->open(path);
    if (!st.ok()) return st;
    st = t->parseIfd(t->firstIfd(), &ifds->ifd0);
    if (!st.ok()) return st;
    uint64_t photo = 0;
    if (uintTag(*t, ifds->ifd0, kTagPhotometric, &photo) && photo == kPhotometricCfa) {
        ifds->cfa = ifds->ifd0;
        return {};
    }
    if (const Entry* sub = find(ifds->ifd0, kTagSubIfds)) {
        std::vector<uint64_t> offs;
        if (t->uints(*sub, 16, &offs)) {
            for (uint64_t o : offs) {
                Ifd cand;
                if (!t->parseIfd(o, &cand).ok()) continue;
                if (uintTag(*t, cand, kTagPhotometric, &photo) && photo == kPhotometricCfa) {
                    ifds->cfa = std::move(cand);
                    return {};
                }
            }
        }
    }
    return fail(tagName(kTagPhotometric) + ": no IFD or SubIFD with photometric 32803 (CFA)");
}

/** Geometry and layout validated from the CFA IFD. */
struct Layout {
    int width = 0, height = 0;
    bool tiled = false;
    uint32_t tileW = 0, tileH = 0, rowsPerStrip = 0;
    std::vector<uint64_t> offsets, counts;
};

Status validateLayout(const Tiff& t, const Ifd& cfa, Layout* lay, int* bits) {
    uint64_t v = 0;
    if (!uintTag(t, cfa, kTagWidth, &v) || v == 0 || v > kMaxDim) return fail(tagName(kTagWidth) + " missing or out of range");
    lay->width = int(v);
    if (!uintTag(t, cfa, kTagHeight, &v) || v == 0 || v > kMaxDim) return fail(tagName(kTagHeight) + " missing or out of range");
    lay->height = int(v);
    if (uint64_t(lay->width) * uint64_t(lay->height) > kMaxPixels) return fail("image too large");
    if (!uintTag(t, cfa, kTagBits, &v)) return fail(tagName(kTagBits) + " missing");
    *bits = int(v);
    if (v != 16) return fail(tagName(kTagBits) + " is " + std::to_string(v) + ", only 16 is supported");
    if (uintTag(t, cfa, kTagCompression, &v) ? v != 1 : true)
        return fail(tagName(kTagCompression) + " is " + (uintTag(t, cfa, kTagCompression, &v) ? std::to_string(v) : "missing") + ", only 1 (uncompressed) is supported");
    if (uintTag(t, cfa, kTagSamples, &v) && v != 1) return fail(tagName(kTagSamples) + " must be 1");
    if (uintTag(t, cfa, kTagPlanar, &v) && v != 1) return fail(tagName(kTagPlanar) + " must be 1");
    if (uintTag(t, cfa, kTagSampleFormat, &v) && v != 1) return fail(tagName(kTagSampleFormat) + " must be 1 (unsigned)");
    if (uintTag(t, cfa, kTagPredictor, &v) && v != 1) return fail(tagName(kTagPredictor) + " must be 1 (none)");

    const Entry* to = find(cfa, kTagTileOffsets);
    if (to != nullptr) {
        lay->tiled = true;
        uint64_t tw = 0, th = 0;
        if (!uintTag(t, cfa, kTagTileWidth, &tw) || tw == 0 || tw > kMaxDim) return fail(tagName(kTagTileWidth) + " missing or out of range");
        if (!uintTag(t, cfa, kTagTileLength, &th) || th == 0 || th > kMaxDim) return fail(tagName(kTagTileLength) + " missing or out of range");
        lay->tileW = uint32_t(tw); lay->tileH = uint32_t(th);
        const uint64_t across = (uint64_t(lay->width) + tw - 1) / tw, down = (uint64_t(lay->height) + th - 1) / th;
        const uint64_t n = across * down;
        const Entry* tc = find(cfa, kTagTileCounts);
        if (tc == nullptr) return fail(tagName(kTagTileCounts) + " missing");
        if (n > kMaxArray || to->count < n || tc->count < n) return fail(tagName(kTagTileOffsets) + " has fewer entries than tiles");
        if (!t.uints(*to, kMaxArray, &lay->offsets) || !t.uints(*tc, kMaxArray, &lay->counts)) return fail(tagName(kTagTileOffsets) + " unreadable");
        const uint64_t tileBytes = tw * th * 2;
        for (uint64_t i = 0; i < n; ++i)
            if (lay->counts[i] < tileBytes) return fail(tagName(kTagTileCounts) + " smaller than an uncompressed tile");
    } else {
        const Entry* so = find(cfa, kTagStripOffsets);
        const Entry* sc = find(cfa, kTagStripCounts);
        if (so == nullptr) return fail(tagName(kTagStripOffsets) + " missing");
        if (sc == nullptr) return fail(tagName(kTagStripCounts) + " missing");
        uint64_t rps = uint64_t(lay->height);
        if (uintTag(t, cfa, kTagRowsPerStrip, &v)) rps = v;
        if (rps == 0) return fail(tagName(kTagRowsPerStrip) + " is zero");
        rps = std::min<uint64_t>(rps, uint64_t(lay->height));
        lay->rowsPerStrip = uint32_t(rps);
        const uint64_t n = (uint64_t(lay->height) + rps - 1) / rps;
        if (n > kMaxArray || so->count < n || sc->count < n) return fail(tagName(kTagStripOffsets) + " has fewer entries than strips");
        if (!t.uints(*so, kMaxArray, &lay->offsets) || !t.uints(*sc, kMaxArray, &lay->counts)) return fail(tagName(kTagStripOffsets) + " unreadable");
        for (uint64_t i = 0; i < n; ++i) {
            const uint64_t rows = std::min<uint64_t>(rps, uint64_t(lay->height) - i * rps);
            if (lay->counts[i] < rows * uint64_t(lay->width) * 2) return fail(tagName(kTagStripCounts) + " smaller than an uncompressed strip");
        }
    }
    return {};
}

template <size_t N>
bool matrix(const Tiff& t, const Ifds& f, uint16_t tag, std::optional<std::array<double, N>>* out) {
    const Entry* e = f.get(tag);
    if (e == nullptr) return true;
    std::vector<double> v;
    if (e->count != N || !t.numbers(*e, N, &v)) return false;
    std::array<double, N> a;
    std::copy(v.begin(), v.end(), a.begin());
    *out = a;
    return true;
}

}  // namespace

std::optional<Cfa> cfaFromPattern(const std::array<uint8_t, 4>& p) {
    using A = std::array<uint8_t, 4>;
    if (p == A{0, 1, 1, 2}) return Cfa::kRGGB;
    if (p == A{1, 0, 2, 1}) return Cfa::kGRBG;
    if (p == A{1, 2, 0, 1}) return Cfa::kGBRG;
    if (p == A{2, 1, 1, 0}) return Cfa::kBGGR;
    return std::nullopt;
}

Status readDngHeader(const std::string& path, DngHeader* out) {
    try {
        Tiff t;
        Ifds f;
        Status st = openAndFindCfa(path, &t, &f);
        if (!st.ok()) return st;
        Layout lay;
        DngHeader h;
        st = validateLayout(t, f.cfa, &lay, &h.bitsPerSample);
        if (!st.ok()) return st;
        h.width = lay.width;
        h.height = lay.height;

        const Entry* rep = f.get(kTagCfaRepeat);
        std::vector<uint64_t> dim;
        if (rep == nullptr || !t.uints(*rep, 2, &dim) || dim.size() != 2 || dim[0] != 2 || dim[1] != 2)
            return fail(tagName(kTagCfaRepeat) + " missing or not 2x2");
        const Entry* pat = f.get(kTagCfaPattern);
        std::vector<uint64_t> p;
        if (pat == nullptr || !t.uints(*pat, 4, &p) || p.size() != 4) return fail(tagName(kTagCfaPattern) + " missing or not 4 bytes");
        for (int i = 0; i < 4; ++i) {
            if (p[size_t(i)] > 2) return fail(tagName(kTagCfaPattern) + " has a colour other than R, G, B");
            h.cfaPattern[size_t(i)] = uint8_t(p[size_t(i)]);
        }

        if (const Entry* e = f.get(kTagAsShotNeutral)) {
            std::vector<double> v;
            if (e->count != 3 || !t.numbers(*e, 3, &v)) return fail("AsShotNeutral (50728) must be 3 numbers");
            for (size_t i = 0; i < 3; ++i) {
                if (!std::isfinite(v[i]) || !(v[i] > 0) || v[i] > 1e6) return fail("AsShotNeutral (50728) must be finite and positive");
                h.asShotNeutral[i] = float(v[i]);
            }
            h.hasAsShotNeutral = true;
        }
        if (const Entry* e = f.get(kTagBlackLevel)) {
            if ((e->count != 1 && e->count != 4) || !t.numbers(*e, 4, &h.blackLevel)) return fail("BlackLevel (50714) must be 1 or 4 numbers");
        }
        h.whiteLevel = 65535;
        if (const Entry* e = f.get(kTagWhiteLevel)) {
            std::vector<double> v;
            if (e->count < 1 || !t.numbers(*e, 16, &v) || v[0] < 1 || v[0] > 65535) return fail("WhiteLevel (50717) unreadable or out of range");
            h.whiteLevel = int(v[0]);
        }

        DngColorInfo& c = h.color;
        if (!matrix<9>(t, f, kTagColorMatrix1, &c.colorMatrix1)) return fail("ColorMatrix1 (50721) must be 9 numbers");
        if (!matrix<9>(t, f, kTagColorMatrix2, &c.colorMatrix2)) return fail("ColorMatrix2 (50722) must be 9 numbers");
        if (!matrix<9>(t, f, kTagForwardMatrix1, &c.forwardMatrix1)) return fail("ForwardMatrix1 (50964) must be 9 numbers");
        if (!matrix<9>(t, f, kTagForwardMatrix2, &c.forwardMatrix2)) return fail("ForwardMatrix2 (50965) must be 9 numbers");
        if (const Entry* e = f.get(kTagIlluminant1)) { std::vector<uint64_t> a; if (t.uints(*e, 1, &a) && !a.empty()) c.calibrationIlluminant1 = int(a[0]); }
        if (const Entry* e = f.get(kTagIlluminant2)) { std::vector<uint64_t> a; if (t.uints(*e, 1, &a) && !a.empty()) c.calibrationIlluminant2 = int(a[0]); }
        auto pair = [&](uint16_t tag, std::array<int, 2>* dst) {
            const Entry* e = f.get(tag);
            if (e == nullptr) return true;
            std::vector<double> d;
            if (e->count != 2 || !t.numbers(*e, 2, &d) || d[0] < 0 || d[1] < 0 || d[0] > kMaxDim || d[1] > kMaxDim) return false;
            *dst = {int(std::lround(d[0])), int(std::lround(d[1]))};
            return true;
        };
        if (!pair(kTagCropOrigin, &c.defaultCropOrigin)) return fail("DefaultCropOrigin (50719) must be 2 non-negative numbers");
        if (!pair(kTagCropSize, &c.defaultCropSize)) return fail("DefaultCropSize (50720) must be 2 non-negative numbers");
        for (int i = 0; i < 2; ++i) {
            const int dim = i == 0 ? h.width : h.height;
            if (c.defaultCropSize[size_t(i)] > 0 && int64_t(c.defaultCropOrigin[size_t(i)]) + c.defaultCropSize[size_t(i)] > dim)
                return fail("DefaultCropOrigin/DefaultCropSize (50719/50720) lie outside the image");
        }
        // An unusable FNumber (0/0, 0/1, not one finite positive number) is treated as absent, not refused: M2 and M3
        // ignored the tag, and M4 spec 6.7 handles a missing f-number (Task 4 review ruling).
        if (const Entry* e = f.get(kTagFNumber)) {
            std::vector<double> v;
            if (e->count == 1 && t.numbers(*e, 1, &v) && std::isfinite(v[0]) && v[0] > 0 && v[0] <= 1e4) h.fNumber = v[0];
        }
        if (const Entry* e = f.get(kTagMake)) t.text(*e, &c.make);
        if (const Entry* e = f.get(kTagModel)) t.text(*e, &c.model);
        if (const Entry* e = f.get(kTagUniqueModel)) t.text(*e, &c.uniqueCameraModel);
        *out = std::move(h);
        return {};
    } catch (const std::exception& ex) {
        return internalFail(std::string("readDngHeader: ") + ex.what());
    }
}

Status readDngPixels(const std::string& path, const DngHeader& header, uint16_t* dest) {
    try {
        if (dest == nullptr) return fail("null destination");
        Tiff t;
        Ifds f;
        Status st = openAndFindCfa(path, &t, &f);
        if (!st.ok()) return st;
        Layout lay;
        int bits = 0;
        st = validateLayout(t, f.cfa, &lay, &bits);
        if (!st.ok()) return st;
        if (lay.width != header.width || lay.height != header.height)
            return fail("header size " + std::to_string(header.width) + "x" + std::to_string(header.height) + " does not match the file " +
                        std::to_string(lay.width) + "x" + std::to_string(lay.height));
        const size_t w = size_t(lay.width), hgt = size_t(lay.height);

        auto swapRows = [&](uint16_t* p, size_t n) {
            if (!t.be()) {   // host is little-endian only if the memory layout says so
                const uint16_t probe = 1;
                uint8_t b0; std::memcpy(&b0, &probe, 1);
                if (b0 == 1) return;
            } else {
                const uint16_t probe = 1;
                uint8_t b0; std::memcpy(&b0, &probe, 1);
                if (b0 != 1) return;
            }
            for (size_t i = 0; i < n; ++i) p[i] = uint16_t((p[i] >> 8) | (p[i] << 8));
        };

        if (!lay.tiled) {
            for (size_t i = 0; i < lay.offsets.size(); ++i) {
                const size_t row0 = i * lay.rowsPerStrip;
                if (row0 >= hgt) break;
                const size_t rows = std::min<size_t>(lay.rowsPerStrip, hgt - row0);
                uint16_t* dst = dest + row0 * w;
                if (!t.read(lay.offsets[i], dst, uint64_t(rows) * w * 2)) return fail("strip " + std::to_string(i) + " lies outside the file (truncated?)");
                swapRows(dst, rows * w);
            }
        } else {
            const size_t across = (w + lay.tileW - 1) / lay.tileW;
            const size_t down = (hgt + lay.tileH - 1) / lay.tileH;
            for (size_t ty = 0; ty < down; ++ty)
                for (size_t tx = 0; tx < across; ++tx) {
                    const uint64_t base = lay.offsets[ty * across + tx];
                    const size_t x0 = tx * lay.tileW, y0 = ty * lay.tileH;
                    const size_t cols = std::min<size_t>(lay.tileW, w - x0), rows = std::min<size_t>(lay.tileH, hgt - y0);
                    for (size_t r = 0; r < rows; ++r) {
                        uint16_t* dst = dest + (y0 + r) * w + x0;
                        if (!t.read(base + uint64_t(r) * lay.tileW * 2, dst, uint64_t(cols) * 2))
                            return fail("tile " + std::to_string(ty * across + tx) + " lies outside the file (truncated?)");
                        swapRows(dst, cols);
                    }
                }
        }
        return {};
    } catch (const std::exception& ex) {
        return internalFail(std::string("readDngPixels: ") + ex.what());
    }
}

// ---------------------------------------------------------------------------------------------
// Writer

namespace {

void putBe32(std::vector<uint8_t>* o, uint32_t v) { for (int s = 24; s >= 0; s -= 8) o->push_back(uint8_t(v >> s)); }
void putBe64(std::vector<uint8_t>* o, uint64_t v) { putBe32(o, uint32_t(v >> 32)); putBe32(o, uint32_t(v)); }
void putBeDouble(std::vector<uint8_t>* o, double d) { uint64_t b; std::memcpy(&b, &d, 8); putBe64(o, b); }
void putBeFloat(std::vector<uint8_t>* o, float f) { uint32_t b; std::memcpy(&b, &f, 4); putBe32(o, b); }

struct Out {   // little-endian byte sink
    std::vector<uint8_t> b;
    void u8(uint8_t v) { b.push_back(v); }
    void u16(uint16_t v) { u8(uint8_t(v)); u8(uint8_t(v >> 8)); }
    void u32(uint32_t v) { u16(uint16_t(v)); u16(uint16_t(v >> 16)); }
};

struct WEntry { uint16_t tag, type; uint32_t count; std::vector<uint8_t> data; };

WEntry wShort(uint16_t tag, std::vector<uint16_t> v) {
    Out o; for (uint16_t x : v) o.u16(x);
    return {tag, 3, uint32_t(v.size()), o.b};
}
WEntry wLong(uint16_t tag, std::vector<uint32_t> v) {
    Out o; for (uint32_t x : v) o.u32(x);
    return {tag, 4, uint32_t(v.size()), o.b};
}
WEntry wByte(uint16_t tag, std::vector<uint8_t> v) { return {tag, 1, uint32_t(v.size()), v}; }
WEntry wAscii(uint16_t tag, const std::string& s) {
    std::vector<uint8_t> d(s.begin(), s.end());
    d.push_back(0);
    return {tag, 2, uint32_t(d.size()), d};
}
WEntry wRational(uint16_t tag, const std::vector<double>& v) {
    Out o;
    for (double x : v) {
        uint64_t den = 1000000000ull;
        const double ax = std::fabs(x);
        while (den > 1 && ax * double(den) > 4294967295.0) den /= 10;
        o.u32(uint32_t(std::llround(ax * double(den))));
        o.u32(uint32_t(den));
    }
    return {tag, 5, uint32_t(v.size()), o.b};
}
WEntry wSRational(uint16_t tag, const std::vector<double>& v) {
    Out o;
    for (double x : v) {
        int64_t den = 1000000000;
        while (den > 1 && std::fabs(x) * double(den) > 2147483647.0) den /= 10;
        o.u32(uint32_t(int32_t(std::llround(x * double(den)))));
        o.u32(uint32_t(den));
    }
    return {tag, 10, uint32_t(v.size()), o.b};
}

}  // namespace

std::vector<uint8_t> encodeGainMapOpcodes(const std::vector<GainMapPlane>& planes, int width, int height) {
    std::vector<uint8_t> o;
    putBe32(&o, uint32_t(planes.size()));
    for (const GainMapPlane& p : planes) {
        const uint32_t n = uint32_t(p.pointsV) * uint32_t(p.pointsH);
        putBe32(&o, 9);             // GainMap
        putBe32(&o, 0x01030000u);   // version 1.3.0.0
        putBe32(&o, 0);             // flags
        putBe32(&o, 76 + 4 * n);    // parameter size
        putBe32(&o, uint32_t(p.top));
        putBe32(&o, uint32_t(p.left));
        putBe32(&o, uint32_t(height));
        putBe32(&o, uint32_t(width));
        putBe32(&o, 0);             // Plane
        putBe32(&o, 1);             // Planes
        putBe32(&o, 2);             // RowPitch
        putBe32(&o, 2);             // ColPitch
        putBe32(&o, uint32_t(p.pointsV));
        putBe32(&o, uint32_t(p.pointsH));
        putBeDouble(&o, p.pointsV > 1 ? 1.0 / (p.pointsV - 1) : 1.0);   // MapSpacingV (normalised to the image)
        putBeDouble(&o, p.pointsH > 1 ? 1.0 / (p.pointsH - 1) : 1.0);   // MapSpacingH
        putBeDouble(&o, 0.0);       // MapOriginV
        putBeDouble(&o, 0.0);       // MapOriginH
        putBe32(&o, 1);             // MapPlanes
        for (uint32_t i = 0; i < n; ++i) putBeFloat(&o, i < p.gains.size() ? p.gains[i] : 1.0f);
    }
    return o;
}

Status writeDng(const std::string& path, const DngWriteSpec& s) {
    try {
        if (s.pixels == nullptr || s.width <= 0 || s.height <= 0 || s.width > kMaxDim || s.height > kMaxDim)
            return fail("writeDng: bad size or null pixels");
        if (s.whiteLevel < 1 || s.whiteLevel > 65535) return fail("writeDng: whiteLevel out of range");
        for (double b : s.blackLevel)
            if (!std::isfinite(b) || b < 0 || b >= s.whiteLevel) return fail("writeDng: blackLevel must be in [0, whiteLevel)");
        for (const GainMapPlane& g : s.gainMaps)
            if (g.pointsV < 1 || g.pointsH < 1 || g.gains.size() != size_t(g.pointsV) * size_t(g.pointsH))
                return fail("writeDng: gain map plane has the wrong number of gains");

        constexpr uint32_t kRowsPerStrip = 64;
        const uint32_t w = uint32_t(s.width), h = uint32_t(s.height);
        const uint32_t nStrips = (h + kRowsPerStrip - 1) / kRowsPerStrip;
        std::vector<uint8_t> pat;
        switch (s.cfa) {
            case Cfa::kRGGB: pat = {0, 1, 1, 2}; break;
            case Cfa::kGRBG: pat = {1, 0, 2, 1}; break;
            case Cfa::kGBRG: pat = {1, 2, 0, 1}; break;
            case Cfa::kBGGR: pat = {2, 1, 1, 0}; break;
        }
        const DngColorInfo& c = s.color;
        std::vector<uint32_t> counts(nStrips);
        for (uint32_t i = 0; i < nStrips; ++i) counts[i] = std::min(kRowsPerStrip, h - i * kRowsPerStrip) * w * 2;

        std::vector<WEntry> e;
        e.push_back(wLong(kTagNewSubfileType, {0}));
        e.push_back(wLong(kTagWidth, {w}));
        e.push_back(wLong(kTagHeight, {h}));
        e.push_back(wShort(kTagBits, {16}));
        e.push_back(wShort(kTagCompression, {1}));
        e.push_back(wShort(kTagPhotometric, {kPhotometricCfa}));
        if (!c.make.empty()) e.push_back(wAscii(kTagMake, c.make));
        if (!c.model.empty()) e.push_back(wAscii(kTagModel, c.model));
        e.push_back(wLong(kTagStripOffsets, std::vector<uint32_t>(nStrips, 0)));   // patched below
        e.push_back(wShort(kTagOrientation, {1}));
        e.push_back(wShort(kTagSamples, {1}));
        e.push_back(wLong(kTagRowsPerStrip, {kRowsPerStrip}));
        e.push_back(wLong(kTagStripCounts, counts));
        e.push_back(wShort(kTagPlanar, {1}));
        if (!s.software.empty()) e.push_back(wAscii(kTagSoftware, s.software));
        e.push_back(wShort(kTagCfaRepeat, {2, 2}));
        e.push_back(wByte(kTagCfaPattern, pat));
        if (s.exposureSeconds > 0) e.push_back(wRational(kTagExposureTime, {s.exposureSeconds}));
        if (s.fNumber) {
            if (!std::isfinite(*s.fNumber) || !(*s.fNumber > 0) || *s.fNumber > 1e4) return fail("writeDng: fNumber must be finite and positive");
            e.push_back(wRational(kTagFNumber, {*s.fNumber}));
        }
        if (s.iso > 0) e.push_back(wShort(kTagIso, {uint16_t(std::min(s.iso, 65535))}));
        e.push_back(wByte(kTagDngVersion, {1, 4, 0, 0}));
        e.push_back(wByte(kTagDngBackward, {1, 3, 0, 0}));
        if (!c.uniqueCameraModel.empty()) e.push_back(wAscii(kTagUniqueModel, c.uniqueCameraModel));
        e.push_back(wByte(kTagCfaPlaneColor, {0, 1, 2}));
        e.push_back(wShort(kTagCfaLayout, {1}));
        e.push_back(wShort(kTagBlackRepeat, {2, 2}));
        e.push_back(wRational(kTagBlackLevel, {s.blackLevel.begin(), s.blackLevel.end()}));
        e.push_back(wLong(kTagWhiteLevel, {uint32_t(s.whiteLevel)}));
        if (c.defaultCropSize[0] > 0 && c.defaultCropSize[1] > 0) {
            e.push_back(wLong(kTagCropOrigin, {uint32_t(std::max(0, c.defaultCropOrigin[0])), uint32_t(std::max(0, c.defaultCropOrigin[1]))}));
            e.push_back(wLong(kTagCropSize, {uint32_t(c.defaultCropSize[0]), uint32_t(c.defaultCropSize[1])}));
        }
        if (c.colorMatrix1) e.push_back(wSRational(kTagColorMatrix1, {c.colorMatrix1->begin(), c.colorMatrix1->end()}));
        if (c.colorMatrix2) e.push_back(wSRational(kTagColorMatrix2, {c.colorMatrix2->begin(), c.colorMatrix2->end()}));
        e.push_back(wRational(kTagAsShotNeutral, {s.asShotNeutral[0], s.asShotNeutral[1], s.asShotNeutral[2]}));
        if (c.calibrationIlluminant1 > 0) e.push_back(wShort(kTagIlluminant1, {uint16_t(c.calibrationIlluminant1)}));
        if (c.calibrationIlluminant2 > 0) e.push_back(wShort(kTagIlluminant2, {uint16_t(c.calibrationIlluminant2)}));
        if (c.forwardMatrix1) e.push_back(wSRational(kTagForwardMatrix1, {c.forwardMatrix1->begin(), c.forwardMatrix1->end()}));
        if (c.forwardMatrix2) e.push_back(wSRational(kTagForwardMatrix2, {c.forwardMatrix2->begin(), c.forwardMatrix2->end()}));
        if (!s.gainMaps.empty()) {
            std::vector<uint8_t> op = encodeGainMapOpcodes(s.gainMaps, s.width, s.height);
            e.push_back({kTagOpcodeList2, 7, uint32_t(op.size()), std::move(op)});
        }
        std::stable_sort(e.begin(), e.end(), [](const WEntry& a, const WEntry& b) { return a.tag < b.tag; });

        // Layout: header, IFD, out-of-line values (2-byte aligned), strips.
        const uint32_t ifdOff = 8;
        uint64_t extra = ifdOff + 2 + 12 * uint64_t(e.size()) + 4;
        std::vector<uint64_t> valueOff(e.size(), 0);
        for (size_t i = 0; i < e.size(); ++i) {
            if (e[i].data.size() > 4) {
                if (extra & 1) ++extra;
                valueOff[i] = extra;
                extra += e[i].data.size();
            }
        }
        if (extra & 1) ++extra;
        const uint64_t stripsAt = extra;
        const uint64_t total = stripsAt + uint64_t(w) * h * 2;
        if (total > 0xFFFFFFF0ull) return fail("writeDng: image too large for classic TIFF");
        for (WEntry& en : e)
            if (en.tag == kTagStripOffsets) {
                Out o;
                uint64_t at = stripsAt;
                for (uint32_t i = 0; i < nStrips; ++i) { o.u32(uint32_t(at)); at += counts[i]; }
                en.data = o.b;
            }

        Out f;
        f.u8('I'); f.u8('I'); f.u16(42); f.u32(ifdOff);
        f.u16(uint16_t(e.size()));
        for (size_t i = 0; i < e.size(); ++i) {
            f.u16(e[i].tag); f.u16(e[i].type); f.u32(e[i].count);
            if (e[i].data.size() > 4) f.u32(uint32_t(valueOff[i]));
            else {
                for (uint8_t b : e[i].data) f.u8(b);
                for (size_t k = e[i].data.size(); k < 4; ++k) f.u8(0);
            }
        }
        f.u32(0);
        for (size_t i = 0; i < e.size(); ++i)
            if (e[i].data.size() > 4) {
                while (f.b.size() < valueOff[i]) f.u8(0);
                f.b.insert(f.b.end(), e[i].data.begin(), e[i].data.end());
            }
        while (f.b.size() < stripsAt) f.u8(0);

        const std::string tmp = path + ".tmp";
        std::unique_ptr<FILE, FileCloser> fp(std::fopen(tmp.c_str(), "wb"));
        if (!fp) return internalFail("cannot create " + tmp);
        bool ok = std::fwrite(f.b.data(), 1, f.b.size(), fp.get()) == f.b.size();
        std::vector<uint8_t> row;
        for (uint32_t i = 0; ok && i < nStrips; ++i) {
            const uint32_t y0 = i * kRowsPerStrip, rows = std::min(kRowsPerStrip, h - y0);
            row.resize(size_t(rows) * w * 2);
            const uint16_t* src = s.pixels + size_t(y0) * w;
            for (size_t k = 0; k < size_t(rows) * w; ++k) { row[2 * k] = uint8_t(src[k]); row[2 * k + 1] = uint8_t(src[k] >> 8); }
            ok = std::fwrite(row.data(), 1, row.size(), fp.get()) == row.size();
        }
        if (std::fclose(fp.release()) != 0) ok = false;
        if (ok && std::rename(tmp.c_str(), path.c_str()) != 0) ok = false;
        if (!ok) { std::remove(tmp.c_str()); return internalFail("write failed: " + path); }
        return {};
    } catch (const std::exception& ex) {
        return internalFail(std::string("writeDng: ") + ex.what());
    }
}

}  // namespace edgecam::tiff
