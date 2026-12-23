# save-relay in the Android app

[save-relay](https://github.com/iannitram/save-relay) (MIT) shares game saves between devices through Nextcloud, Google Drive or Dropbox. The Android app links it for save sync. save-relay is MIT and may be linked into this GPL-3.0 app; the combined app stays GPL-3.0.

## What is linked

- **`libsave_relay.so`** (arm64-v8a only): save-relay's JNI glue (`save_relay_jni.c`) linked with its Rust core and C interface (built `--no-default-features --features ffi`). The x86_64 build of the app has no save-relay.
- **The Kotlin wrapper** `org.saverelay` (`SaveRelay`, `SaveRelayHost`, `HttpUrlConnectionHost`, `FileCredentialStore`, `LoopbackSignIn`, `GameFilesDownloadJob`). Nothing of save-relay is copied into this repository.
- **The app's own host** (#30): `OkHttpRelayHost` on `RelayHttp` (OkHttp 4.12.0, Apache-2.0, the version Coil already brings in), not the wrapper's `HttpUrlConnectionHost`. Android's `HttpURLConnection` refuses WebDAV's PROPFIND, MKCOL, MOVE and COPY, which Nextcloud needs (save-relay's `docs/android.md`, "Methods").
- **Its licence and NOTICE**: in the app's Licenses screen (`res/values/licenses.xml`, `license_save_relay_*`) and as `assets/licenses/save-relay/LICENSE` and `NOTICE` in the APK, copied at build time from the checkout or the `.aar` that was linked.
- **`BuildConfig.SAVE_RELAY_VERSION`**: the linked version, empty when the build has none.

The sync hooks (#4, `saverelay/SaveSync.kt`) and Game Library (`saverelay/GameLibraryDialog.kt`) call it through a linked-only source set (`src/saveRelay/java`: `SaveRelayLink`, `SaveRelayAccount`, `SaveRelayGameLibrary`, `OkHttpRelayHost`) compiled only when save-relay is linked; without it the hooks do nothing. R8 (`proguard-rules.pro`) keeps `org.saverelay.**`, `* implements org.saverelay.SaveRelayHost`, the reflection-loaded `SaveRelayLink`/`SaveRelayAccount`/`SaveRelayGameLibrary` constructors, `ExheaderReader` native methods, and `KeepAliveWorker`.

Two allowances for save-relay's own code: ktlint skips `org/saverelay/` (its style is save-relay's), and in local mode `save_relay_jni.c` is compiled with `-Wno-error=incompatible-pointer-types`, because it passes `(void **)&env` to `AttachCurrentThread`, whose C prototype in the NDK takes `JNIEnv **` (harmless; to be fixed in save-relay).

## Conflicts

When a pull reports that both this device and the service changed, at a game's start or on "Sync now", the app passes the report's `data` to save-relay's `resolveConflict` and sends the answer back as the resolve. The rule is save-relay's (`docs/3ds.md`, "Conflicts", there): the newer copy wins, the service's copy on a tie and on a game's first sync, and the other copy stays in the backups. The app has no rule of its own. The player is told which copy was kept.

When the answer is null, or cannot be read, the player is asked, at a game's start and on "Sync now" alike. On "Sync now", when the player cancels or the game list goes out of view before an answer, nothing is changed and a notice says so. A push (quit or background) never settles a conflict; both copies stay as they are until the next sync.

## The Game library

The screen lists what `gameFilesList` says is published for Android, keeping only 3DS app ids (`3ds`, `3ds-...`), and shows each by its app id (the list has no titles). When a cloud did not answer or wants a new sign-in, the screen says so beside the other cloud's games. A game installed here that the list does not name stays listed and can be removed; it is found from the app's own state folder and save-relay's offline installed check.

## The background checkpoint and the mark

When the app goes to the background with a game open (`onStop`), `SyncCoordinator.checkpointCurrent` queues save-relay's `checkpoint` on the sync worker: a push that keeps the open-elsewhere mark. The main thread waits at most 3 seconds for it. A checkpoint that takes longer is not stopped: it runs on, `WorkKeepAlive` keeps the process busy, and a quit push queues behind it, with the quit's own 3 second wait. The bound is that wait, not `pushBounded`, which is a full push and would clear the mark.

A checkpoint may push the save and still fail to write a missing mark back; save-relay then remembers that the mark is waiting. When the app is back in front (`onResume`), `SyncCoordinator.foregrounded` queues `remark` on the same worker, never on the main thread. It runs only for a booted game with sync on whose quit will push, and is dropped if the quit has begun, so it cannot rewrite a mark the quit push cleared. A game whose launch could not sync (its quit pushes nothing) sends none, so no mark is left after the game is closed; the waiting mark stays for the next session that syncs. With no mark waiting it touches no service. It shows no dialog: a failed write stays waiting for the next try, and another device's mark, or a newer save from another device, is left as it is.

## Where it comes from

`src/android/app/save-relay.properties` holds the pin (`version`, `url`, `sha256`) and is the only place they live. Gradle (`src/android/app/build.gradle.kts`) picks the first that applies:

1. **A local checkout**, when the Gradle property `saveRelayDir` is set. Gradle runs cargo in it (`buildSaveRelayLocal`) with the NDK's clang as linker and C compiler; cargo's output goes to `src/android/app/build/save-relay/`, so the checkout itself is not changed. CMake (`src/android/app/src/main/jni/save_relay/CMakeLists.txt`) links the JNI glue with that static library into `libsave_relay.so`, apart from `libcitra-android.so`, and the wrapper's Kotlin is compiled from the checkout's `bindings/android/src/main/kotlin`.
2. **The pinned release asset**, when `sha256` is set: `downloadSaveRelay` fetches `url` (the release's `save-relay-<version>-aarch64-linux-android.aar`) to `build/save-relay/`, and `verifySaveRelay` stops the build unless its SHA-256 is `sha256`. The verified `.aar` is then an ordinary dependency (`implementation(files(...))`, built by `verifySaveRelay`, so nothing reads it first): its `jni/arm64-v8a/libsave_relay.so` and `classes.jar` go into the APK as they are. No CMake and no JNI compile in this mode.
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

A relative `saveRelayDir` is taken from `src/android`. Use `main` (or the post-`v1.0.0-rc.4` `SAVE_RELAY_REF` tracked in `.github/workflows/android-fork.yml` / issue `#72`): `v1.0.0-rc.4` predates the two-cloud mirror (`#732`), 3DS Game Library (`#733`) and conflict rule (`#673`) bindings, so checking out `v1.0.0-rc.4` directly will fail to compile `SaveRelayLink`, `SaveRelayAccount` and `SaveRelayGameLibrary`. The version Gradle reports comes from the checkout's `Cargo.toml`.

The smoke test (`src/android/app/src/androidTest/saveRelay/`, compiled only when save-relay is linked, in either mode) loads the library on a connected arm64 device, initialises the wrapper with an offline host and checks its version and licence files:

```sh
./gradlew connectedVanillaDebugAndroidTest
```

## Android SDK 37.0 local workaround

Upstream's `src/android/app/build.gradle.kts` sets `compileSdkVersion = "android-37"`. That line is upstream-owned and must not be changed in this fork. Newer Android SDK repositories ship the platform as `platforms;android-37.0`, so a fresh local SDK fails Gradle sync with:

```text
> Failed to find target with hash string 'android-37' in: <sdk>
```

(AGP 8.13.2 also warns that compile SDK 37.0 is newer than tested; that warning is not an error.)

To build or run JVM unit tests locally without editing Gradle files:

1. Install the SDK packages (the NDK is pinned by `ndkVersion`; Gradle fetches `build-tools;35.0.0` once SDK licences are accepted):

   ```sh
   sdkmanager "platforms;android-37.0" "build-tools;36.0.0" "ndk;27.3.13750724"
   ```

2. Copy `<sdk>/platforms/android-37.0` to `<sdk>/platforms/android-37`, and in the copy's `source.properties` change `AndroidVersion.ApiLevel=37.0` to `AndroidVersion.ApiLevel=37`.
3. Run JVM unit tests with the flavour in the task name, setting `ANDROID_HOME` / `ANDROID_SDK_ROOT` and keeping `GRADLE_USER_HOME` off a small system drive:

   ```sh
   ./gradlew :app:testVanillaDebugUnitTest --tests "*SyncEngineTest*"
   ```

This is a local SDK step only and goes away when upstream moves `compileSdk` in `src/android/app/build.gradle.kts` to the new package name. When that lands, check that the upstream build file references the new platform package and remove the local `<sdk>/platforms/android-37` copy to confirm a clean build.

## Bump the pinned version

save-relay's release asset (#375; its `docs/android.md`, "The release asset") is `save-relay-<version>-aarch64-linux-android.aar`: `AndroidManifest.xml` (package `org.saverelay`, minSdk 29, `INTERNET`), `classes.jar` (the wrapper, without the Kotlin standard library, which the app has), `jni/arm64-v8a/libsave_relay.so` (the JNI glue already linked in), an empty `R.txt`, `LICENSE`, `NOTICE` and `sources/`. v1.0.0-rc.4 has none; the first release with it is the first one to pin.

1. Set `version` and `url` in `src/android/app/save-relay.properties` to that release's `.aar` (`https://github.com/iannitram/save-relay/releases/download/v<version>/save-relay-<version>-aarch64-linux-android.aar`).
2. Set `sha256` to the `.aar`'s line in the release's `SHA256SUMS`. Never take it from a file you did not check against the release.
3. If the NOTICE changed, update `license_save_relay_text` in `res/values/licenses.xml` to match (the APK's `assets/licenses/save-relay/` copy comes from the `.aar` by itself).
4. Build without `saveRelayDir` and run the smoke test on an arm64 device.

To try a locally built `.aar` (save-relay's `scripts/android-aar.sh build`) the same way, point `url` at it with `file:///absolute/path/to.aar` and set `sha256` to its `sha256sum`; do not commit that.
