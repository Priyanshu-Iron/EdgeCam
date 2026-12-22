include(GoogleTest)

# Test-only AOT Halide libraries (linked into pipeline_tests, never into edgecam_pipeline).
edgecam_halide_library(hl_hello GENERATOR hl_hello TEST_ONLY)
edgecam_halide_library(hl_test_dft16 GENERATOR hl_test_dft16 TEST_ONLY)

# One GoogleTest executable for every pipeline test. Suites named RealData* read
# $EDGECAM_DATA and get the ctest label `realdata`; every other suite is `unit`.
add_executable(pipeline_tests
  calibration_test.cpp
  tiff_test.cpp
  io_test.cpp
  noise_model_test.cpp
  hot_pixels_test.cpp
  memory_test.cpp
  pyramid_test.cpp
  align_test.cpp
  merge_test.cpp
  reference_test.cpp
  colour_test.cpp
  finish_linear_test.cpp
  tone_test.cpp
  pipeline_test.cpp
  cli_test.cpp
  manifest_json_test.cpp
  params_test.cpp
  roles_test.cpp
  bracket_test.cpp
  bracket_pipeline_test.cpp
  gain_map_test.cpp
  output_test.cpp
  sharpness_test.cpp
  night_wb_test.cpp
  night_tone_test.cpp
  burst_modes_test.cpp
  merge_weights_test.cpp
  blur_pipeline_test.cpp
  bridge_test.cpp
  realdata_test.cpp
  synthetic.cpp
  halide_smoke_test.cpp
)
target_link_libraries(pipeline_tests PRIVATE
  edgecam_pipeline
  edgecam_bridge
  hl_hello
  hl_test_dft16
  nlohmann_json::nlohmann_json
  GTest::gtest_main
)
# Internal headers (noise_model.h, hot_pixels.h) live in src/.
target_include_directories(pipeline_tests PRIVATE ${PROJECT_SOURCE_DIR}/src)
# Compile-time default; tests read it through testdataDir() (tests/testdata.h),
# which prefers the EDGECAM_TESTDATA environment variable at run time.
target_compile_definitions(pipeline_tests PRIVATE EDGECAM_SOURCE_DIR="${PROJECT_SOURCE_DIR}" EDGECAM_TESTDATA="${EDGECAM_TESTDATA_DIR}")
# The CLI tests spawn the binary; build it first.
add_dependencies(pipeline_tests pipeline-cli)
target_compile_definitions(pipeline_tests PRIVATE EDGECAM_CLI="$<TARGET_FILE:pipeline-cli>")
edgecam_warnings(pipeline_tests)

# PRE_TEST discovery: listing tests at build time would run the binary, which
# breaks cross builds (Android arm64).
# Real-data tests read bursts from the host disk, so they are not registered when cross-compiling.
if(NOT CMAKE_CROSSCOMPILING)
  gtest_discover_tests(pipeline_tests
    DISCOVERY_MODE PRE_TEST
    TEST_FILTER "RealData*"
    PROPERTIES LABELS realdata
  )
endif()
gtest_discover_tests(pipeline_tests
  DISCOVERY_MODE PRE_TEST
  TEST_FILTER "-RealData*"
  PROPERTIES LABELS unit
)
