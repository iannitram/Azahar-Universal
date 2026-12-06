# save-relay in the Android app

[save-relay](https://github.com/iannitram/save-relay) (MIT) shares game saves between devices through Nextcloud, Google Drive or Dropbox. The Android app links it for save sync. save-relay is MIT and may be linked into this GPL-3.0 app; the combined app stays GPL-3.0.

## What is linked

- **`libsave_relay.so`** (arm64-v8a only): save-relay's JNI glue (`bindings/android/src/main/cpp/save_relay_jni.c`) linked with its static library `libsave_relay.a` (its Rust core with the C interface, built `--no-default-features --features ffi`). CMake builds it in `src/android/app/src/main/jni/save_relay/CMakeLists.txt`, apart from `libcitra-android.so`. The x86_64 build of the app has no save-relay.
- **The Kotlin wrapper** `org.saverelay` (`SaveRelay`, `SaveRelayHost`, `HttpUrlConnectionHost`, `LoopbackSignIn`), compiled into the app from save-relay's `bindings/android/src/main/kotlin`. Nothing of save-relay is copied into this repository.
- **Its licence and NOTICE**: in the app's Licenses screen (`res/values/licenses.xml`, `license_save_relay_*`) and as `assets/licenses/save-relay/LICENSE` and `NOTICE` in the APK, copied at build time from the save-relay tree that was linked.
- **`BuildConfig.SAVE_RELAY_VERSION`**: the linked version, empty when the build has none.

Nothing in the app calls save-relay yet; later sync-link issues do. R8 keeps `org.saverelay.**` because the JNI glue looks its methods up by name (`proguard-rules.pro`).

Two allowances for save-relay's own code: ktlint skips `org/saverelay/` (its style is save-relay's), and `save_relay_jni.c` is compiled with `-Wno-error=incompatible-pointer-types`, because it passes `(void **)&env` to `AttachCurrentThread`, whose C prototype in the NDK takes `JNIEnv **` (harmless; to be fixed in save-relay).

## Where it comes from

`src/android/app/save-relay.properties` holds the pin (`version`, `url`, `sha256`) and is the only place they live. Gradle (`src/android/app/build.gradle.kts`) picks the first that applies:

1. **A local checkout**, when the Gradle property `saveRelayDir` is set. Gradle runs cargo in it (`buildSaveRelayLocal`) with the NDK's clang as linker and C compiler; cargo's output goes to `src/android/app/build/save-relay/`, so the checkout itself is not changed.
2. **The pinned release asset**, when `sha256` is set: `downloadSaveRelay` fetches `url`, `verifySaveRelay` stops the build unless the archive's SHA-256 is `sha256`, and `unpackSaveRelay` unpacks it to `build/save-relay/release-<version>/`.
3. **Neither**: the app builds without save-relay (Gradle prints `save-relay: not linked`). This is what upstream's CI and any build without the property get.

`-PsaveRelay=off` skips save-relay whatever is set.

## Build it locally today

save-relay has no Android release asset yet (iannitram/save-relay#375), so `sha256` is empty and the local checkout is the only way. You need Rust with the `aarch64-linux-android` target (`rustup target add aarch64-linux-android`) and the NDK the app already uses.

```sh
git clone https://github.com/iannitram/save-relay ../save-relay   # any path
cd src/android
echo "saveRelayDir=/absolute/path/to/save-relay" >> local.properties   # or pass -PsaveRelayDir=...
./gradlew assembleVanillaDebug
```

A relative `saveRelayDir` is taken from `src/android`. Check out the save-relay tag you mean to link (`git -C ../save-relay checkout v1.0.0-rc.3`); the version Gradle reports is the one in its `Cargo.toml`.

The smoke test (`src/android/app/src/androidTest/saveRelay/`, compiled only when save-relay is linked) loads the library on a connected arm64 device, initialises the wrapper with an offline host and checks its version and licence files:

```sh
./gradlew connectedVanillaDebugAndroidTest
```

## Bump the pinned version

Once save-relay publishes an Android asset (#375):

1. Set `version` and `url` in `src/android/app/save-relay.properties` to the new tag's asset.
2. Set `sha256` to that asset's line in the release's `SHA256SUMS` (or `sha256sum` of the downloaded file). Never take it from a file you did not check against the release.
3. If the NOTICE changed, update `license_save_relay_text` in `res/values/licenses.xml` to match (the APK's `assets/licenses/save-relay/` copy follows the asset by itself).
4. Build without `saveRelayDir` and run the smoke test.

The unpack step expects this layout in the archive, the same paths as in the repository plus the built libraries: `include/save_relay.h`, `bindings/android/src/main/cpp/save_relay_jni.c`, `bindings/android/src/main/kotlin/org/saverelay/*.kt`, `LICENSE`, `NOTICE` and `lib/<abi>/libsave_relay.a`. #375 has not settled the asset's form (it may be an `.aar`, which would carry a built `libsave_relay.so` and the compiled wrapper). If it differs, only the `release` branch of the save-relay block in `build.gradle.kts` changes: unpack it so these paths exist, or, for an `.aar`, depend on the verified file directly and drop the CMake step for that mode.
