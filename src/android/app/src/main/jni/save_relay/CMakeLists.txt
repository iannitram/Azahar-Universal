# save-relay (MIT, docs/save-relay.md): its JNI glue and its static library, linked as
# libsave_relay.so, which org.saverelay.SaveRelay loads. Only for a local save-relay checkout
# (the pinned .aar carries a built libsave_relay.so): Gradle passes SAVE_RELAY_DIR (the checkout),
# SAVE_RELAY_LIB_DIR (<abi>/libsave_relay.a) and SAVE_RELAY_ABIS; an ABI not listed builds without it.

if (NOT ANDROID_ABI IN_LIST SAVE_RELAY_ABIS)
    message(STATUS "save-relay: not linked for ${ANDROID_ABI}")
    return()
endif()

add_library(save_relay_core STATIC IMPORTED)
set_target_properties(save_relay_core PROPERTIES
    IMPORTED_LOCATION "${SAVE_RELAY_LIB_DIR}/${ANDROID_ABI}/libsave_relay.a")

add_library(save_relay SHARED "${SAVE_RELAY_DIR}/bindings/android/src/main/cpp/save_relay_jni.c")
target_include_directories(save_relay PRIVATE "${SAVE_RELAY_DIR}/include")
target_link_libraries(save_relay PRIVATE save_relay_core log dl m)
# save_relay_jni.c passes `(void **)&env` to AttachCurrentThread, whose C prototype in the NDK's
# jni.h takes `JNIEnv **`; clang makes that an error by default. The cast is harmless, so keep it
# a warning here until save-relay fixes it upstream.
target_compile_options(save_relay PRIVATE -Wno-error=incompatible-pointer-types)
