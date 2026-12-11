# Third-party dependencies, fetched by release tag and pinned by SHA-256.
# nlohmann/json 3.12+ and GoogleTest 1.17+ are needed for CMake 4 (older releases
# declare cmake_minimum_required below 3.5, which CMake 4 rejects).
include(FetchContent)

# nlohmann/json v3.12.0 (header-only)
set(JSON_BuildTests OFF CACHE INTERNAL "")
set(JSON_Install OFF CACHE INTERNAL "")
FetchContent_Declare(nlohmann_json
  URL https://github.com/nlohmann/json/releases/download/v3.12.0/json.tar.xz
  URL_HASH SHA256=42f6e95cad6ec532fd372391373363b62a14af6d771056dbfc86160e6dfff7aa
  DOWNLOAD_EXTRACT_TIMESTAMP TRUE
  SYSTEM
)
FetchContent_MakeAvailable(nlohmann_json)

# stb_image_write.h v1.19 (public domain, single header) from nothings/stb at a fixed commit. Only the header is fetched;
# SOURCE_SUBDIR names a folder without a CMakeLists.txt, so FetchContent_MakeAvailable downloads and adds nothing.
FetchContent_Declare(edgecam_stb
  URL https://raw.githubusercontent.com/nothings/stb/21866938dc8288aec83f31bb02e655a0d3847cd7/stb_image_write.h
  URL_HASH SHA256=5d89edc8bffd848f3e138b2a1dbec67aadbed591894bde16ade7c83dc233af9b
  DOWNLOAD_NO_EXTRACT TRUE
  SOURCE_SUBDIR no-cmake-project
)
FetchContent_MakeAvailable(edgecam_stb)

if(EDGECAM_BUILD_TESTS)
  # GoogleTest v1.18.0
  set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
  FetchContent_Declare(googletest
    URL https://github.com/google/googletest/releases/download/v1.18.0/googletest-1.18.0.tar.gz
    URL_HASH SHA256=6e3191c1455468b3fc35a417fb565c1c5071aee1b7e7f85e30cf48a98d37d8b5
    DOWNLOAD_EXTRACT_TIMESTAMP TRUE
    SYSTEM
  )
  FetchContent_MakeAvailable(googletest)
endif()
