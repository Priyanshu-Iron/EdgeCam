# M3 spec 5.2, D12, D13: the JNI-free bridge (host-tested) and the JNI library around it.

add_library(edgecam_bridge STATIC bridge.cpp)
target_include_directories(edgecam_bridge PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
# report.h (kPipelineVersion) lives in src/.
target_include_directories(edgecam_bridge PRIVATE ${PROJECT_SOURCE_DIR}/src)
target_link_libraries(edgecam_bridge PUBLIC edgecam_pipeline PRIVATE nlohmann_json::nlohmann_json)
edgecam_warnings(edgecam_bridge)

if(NOT EDGECAM_BUILD_JNI)
  return()
endif()

# libedgecam_jni.so on Android (jni.h from the NDK sysroot, the static C++ runtime of the preset), libedgecam_jni.dylib
# on the host for the pipeline-jni JVM tests (jni.h from the JDK at JAVA_HOME; libjvm is not linked).
add_library(edgecam_jni SHARED jni_entry.cpp)
target_link_libraries(edgecam_jni PRIVATE edgecam_bridge)
set_target_properties(edgecam_jni PROPERTIES CXX_VISIBILITY_PRESET hidden VISIBILITY_INLINES_HIDDEN ON)
edgecam_warnings(edgecam_jni)
if(ANDROID)
  target_link_libraries(edgecam_jni PRIVATE log)
  # Only the JNIEXPORT functions leave the .so: no symbol of the static libraries or of libc++_static.
  target_link_options(edgecam_jni PRIVATE -Wl,--exclude-libs,ALL -Wl,--no-undefined)
else()
  find_package(JNI REQUIRED)
  target_include_directories(edgecam_jni SYSTEM PRIVATE ${JNI_INCLUDE_DIRS})
  if(APPLE)
    target_link_options(edgecam_jni PRIVATE "LINKER:-exported_symbol,_Java_com_edgecam_pipelinejni_NativePipeline_*")
  endif()
endif()
