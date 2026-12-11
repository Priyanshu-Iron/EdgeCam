#pragma once

#include <cstdlib>
#include <string>

namespace edgecam::test {

/** The repository testdata folder: $EDGECAM_TESTDATA if set and non-empty, else the
 *  compile-time EDGECAM_TESTDATA path (lets a copied binary, e.g. on the phone, find it). */
inline std::string testdataDir() {
    const char* env = std::getenv("EDGECAM_TESTDATA");
    if (env != nullptr && env[0] != '\0') return env;
    return EDGECAM_TESTDATA;
}

}  // namespace edgecam::test
