cmake_minimum_required(VERSION 3.22)

project(SphereCamNative VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(SPHERECAM_ANDROID "Build Android JNI shared library" OFF)

set(SPHERECAM_THIRD_PARTY_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(SPHERECAM_JPEG_SRC_DIR "${SPHERECAM_THIRD_PARTY_DIR}/libjpeg-turbo")

if(NOT EXISTS "${SPHERECAM_JPEG_SRC_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "libjpeg-turbo not found at ${SPHERECAM_JPEG_SRC_DIR}. Run scripts/fetch_third_party.sh first.")
endif()
if(NOT EXISTS "${SPHERECAM_THIRD_PARTY_DIR}/nlohmann/json.hpp")
    message(FATAL_ERROR "nlohmann/json.hpp not found. Run scripts/fetch_third_party.sh first.")
endif()

if(SPHERECAM_ANDROID)
    set(SPHERECAM_ANDROID_SDK_BASE "${SPHERECAM_THIRD_PARTY_DIR}/opencv-android/${ANDROID_ABI}")
    set(SPHERECAM_OPENCV_DIR "${SPHERECAM_ANDROID_SDK_BASE}/sdk/sdk/native/jni")
    if(NOT EXISTS "${SPHERECAM_OPENCV_DIR}/OpenCVConfig.cmake")
        set(SPHERECAM_OPENCV_DIR "${SPHERECAM_ANDROID_SDK_BASE}/sdk/native/jni")
    endif()
    set(SPHERECAM_JPEG_INCLUDE "${SPHERECAM_ANDROID_SDK_BASE}/jpeg/include")
    set(SPHERECAM_JPEG_LIB "${SPHERECAM_ANDROID_SDK_BASE}/jpeg/lib/libjpeg.a")

    if(NOT EXISTS "${SPHERECAM_OPENCV_DIR}/OpenCVConfig.cmake" OR NOT EXISTS "${SPHERECAM_JPEG_LIB}")
        message(FATAL_ERROR "Static OpenCV Android SDK not found for ${ANDROID_ABI} under ${SPHERECAM_ANDROID_SDK_BASE}. Run scripts/build_opencv_android.sh first.")
    endif()

    add_library(jpeg-static STATIC IMPORTED GLOBAL)
    set_target_properties(jpeg-static PROPERTIES
        IMPORTED_LOCATION "${SPHERECAM_JPEG_LIB}"
        INTERFACE_INCLUDE_DIRECTORIES "${SPHERECAM_JPEG_INCLUDE}"
    )

    set(OpenCV_DIR "${SPHERECAM_OPENCV_DIR}")
    find_package(
        OpenCV
        CONFIG
        REQUIRED
        COMPONENTS core imgproc imgcodecs features2d flann calib3d stitching photo
    )
    set(SPHERECAM_OPENCV_TARGETS ${OpenCV_LIBS})
else()
    # Host PC: build libjpeg-turbo 3.2.0 via ExternalProject_Add (required by libjpeg-turbo 3.2.0).
    include(ExternalProject)
    set(SPHERECAM_JPEG_BUILD_DIR "${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-build")
    set(SPHERECAM_JPEG_PREFIX "${CMAKE_CURRENT_BINARY_DIR}/libjpeg-turbo-install")
    set(SPHERECAM_JPEG_INCLUDE "${SPHERECAM_JPEG_PREFIX}/include")
    set(SPHERECAM_JPEG_LIB "${SPHERECAM_JPEG_PREFIX}/lib/libjpeg.a")
    file(MAKE_DIRECTORY "${SPHERECAM_JPEG_INCLUDE}")

    set(SPHERECAM_JPEG_CMAKE_ARGS
        "-DCMAKE_BUILD_TYPE=Release"
        "-DCMAKE_INSTALL_PREFIX=${SPHERECAM_JPEG_PREFIX}"
        "-DCMAKE_INSTALL_LIBDIR=lib"
        "-DCMAKE_POSITION_INDEPENDENT_CODE=ON"
        "-DCMAKE_C_VISIBILITY_PRESET=hidden"
        "-DENABLE_SHARED=OFF"
        "-DENABLE_STATIC=ON"
        "-DWITH_TURBOJPEG=OFF"
        "-DWITH_JAVA=OFF"
    )
    if(CMAKE_C_COMPILER)
        list(APPEND SPHERECAM_JPEG_CMAKE_ARGS "-DCMAKE_C_COMPILER=${CMAKE_C_COMPILER}")
    endif()
    if(CMAKE_MAKE_PROGRAM)
        list(APPEND SPHERECAM_JPEG_CMAKE_ARGS "-DCMAKE_MAKE_PROGRAM=${CMAKE_MAKE_PROGRAM}")
    endif()
    if(CMAKE_SYSTEM_PROCESSOR MATCHES "^(x86_64|AMD64|i.86|x86)$")
        find_program(SPHERECAM_NASM_EXECUTABLE nasm)
        if(NOT SPHERECAM_NASM_EXECUTABLE)
            list(APPEND SPHERECAM_JPEG_CMAKE_ARGS "-DWITH_SIMD=OFF")
        endif()
    endif()

    ExternalProject_Add(libjpeg_turbo_ep
        SOURCE_DIR "${SPHERECAM_JPEG_SRC_DIR}"
        BINARY_DIR "${SPHERECAM_JPEG_BUILD_DIR}"
        CMAKE_ARGS ${SPHERECAM_JPEG_CMAKE_ARGS}
        BUILD_BYPRODUCTS "${SPHERECAM_JPEG_LIB}"
        INSTALL_DIR "${SPHERECAM_JPEG_PREFIX}"
        UPDATE_COMMAND ""
    )

    add_library(jpeg-static STATIC IMPORTED GLOBAL)
    set_target_properties(jpeg-static PROPERTIES
        IMPORTED_LOCATION "${SPHERECAM_JPEG_LIB}"
        INTERFACE_INCLUDE_DIRECTORIES "${SPHERECAM_JPEG_INCLUDE}"
    )
    add_dependencies(jpeg-static libjpeg_turbo_ep)

    find_package(
        OpenCV
        CONFIG
        REQUIRED
        COMPONENTS core imgproc imgcodecs features2d flann calib3d stitching photo
    )
    set(SPHERECAM_OPENCV_TARGETS ${OpenCV_LIBS})
endif()

set(SPHERECAM_CORE_SOURCES
    src/alignment.cpp
    src/alignment_solver.cpp
    src/camera_io.cpp
    src/cancel.cpp
    src/canvas.cpp
    src/checkpoint.cpp
    src/compose.cpp
    src/compose_helpers.cpp
    src/compose_preview.cpp
    src/eval.cpp
    src/exif.cpp
    src/feature_io.cpp
    src/features.cpp
    src/finalize.cpp
    src/frames.cpp
    src/gain.cpp
    src/hdr_fusion.cpp
    src/image_io.cpp
    src/jpeg_region.cpp
    src/jpeg_writer.cpp
    src/kabsch.cpp
    src/log.cpp
    src/match_graph.cpp
    src/matching.cpp
    src/memory_plan.cpp
    src/pipeline.cpp
    src/progress.cpp
    src/proxy.cpp
    src/report.cpp
    src/request.cpp
    src/seams.cpp
    src/seams_helpers.cpp
    src/seams_io.cpp
    src/selftest.cpp
    src/session.cpp
    src/tiles.cpp
    src/util.cpp
    src/warp.cpp
    src/xmp.cpp
)

add_library(spherecam_core STATIC ${SPHERECAM_CORE_SOURCES})
if(TARGET libjpeg_turbo_ep)
    add_dependencies(spherecam_core libjpeg_turbo_ep)
endif()

target_include_directories(spherecam_core
    PUBLIC
        "${CMAKE_CURRENT_SOURCE_DIR}/include"
)

# Mark third-party headers as SYSTEM so -Wall -Wextra -Werror applies strictly to SphereCam code.
target_include_directories(spherecam_core
    SYSTEM PRIVATE
        "${SPHERECAM_THIRD_PARTY_DIR}"
        "${SPHERECAM_JPEG_INCLUDE}"
        ${OpenCV_INCLUDE_DIRS}
)

target_compile_options(spherecam_core
    PRIVATE
        -Wall
        -Wextra
        -Werror
        -fvisibility=hidden
        -fvisibility-inlines-hidden
        -ffunction-sections
        -fdata-sections
)

target_link_libraries(spherecam_core
    PRIVATE
        jpeg-static
        ${SPHERECAM_OPENCV_TARGETS}
)

if(SPHERECAM_ANDROID)
    add_library(spherecam_stitcher SHARED
        src/jni/jni_bridge.cpp
    )

    target_include_directories(spherecam_stitcher
        PRIVATE
            "${CMAKE_CURRENT_SOURCE_DIR}/include"
        SYSTEM PRIVATE
            ${OpenCV_INCLUDE_DIRS}
    )

    target_compile_options(spherecam_stitcher
        PRIVATE
            -Wall
            -Wextra
            -Werror
            -fvisibility=hidden
            -fvisibility-inlines-hidden
            -ffunction-sections
            -fdata-sections
    )

    target_link_options(spherecam_stitcher
        PRIVATE
            -Wl,--gc-sections
            -Wl,--exclude-libs,ALL
    )

    target_link_libraries(spherecam_stitcher
        PRIVATE
            spherecam_core
            jpeg-static
            ${SPHERECAM_OPENCV_TARGETS}
            android
            log
    )
else()
    if(NOT EXISTS "${SPHERECAM_THIRD_PARTY_DIR}/doctest/doctest.h")
        message(FATAL_ERROR "doctest.h not found. Run scripts/fetch_third_party.sh first.")
    endif()

    add_executable(stitch_cli
        cli/stitch_cli.cpp
    )
    target_include_directories(stitch_cli
        SYSTEM PRIVATE
            "${SPHERECAM_THIRD_PARTY_DIR}"
            "${SPHERECAM_JPEG_INCLUDE}"
            ${OpenCV_INCLUDE_DIRS}
    )
    target_compile_options(stitch_cli
        PRIVATE
            -Wall
            -Wextra
            -Werror
            -ffunction-sections
            -fdata-sections
    )
    target_link_libraries(stitch_cli
        PRIVATE
            spherecam_core
            jpeg-static
            ${SPHERECAM_OPENCV_TARGETS}
    )

    add_executable(spherecam_tests
        tests/main.cpp
        tests/test_alignment.cpp
        tests/test_api.cpp
        tests/test_camera_io.cpp
        tests/test_checkpoint.cpp
        tests/test_compose.cpp
        tests/test_eval.cpp
        tests/test_exif.cpp
        tests/test_feature_io.cpp
        tests/test_features.cpp
        tests/test_frames.cpp
        tests/test_gain.cpp
        tests/test_hdr_fusion.cpp
        tests/test_image_io.cpp
        tests/test_jpeg_region.cpp
        tests/test_jpeg_writer.cpp
        tests/test_kabsch.cpp
        tests/test_match_graph.cpp
        tests/test_matching.cpp
        tests/test_memory_plan.cpp
        tests/test_pipeline.cpp
        tests/test_progress.cpp
        tests/test_proxy.cpp
        tests/test_report.cpp
        tests/test_request.cpp
        tests/test_seams.cpp
        tests/test_session.cpp
        tests/test_tiles.cpp
        tests/test_warp.cpp
        tests/test_xmp.cpp
    )
    target_include_directories(spherecam_tests
        SYSTEM PRIVATE
            "${SPHERECAM_THIRD_PARTY_DIR}"
            "${SPHERECAM_JPEG_INCLUDE}"
            ${OpenCV_INCLUDE_DIRS}
    )
    target_compile_definitions(spherecam_tests
        PRIVATE
            SPHERECAM_TEST_DATA_DIR="${CMAKE_CURRENT_SOURCE_DIR}/tests/data"
    )
    target_compile_options(spherecam_tests
        PRIVATE
            -Wall
            -Wextra
            -Werror
    )
    target_link_libraries(spherecam_tests
        PRIVATE
            spherecam_core
            jpeg-static
            ${SPHERECAM_OPENCV_TARGETS}
    )

    enable_testing()
    add_test(NAME spherecam_tests COMMAND spherecam_tests)
endif()
