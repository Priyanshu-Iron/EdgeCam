# Halide 22: one generator executable (host only), one shared runtime per Halide_TARGET,
# and AOT libraries compiled from the generators for that target.
#
# Host builds (presets host, host-debug) build the generator executable `edgecam_generators`
# and export it as the package EdgeCamHalideGenerators (build/<preset>/cmake/). Cross builds
# (preset android-arm64) never build generators: add_halide_generator finds that package
# through EdgeCamHalideGenerators_ROOT (the host build folder) and runs the host binaries.

# CMAKE_FIND_ROOT_PATH_BOTH: the Android NDK toolchain restricts package lookup to its
# sysroot; Halide's CMake package (headers, helpers, GenRT) lives on the host.
find_package(Halide 22 REQUIRED CMAKE_FIND_ROOT_PATH_BOTH)
message(STATUS "EdgeCam: Halide ${Halide_VERSION}, AOT target ${Halide_TARGET}")

if(CMAKE_CROSSCOMPILING)
  # The cross build only runs generators from a host build (preset host). Refuse early and
  # clearly when that build is missing, rather than failing later inside Halide's helpers.
  set(_edgecam_gen_config "${EdgeCamHalideGenerators_ROOT}/cmake/EdgeCamHalideGeneratorsConfig.cmake")
  if(NOT EdgeCamHalideGenerators_ROOT OR NOT EXISTS "${_edgecam_gen_config}")
    message(FATAL_ERROR
      "Host Halide generators not found: '${_edgecam_gen_config}' does not exist "
      "(EdgeCamHalideGenerators_ROOT='${EdgeCamHalideGenerators_ROOT}'). "
      "build the host preset first: cmake --preset host && cmake --build --preset host")
  endif()
  cmake_path(GET _edgecam_gen_config PARENT_PATH _edgecam_host_build)
  cmake_path(GET _edgecam_host_build PARENT_PATH _edgecam_host_build)
endif()

# Defines edgecam_generators (or imports it from the host build when cross-compiling).
add_subdirectory(${PROJECT_SOURCE_DIR}/generators ${PROJECT_BINARY_DIR}/generators)

if(CMAKE_CROSSCOMPILING)
  # Keep the host generator up to date: every cross build first brings the host build's
  # edgecam_generators up to date (a no-op when it is current). The executable is declared as a
  # byproduct, so Ninja orders the AOT steps (which depend on that file) after this step and
  # reruns them only when the executable actually changed.
  get_target_property(_edgecam_gen_exe edgecam_pipeline::halide_generators::edgecam_generators
    IMPORTED_LOCATION_RELWITHDEBINFO)
  if(NOT _edgecam_gen_exe)
    get_target_property(_edgecam_gen_exe edgecam_pipeline::halide_generators::edgecam_generators
      LOCATION)
  endif()
  add_custom_target(edgecam_host_generators ALL
    COMMAND ${CMAKE_COMMAND} --build "${_edgecam_host_build}" --target edgecam_generators
    BYPRODUCTS "${_edgecam_gen_exe}"
    COMMENT "Bringing the host Halide generators in ${_edgecam_host_build} up to date"
    USES_TERMINAL
    VERBATIM
  )
  message(STATUS "EdgeCam: host generators ${_edgecam_gen_exe} (rebuilt from ${_edgecam_host_build} before each AOT step)")
  unset(_edgecam_gen_exe)
  unset(_edgecam_gen_config)
  unset(_edgecam_host_build)
endif()

# One shared Halide runtime for every AOT library of this target.
add_halide_runtime(edgecam_halide_runtime TARGETS ${Halide_TARGET})
if(ANDROID)
  # The Android Halide runtime prints through __android_log_print.
  target_link_libraries(edgecam_halide_runtime INTERFACE log)
endif()

# edgecam_halide_library(<name> GENERATOR <gen> [TEST_ONLY] [PARAMS ...])
#
# AOT-compiles generator <gen> of edgecam_generators for ${Halide_TARGET} into the library
# target <name> (header <name>.h, function <name>) using the shared runtime, and links it into
# edgecam_pipeline. TEST_ONLY libraries (test generators) are not linked into edgecam_pipeline;
# the test target links them itself.
function(edgecam_halide_library name)
  cmake_parse_arguments(PARSE_ARGV 1 ARG "TEST_ONLY" "GENERATOR" "PARAMS")
  if(NOT ARG_GENERATOR)
    message(FATAL_ERROR "edgecam_halide_library(${name}): GENERATOR is required")
  endif()
  if(ARG_UNPARSED_ARGUMENTS)
    message(FATAL_ERROR "edgecam_halide_library(${name}): unknown arguments ${ARG_UNPARSED_ARGUMENTS}")
  endif()
  add_halide_library(${name}
    FROM edgecam_generators
    GENERATOR ${ARG_GENERATOR}
    TARGETS ${Halide_TARGET}
    USE_RUNTIME edgecam_halide_runtime
    PARAMS ${ARG_PARAMS}
  )
  if(NOT ARG_TEST_ONLY)
    target_link_libraries(edgecam_pipeline PUBLIC ${name})
  endif()
endfunction()
