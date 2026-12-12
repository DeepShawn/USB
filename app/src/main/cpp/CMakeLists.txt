cmake_minimum_required(VERSION 3.22)
project(usb LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
# Keep native build IDs independent of the local checkout and SDK paths.
get_filename_component(USB_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
add_compile_options("-ffile-prefix-map=${USB_ROOT}=."
                    "-ffile-prefix-map=${CMAKE_ANDROID_NDK}=ndk" -fdebug-compilation-dir=.)
set(LIQUID "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party/LiquidUI/native")
if(NOT EXISTS "${LIQUID}/core/paint.cpp")
    message(FATAL_ERROR "Run git submodule update --init --recursive before building")
endif()

# Link the upstream rasterizer, without the unrelated showcase UI, text or artwork.
add_library(usb_glass SHARED glass.cpp "${LIQUID}/core/paint.cpp")
target_include_directories(usb_glass PRIVATE "${LIQUID}/core" "${LIQUID}/third_party")
target_compile_options(usb_glass PRIVATE -O2 -fvisibility=hidden -ffunction-sections
                       -fdata-sections -fstack-protector-strong)
target_link_options(usb_glass PRIVATE -Wl,--gc-sections -Wl,-z,relro,-z,now)
add_subdirectory("${CMAKE_CURRENT_LIST_DIR}/../../../../drivers/fat" fat)
