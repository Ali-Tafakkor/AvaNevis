cmake_minimum_required(VERSION 3.22)
project(ava_native LANGUAGES C)

get_filename_component(DEFAULT_TINYASR_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../native/vendor/tinyasr-9511b37" ABSOLUTE)
set(TINYASR_ROOT "${DEFAULT_TINYASR_ROOT}" CACHE PATH "Pinned TinyASR source checkout")
if(NOT EXISTS "${TINYASR_ROOT}/Cargo.toml" OR NOT EXISTS "${TINYASR_ROOT}/include/tinyasr.h")
    message(FATAL_ERROR "TinyASR source missing. Run mobile/android/native/prepare_tinyasr.py or set TINYASR_ROOT.")
endif()

if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(RUST_TARGET "aarch64-linux-android")
elseif(ANDROID_ABI STREQUAL "x86_64")
    set(RUST_TARGET "x86_64-linux-android")
else()
    message(FATAL_ERROR "Ava supports Android arm64-v8a and x86_64, got ${ANDROID_ABI}")
endif()

find_program(CARGO_EXECUTABLE NAMES cargo
    HINTS "$ENV{CARGO_HOME}/bin" "$ENV{USERPROFILE}/.cargo/bin" "$ENV{HOME}/.cargo/bin"
    NO_CMAKE_FIND_ROOT_PATH REQUIRED)
set(RUST_BUILD_DIR "${CMAKE_CURRENT_BINARY_DIR}/cargo")
set(RUST_ARCHIVE "${RUST_BUILD_DIR}/${RUST_TARGET}/release/libtinyasr.a")
set(ANDROID_TINYASR "${CMAKE_CURRENT_BINARY_DIR}/tinyasr")
get_filename_component(AVA_NATIVE_DIR "${CMAKE_CURRENT_LIST_DIR}/../../../../native" ABSOLUTE)
set(TINYASR_OVERLAY "${AVA_NATIVE_DIR}/TinyAsrOverlay.cmake")
file(GLOB_RECURSE TINYASR_SOURCES CONFIGURE_DEPENDS "${TINYASR_ROOT}/src/*.rs")
add_custom_command(
    OUTPUT "${RUST_ARCHIVE}"
    COMMAND "${CMAKE_COMMAND}" "-DSOURCE=${TINYASR_ROOT}" "-DDEST=${ANDROID_TINYASR}"
        -P "${TINYASR_OVERLAY}"
    COMMAND "${CARGO_EXECUTABLE}" build --release --offline --features c-api
        --target "${RUST_TARGET}" --target-dir "${RUST_BUILD_DIR}"
        --manifest-path "${ANDROID_TINYASR}/Cargo.toml"
    DEPENDS "${TINYASR_ROOT}/Cargo.toml" ${TINYASR_SOURCES}
        "${TINYASR_OVERLAY}" "${AVA_NATIVE_DIR}/repeat_recovery.rs"
    VERBATIM USES_TERMINAL)
add_custom_target(tinyasr_build DEPENDS "${RUST_ARCHIVE}")
add_library(tinyasr STATIC IMPORTED)
set_target_properties(tinyasr PROPERTIES IMPORTED_LOCATION "${RUST_ARCHIVE}")
add_dependencies(tinyasr tinyasr_build)

add_library(shine SHARED shine/bitstream.c shine/huffman.c shine/l3bitstream.c
    shine/l3loop.c shine/l3mdct.c shine/l3subband.c shine/layer3.c
    shine/reservoir.c shine/tables.c)
target_link_options(shine PRIVATE -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
target_link_libraries(shine PRIVATE m)

add_library(ava_native SHARED ava_native.c mp3_native.c)
target_include_directories(ava_native PRIVATE "${TINYASR_ROOT}/include")
target_compile_features(ava_native PRIVATE c_std_11)
target_compile_options(ava_native PRIVATE -Wall -Wextra -Werror -fvisibility=hidden)
target_link_options(ava_native PRIVATE
    -Wl,--exclude-libs,ALL -Wl,--no-undefined
    -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384)
target_link_libraries(ava_native PRIVATE tinyasr shine dl log m)
