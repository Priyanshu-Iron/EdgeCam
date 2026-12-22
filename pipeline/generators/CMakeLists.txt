# Halide generators. Built for the host only: a cross build imports the executable from the
# host build's EdgeCamHalideGenerators package instead (see cmake/Halide.cmake).
add_halide_generator(edgecam_generators
  SOURCES
    hello_generator.cpp
    grey_generator.cpp
    downsample_generator.cpp
    align_generator.cpp
    merge_generator.cpp
    bracket_generator.cpp
    finish_linear_generator.cpp
    tone_generators.cpp
    output_generator.cpp
    gain_map_generator.cpp
    sharpness_generator.cpp
    night_generator.cpp
    dft_test_generator.cpp
  PACKAGE_NAME EdgeCamHalideGenerators
)

# Cross build: the generator was imported from the host build's package. Imported targets are
# visible only in this directory, so make it global for add_halide_library in other directories.
set(_edgecam_imported_gen "${PROJECT_NAME}::halide_generators::edgecam_generators")
if(NOT TARGET edgecam_generators AND TARGET ${_edgecam_imported_gen})
  set_target_properties(${_edgecam_imported_gen} PROPERTIES IMPORTED_GLOBAL TRUE)
endif()
unset(_edgecam_imported_gen)

# Our warning flags on our generator code, when this build defines the generator target.
# add_halide_generator sets NO_SYSTEM_FROM_IMPORTED, which makes Halide.h a non-system header
# and fails -Wextra -Werror inside Halide itself; include Halide.h as a system header again so
# the flags apply to our code only.
if(TARGET edgecam_generators)
  set_target_properties(edgecam_generators PROPERTIES NO_SYSTEM_FROM_IMPORTED NO)
  edgecam_warnings(edgecam_generators)
endif()
