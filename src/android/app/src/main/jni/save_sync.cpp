// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay save sync (#4).

// Save sync (Azahar-Universal, sync-hooks #4): what the sync hooks need from a game file before
// it boots. Reads only; never touches the running emulator.

#include <array>
#include <string>

#include <jni.h>

#include "common/common_types.h"
#include "core/file_sys/ncch_container.h"
#include "core/loader/loader.h"
#include "jni/android_common/android_common.h"

extern "C" {

// The extdata ids a game's exheader names, for SaveSync's ExheaderReader.nativeStorageInfo.
// Returns {extended access (0 or 1), ext_save_data_id, extdata_id0, ..., extdata_id5}, or null
// when the file has no readable exheader (not an NCCH/NCSD, encrypted without keys, homebrew).
// NCCHContainer::ReadExtdataId returns only the first non-zero of the six extended ids; the
// sync hooks need all of them, so the fields are handed over as they are and Kotlin decides.
JNIEXPORT jlongArray JNICALL Java_org_citra_citra_1emu_saverelay_ExheaderReader_nativeStorageInfo(
    JNIEnv* env, [[maybe_unused]] jobject obj, jstring j_path) {
    if (j_path == nullptr) {
        return nullptr;
    }
    const std::string path = GetJString(env, j_path);
    if (path.empty()) {
        return nullptr;
    }
    FileSys::NCCHContainer ncch(path);
    if (ncch.Load() != Loader::ResultStatus::Success) {
        return nullptr;
    }
    // HasExHeader loads the container and reports whether an exheader is present, including when
    // extended save data access is enabled with all six extdata ids zero.
    if (!ncch.HasExHeader()) {
        return nullptr;
    }
    const auto& storage = ncch.exheader_header.arm11_system_local_caps.storage_info;
    const std::array<jlong, 8> fields{{
        static_cast<jlong>(((storage.other_attributes >> 1) & 1) != 0 ? 1 : 0),
        static_cast<jlong>(storage.ext_save_data_id),
        static_cast<jlong>(storage.extdata_id0.Value()),
        static_cast<jlong>(storage.extdata_id1.Value()),
        static_cast<jlong>(storage.extdata_id2.Value()),
        static_cast<jlong>(storage.extdata_id3.Value()),
        static_cast<jlong>(storage.extdata_id4.Value()),
        static_cast<jlong>(storage.extdata_id5.Value()),
    }};
    jlongArray result = env->NewLongArray(static_cast<jsize>(fields.size()));
    if (result == nullptr) {
        return nullptr;
    }
    env->SetLongArrayRegion(result, 0, static_cast<jsize>(fields.size()), fields.data());
    if (env->ExceptionCheck()) {
        return nullptr;
    }
    return result;
}

} // extern "C"
