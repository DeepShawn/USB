cmake_minimum_required(VERSION 3.22)
project(usb_fat LANGUAGES C CXX)
set(FATFS "${CMAKE_CURRENT_LIST_DIR}/../../third_party/fatfs/source")

# FatFs R0.16 uses DataLength even for partially initialized exFAT streams.
# Capture ValidDataLength while f_open still owns the verified directory entry.
# Keep the pinned checkout and public FatFs structs unchanged.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${FATFS}/ff.c")
file(READ "${FATFS}/ff.c" original)
set(anchor "memcpy(dirb + 1 * SZDIRE, dp->dir, SZDIRE);")
set(guard [=[
    const QWORD logical = ld_64(dirb + XDIR_FileSize);
    const QWORD valid = ld_64(dirb + XDIR_ValidFileSize);
    if (valid > logical || ((dirb[XDIR_Attr] & AM_DIR) && valid != logical)) return FR_INT_ERR;
]=])
string(REPLACE "${anchor}" "${anchor}\n${guard}" guarded "${original}")
set(open_anchor "init_alloc_info(&fp->obj, &dj);")
set(capture [=[
    extern void usb_exfat_valid_length(FSIZE_t);
    usb_exfat_valid_length(ld_64(fs->dirbuf + XDIR_ValidFileSize));
]=])
string(REPLACE "${open_anchor}" "${open_anchor}\n${capture}" adapted "${guarded}")
if(guarded STREQUAL original OR adapted STREQUAL guarded)
    message(FATAL_ERROR "FatFs changed. Review the exFAT valid data length guard.")
endif()
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/ff-guarded.c" "${adapted}")
add_library(usb_fat SHARED bridge.cpp "${CMAKE_CURRENT_BINARY_DIR}/ff-guarded.c" "${FATFS}/ffunicode.c")
if(NOT ANDROID)
    find_path(JNI_HEADERS jni.h PATHS "$ENV{JAVA_HOME}/include" REQUIRED)
    find_path(JNI_PLATFORM jni_md.h PATHS "${JNI_HEADERS}" PATH_SUFFIXES linux darwin win32 REQUIRED)
    target_include_directories(usb_fat PRIVATE "${JNI_HEADERS}" "${JNI_PLATFORM}")
endif()
target_include_directories(usb_fat PRIVATE "${FATFS}")
target_compile_features(usb_fat PRIVATE cxx_std_17)
target_compile_options(usb_fat PRIVATE -include "${CMAKE_CURRENT_LIST_DIR}/config.h"
                       -fstack-protector-strong -fvisibility=hidden)
target_link_options(usb_fat PRIVATE -Wl,-z,relro,-z,now)
