cmake_minimum_required(VERSION 3.16)
project(jugg_dexer_host_tests CXX)

set(CMAKE_CXX_STANDARD 11)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -frtti")

set(DEXER_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../main/cpp/dexer")

add_library(slicer_host STATIC
    "${DEXER_DIR}/bytecode_encoder.cc"
    "${DEXER_DIR}/code_ir.cc"
    "${DEXER_DIR}/common.cc"
    "${DEXER_DIR}/control_flow_graph.cc"
    "${DEXER_DIR}/debuginfo_encoder.cc"
    "${DEXER_DIR}/dex_bytecode.cc"
    "${DEXER_DIR}/dex_format.cc"
    "${DEXER_DIR}/dex_ir.cc"
    "${DEXER_DIR}/dex_ir_builder.cc"
    "${DEXER_DIR}/dex_utf8.cc"
    "${DEXER_DIR}/instrumentation.cc"
    "${DEXER_DIR}/reader.cc"
    "${DEXER_DIR}/tryblocks_encoder.cc"
    "${DEXER_DIR}/writer.cc"
)

target_include_directories(slicer_host PUBLIC "${DEXER_DIR}")
target_link_libraries(slicer_host PUBLIC z)

add_executable(dexer_test dexer_test.cc)
target_link_libraries(dexer_test PRIVATE slicer_host)

enable_testing()
add_test(NAME dexer_test COMMAND dexer_test)
