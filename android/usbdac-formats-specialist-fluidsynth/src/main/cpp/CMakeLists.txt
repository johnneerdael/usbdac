cmake_minimum_required(VERSION 3.22.1)
project(usbdac_fluidsynth_jni LANGUAGES C CXX)
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
get_filename_component(ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
set(PRIVATE_BUILD "${USBDAC_FLUID_ROOT}/${ANDROID_ABI}")
add_library(fluid_private STATIC IMPORTED)
set_target_properties(fluid_private PROPERTIES IMPORTED_LOCATION "${PRIVATE_BUILD}/build/fluid/src/libfluidsynth.a")
add_library(usbdac_fluidsynth SHARED fluidsynth_jni.c
  "${ROOT}/native/fluidsynth-android/src/sf2_borrowed.c"
  "${ROOT}/native/fluidsynth-android/src/fluid_session.c"
  "${ROOT}/native/specialist-host/src/smf0.c")
target_include_directories(usbdac_fluidsynth PRIVATE
  "${ROOT}/native/fluidsynth-android/include" "${ROOT}/native/specialist-host/include"
  "${PRIVATE_BUILD}/source/fluidsynth-cd8b576ae6d33b805378356e5b33ec9f9c5b2e1b/include"
  "${PRIVATE_BUILD}/build/fluid/include")
find_package(Threads REQUIRED)
target_link_libraries(usbdac_fluidsynth PRIVATE fluid_private Threads::Threads log m)
target_link_options(usbdac_fluidsynth PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL" "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/exports.map")
set_target_properties(usbdac_fluidsynth PROPERTIES LINKER_LANGUAGE CXX C_VISIBILITY_PRESET hidden)
# Isolated instrumentation probe; no hooks or test library in release builds.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
  target_compile_definitions(usbdac_fluidsynth PRIVATE USBDAC_SESSION_PROBES)
  add_library(fluid_stock_probe STATIC IMPORTED)
  set_target_properties(fluid_stock_probe PROPERTIES IMPORTED_LOCATION "${USBDAC_FLUID_ROOT}/${ANDROID_ABI}-stock/build/fluid/src/libfluidsynth.a")
  add_library(usbdac_fluid_stock_probe SHARED fluidsynth_probe_jni.c fluidsynth_probe_canary.c "${ROOT}/native/fluidsynth-android/src/sf2_borrowed.c" "${ROOT}/native/specialist-host/src/smf0.c")
  target_compile_definitions(usbdac_fluid_stock_probe PRIVATE USBDAC_SCOPED_PROBES USBDAC_STOCK_PROBE)
  target_include_directories(usbdac_fluid_stock_probe PRIVATE "${ROOT}/native/fluidsynth-android/include" "${ROOT}/native/specialist-host/include"
    "${USBDAC_FLUID_ROOT}/${ANDROID_ABI}-stock/source/fluidsynth-cd8b576ae6d33b805378356e5b33ec9f9c5b2e1b/include"
    "${USBDAC_FLUID_ROOT}/${ANDROID_ABI}-stock/build/fluid/include")
  target_link_libraries(usbdac_fluid_stock_probe PRIVATE fluid_stock_probe Threads::Threads log m)
  target_link_options(usbdac_fluid_stock_probe PRIVATE "-Wl,--wrap=fopen" "-Wl,--wrap=open" "-Wl,--wrap=stat" "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL" "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/exports.map")
  set_target_properties(usbdac_fluid_stock_probe PROPERTIES LINKER_LANGUAGE CXX C_VISIBILITY_PRESET hidden)
  add_library(usbdac_fluid_probe SHARED fluidsynth_probe_jni.c fluidsynth_probe_canary.c "${ROOT}/native/fluidsynth-android/src/sf2_borrowed.c" "${ROOT}/native/specialist-host/src/smf0.c")
  target_compile_definitions(usbdac_fluid_probe PRIVATE USBDAC_SCOPED_PROBES)
  target_include_directories(usbdac_fluid_probe PRIVATE "${ROOT}/native/fluidsynth-android/include" "${ROOT}/native/specialist-host/include"
    "${PRIVATE_BUILD}/source/fluidsynth-cd8b576ae6d33b805378356e5b33ec9f9c5b2e1b/include"
    "${PRIVATE_BUILD}/build/fluid/include")
  target_link_libraries(usbdac_fluid_probe PRIVATE fluid_private Threads::Threads log m)
  target_link_options(usbdac_fluid_probe PRIVATE "-Wl,--wrap=fopen" "-Wl,--wrap=open" "-Wl,--wrap=stat" "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL" "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/exports.map")
  set_target_properties(usbdac_fluid_probe PROPERTIES LINKER_LANGUAGE CXX C_VISIBILITY_PRESET hidden)
endif()
