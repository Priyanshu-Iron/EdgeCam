add_executable(pipeline-cli main.cpp)
target_link_libraries(pipeline-cli PRIVATE edgecam_pipeline nlohmann_json::nlohmann_json)
edgecam_warnings(pipeline-cli)
set_target_properties(pipeline-cli PROPERTIES RUNTIME_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR})
