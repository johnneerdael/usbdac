cmake_minimum_required(VERSION 3.22)
project(usbdac_dsf_private C)
if(NOT ANDROID OR NOT FFMPEG_SOURCE OR NOT FFMPEG_BUILD)
  message(FATAL_ERROR "Android and the isolated patched FFmpeg source/build are required")
endif()
set(CMAKE_C_STANDARD 11)
add_library(usbdac_dsf_private SHARED src/dsf_jni.c ../dsd/src/dsf_host.c)
option(USBDAC_DSD_EXTENDED "Add playback archive DST and SACD adapters" OFF)
if(USBDAC_DSD_EXTENDED)
  target_sources(usbdac_dsf_private PRIVATE src/dst_jni.c src/sacd_jni.c
      ../sacd-host/src/source_lease.c ../sacd-host/src/sector_geometry.c ../sacd-host/src/host_io.c)
  target_compile_definitions(usbdac_dsf_private PRIVATE USBDAC_DSD_EXTENDED=1)
endif()
target_include_directories(usbdac_dsf_private PRIVATE ../dsd/include ../sacd-host/src "${FFMPEG_SOURCE}" "${FFMPEG_BUILD}")
target_compile_options(usbdac_dsf_private PRIVATE -fvisibility=hidden -fPIC)
target_link_options(usbdac_dsf_private PRIVATE "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
  "-Wl,--exclude-libs,ALL" "-Wl,-z,max-page-size=16384")
target_link_libraries(usbdac_dsf_private PRIVATE
  "${FFMPEG_BUILD}/libavformat/libavformat.a" "${FFMPEG_BUILD}/libavcodec/libavcodec.a"
  "${FFMPEG_BUILD}/libavutil/libavutil.a" m atomic)
