cmake_minimum_required(VERSION 3.28)
project(edgecam_pipeline LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
# The static libraries are linked into the shared libedgecam_jni (M3 Task 5, ruling P14).
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(EDGECAM_BUILD_TESTS "Build the pipeline_tests GoogleTest executable" ON)
option(EDGECAM_BUILD_JNI "Build libedgecam_jni (needs a JDK on the host: JAVA_HOME)" ON)

# Repository-level test data (the shared calibration store fixture lives in testdata/).
cmake_path(GET PROJECT_SOURCE_DIR PARENT_PATH EDGECAM_REPO_DIR)
set(EDGECAM_TESTDATA_DIR "${EDGECAM_REPO_DIR}/testdata" CACHE PATH "Test data folder compiled into pipeline_tests")

include(cmake/Dependencies.cmake)

# Warnings as errors on our own targets only (not on fetched dependencies).
function(edgecam_warnings target)
  target_compile_options(${target} PRIVATE -Wall -Wextra -Werror)
endfunction()

add_library(edgecam_pipeline STATIC
  src/calibration.cpp
  src/tiff.cpp
  src/io.cpp
  src/params.cpp
  src/noise_model.cpp
  src/hot_pixels.cpp
  src/memory.cpp
  src/reference.cpp
  src/align.cpp
  src/merge.cpp
  src/bracket.cpp
  src/colour.cpp
  src/finish.cpp
  src/gain_map.cpp
  src/sharpness.cpp
  src/night_wb.cpp
  src/night_tone.cpp
  src/burst_modes.cpp
  src/output.cpp
  src/image_out.cpp
  src/report.cpp
  src/pipeline.cpp
)
target_include_directories(edgecam_pipeline PUBLIC ${PROJECT_SOURCE_DIR}/include)
target_include_directories(edgecam_pipeline PRIVATE ${PROJECT_SOURCE_DIR}/src)
target_link_libraries(edgecam_pipeline PRIVATE nlohmann_json::nlohmann_json)
# stb_image_write.h (single header, PNG and JPEG output; implementation compiled in src/image_out.cpp).
target_include_directories(edgecam_pipeline SYSTEM PRIVATE ${edgecam_stb_SOURCE_DIR})
edgecam_warnings(edgecam_pipeline)

# Halide generators, the shared runtime and edgecam_halide_library() (links AOT libraries
# into edgecam_pipeline).
include(cmake/Halide.cmake)
# HalideBuffer.h (header only) appears in memory.h.
target_link_libraries(edgecam_pipeline PUBLIC Halide::Runtime)

# AOT Halide stages of the pipeline (generators in generators/).
edgecam_halide_library(hl_bayer_to_grey GENERATOR hl_bayer_to_grey)
edgecam_halide_library(hl_downsample2 GENERATOR hl_downsample2)
edgecam_halide_library(hl_align_l2 GENERATOR hl_align_l2)
edgecam_halide_library(hl_align_l1 GENERATOR hl_align_l1)
edgecam_halide_library(hl_merge GENERATOR hl_merge)
edgecam_halide_library(hl_bracket_fuse GENERATOR hl_bracket_fuse)
edgecam_halide_library(hl_finish_linear GENERATOR hl_finish_linear)
edgecam_halide_library(hl_fusion_inputs GENERATOR hl_fusion_inputs)
edgecam_halide_library(hl_pyr_down_f32 GENERATOR hl_pyr_down_f32)
edgecam_halide_library(hl_pyr_up_f32 GENERATOR hl_pyr_up_f32)
edgecam_halide_library(hl_fusion_level GENERATOR hl_fusion_level)
edgecam_halide_library(hl_collapse_level GENERATOR hl_collapse_level)
edgecam_halide_library(hl_finish_output GENERATOR hl_finish_output)
edgecam_halide_library(hl_gain_map GENERATOR hl_gain_map)
edgecam_halide_library(hl_night_adjust GENERATOR hl_night_adjust)
edgecam_halide_library(hl_quad_grey_f32 GENERATOR hl_quad_grey_f32)
edgecam_halide_library(hl_band_energy GENERATOR hl_band_energy)

add_subdirectory(cli)
# edgecam_bridge (always; the tests link it) and, with EDGECAM_BUILD_JNI, the shared edgecam_jni.
add_subdirectory(jni)

if(EDGECAM_BUILD_TESTS)
  enable_testing()
  add_subdirectory(tests)
endif()
