cmake_minimum_required(VERSION 3.22)
project(usbdac_openmpt_jni C CXX)
set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
get_filename_component(USBDAC_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../../.." ABSOLUTE)
set(OPENMPT_INSTALL "${USBDAC_OPENMPT_ROOT}/${ANDROID_ABI}/install")
add_library(openmpt_private STATIC IMPORTED)
set_target_properties(openmpt_private PROPERTIES IMPORTED_LOCATION "${OPENMPT_INSTALL}/lib/libopenmpt.a")
add_library(usbdac_openmpt SHARED openmpt_jni.c
    "${USBDAC_ROOT}/native/openmpt-host/src/openmpt_host.c"
    "${USBDAC_ROOT}/native/openmpt-host/src/tracker_plain.c")
target_compile_definitions(usbdac_openmpt PRIVATE OPENMPT_BORROWED_ONLY)
target_include_directories(usbdac_openmpt PRIVATE "${USBDAC_ROOT}/native/openmpt-host/include" "${OPENMPT_INSTALL}/include")
target_link_libraries(usbdac_openmpt PRIVATE openmpt_private log m)
target_link_options(usbdac_openmpt PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL"
    "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/exports.map")
set_target_properties(usbdac_openmpt PROPERTIES LINKER_LANGUAGE CXX C_VISIBILITY_PRESET hidden)
