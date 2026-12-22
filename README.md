# Necesse for Android

An Android (arm64) launcher that runs the desktop Java version of [Necesse](https://necessegame.com/) on a phone. It bundles an Android JRE 17, LWJGL, a GLFW shim, an optional Vulkan GPU driver loader and touch controls, and signs in to Steam so Workshop mods and multiplayer work.

**This repository contains none of the game and none of Valve's files**, and there is no APK to download: you build it yourself, with your own copy of Necesse and your own Steam account. This is an unofficial project, not affiliated with or endorsed by Fair Games or Valve.

In short: [get the Steamworks SDK](#what-you-provide), [build and install the app](#1-build-the-app), then [sign in and let the app download the game](#2-game-files).

## What you provide

| What | Where to get it | Where it goes |
|---|---|---|
| **Steamworks SDK 1.65** (needed to build) | Sign in with a Steam account at [partner.steamgames.com/downloads/list](https://partner.steamgames.com/downloads/list), accept Valve's SDK agreement and download `steamworks_sdk_165.zip`. Use exactly version 1.65. | Unzip into `downloads/steamsdk165/`, so that `downloads/steamsdk165/sdk/` exists |
| **A Steam account that owns Necesse** | [Necesse on Steam](https://store.steampowered.com/app/1169040/) | Sign in inside the app on the phone |
| **Necesse game files** | Downloaded by the app from Steam, or copied from your own PC install | The app's `game/` folder on the phone, see [Game files](#2-game-files) |
| **A GPU driver** (optional, Adreno GPUs only) | **Download GPU driver** in the app, or a Turnip package in AdrenoTools format (`.zip` with a `meta.json`) from [purple-turnip](https://github.com/MrPurple666/purple-turnip/releases), [AdrenoToolsDrivers](https://github.com/K11MCH1/AdrenoToolsDrivers/releases), [Adreno-Tools-Drivers](https://github.com/StevenMXZ/Adreno-Tools-Drivers/releases) or [Banners-Turnip](https://github.com/The412Banner/Banners-Turnip/releases) | Installed from the app |

Everything else is downloaded by the build scripts. None of these files belong in git; `.gitignore` covers them. **Do not share an APK you built: it contains Valve's libraries.**

You also need an arm64 phone with Android 11 or newer.

## 1. Build the app

### Requirements

- Linux x86-64 with `bash`, `curl`, `git`, `unzip`, `zip`, `tar`, `xz` and `python3`
- JDK 17 **with `lib/src.zip`** (the build patches `java.lang.Runtime` from it). [Temurin 17](https://adoptium.net/temurin/releases/?version=17) includes it; some distribution packages split it out. Point `JAVA_HOME` at it.
- Android SDK ([command line tools](https://developer.android.com/studio#command-line-tools-only) or Android Studio) with these packages:

  ```sh
  sdkmanager "platform-tools" "platforms;android-36" "ndk;29.0.14206865" "cmake;4.1.2"
  ```

  Any CMake from 3.22.1 up should work. Point `ANDROID_HOME` at the SDK.

Gradle comes with the repository (`gradlew`).

### Steps

```sh
git clone https://github.com/devZiyad/necesse-android.git
cd necesse-android
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/Android/Sdk

# 1. Valve's SDK, downloaded in your browser (see the table above)
mkdir -p downloads/steamsdk165
unzip ~/Downloads/steamworks_sdk_165.zip -d downloads/steamsdk165

# 2. Fetch and build the native parts (about 80 MB of downloads)
tools/fetch-deps.sh

# 3. Build, then install on a phone with USB debugging enabled
./gradlew assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk
```

Without adb, copy the APK to the phone and open it there. It is signed with your machine's debug key, so an update has to come from the same machine, or you must uninstall first. Uninstalling deletes your saves.

`fetch-deps.sh` downloads these, at pinned versions and checked against known hashes: LWJGL natives, OpenAL Soft and Mesa Zink from [Amethyst](https://github.com/AngelAuraMC/Amethyst-Android), the [Android JRE 17](https://github.com/AngelAuraMC/angelauramc-openjdk-build), JNA, the GLFW header, [libadrenotools](https://github.com/bylaws/libadrenotools), and Valve's Android Steam client from Valve's own update server. It fills `app/src/main/jniLibs/`, `app/src/main/assets/` and `app/src/main/cpp/third_party/`, all gitignored. Re-run it after changing anything in `tools/`. Gradle gets [JavaSteam](https://github.com/Longi94/JavaSteam) and its libraries from Maven Central.

### The Steam bridge (`libsteamworks4j.so`)

Necesse's Steam jar (`steamworks4j-FAIR`) needs a native bridge. `tools/fetch-deps.sh` builds it for you through `steamworks4j-fair/build.sh`, so there is nothing extra to do. For the curious, the script:

1. clones [steamworks4j](https://github.com/code-disaster/steamworks4j) at a pinned commit into `downloads/steamworks4j/`;
2. downloads `gdx-jnigen` and `javaparser` (checksum-verified) into `downloads/jnigen/` and runs upstream's own code generator, which writes the JNI C++ from the `native` comments in the Java sources (upstream does not commit that C++);
3. applies `steamworks4j-fair/patch.py` and `SteamFairAdditions.cpp` to match the game's FAIR jar and SDK 1.65;
4. compiles it with the NDK, linked against Valve's `libsteam_api.so`.

To run it alone: `steamworks4j-fair/build.sh`. The result is `steamworks4j-fair/out/android-arm64/libsteamworks4j.so`; delete it to force a rebuild.

## 2. Game files

The easiest way is to let the app download Necesse from Steam. Open the app, sign in to Steam in the launcher, then tap **Download or update game files**. Steam checks that the signed-in account owns Necesse, then the app downloads the Linux build (about 380 MB, without its bundled Java) into its `game/` folder. Run the same screen later to get game updates: **Check for updates** fetches only what changed, and **Verify every file** re-checks everything and repairs damaged files. It needs about 1.3 GB of free space and runs as a foreground service, with a progress notification. Cancelling or losing the connection is safe; the launcher keeps Play disabled until the next run finishes the job.

You can also bring the files yourself. The app needs these from your Necesse install folder:

```
Necesse.jar
res.data
lib/
locale/
```

Do **not** include `jre/`; the app brings its own Java.

**Zip and import.** Zip the Necesse folder without `jre/`, copy the zip to the phone, then in the app tap **Import game files from zip**.

```sh
cd "/path/to/steamapps/common/Necesse"
zip -r necesse.zip . -x 'jre/*'
adb push necesse.zip /sdcard/Download/
```

**Copy directly with adb.**

```sh
adb shell mkdir -p /sdcard/Android/data/com.devziyad.necesse/files/game
adb push "/path/to/steamapps/common/Necesse/." /sdcard/Android/data/com.devziyad.necesse/files/game/
adb shell rm -rf /sdcard/Android/data/com.devziyad.necesse/files/game/jre
```

Files copied by hand work with the downloader too: the first **Check for updates** compares them with Steam's copy and fetches only the files that differ.

The launcher shows "Game files found." once `Necesse.jar`, `res.data` and `lib/` are in place. Saves go to `.../files/home/`, logs to `.../files/logs/latest.log`, and the last download's log to `.../files/logs/download.log`.

## 3. First run

1. Open the app. If the status says "Game files found.", continue; otherwise see [Game files](#2-game-files).
2. Tap **Play**. With no saved login it asks you to sign in to Steam. The login is stored on the device only.
3. Optional: **Download GPU driver** or **Install GPU driver from zip**, then pick it with the driver button.
4. The **Renderer** button chooses how OpenGL reaches the GPU. Leave it on **Zink (Vulkan)**, which needs Vulkan 1.2 or the equivalent extensions. **Native OpenGL** uses the device's own desktop OpenGL driver, which only NVIDIA Tegra devices (Nintendo Switch with LineageOS, Shield) may have. It is experimental and has not been confirmed to work yet.
5. **Workshop mods** lists your subscribed mods and can search, subscribe and download.
6. If something fails, use **Show last log**, or pull it:

   ```sh
   adb pull /sdcard/Android/data/com.devziyad.necesse/files/logs/latest.log
   ```

**Graphics and input self-test** runs a small OpenGL/input check without starting the game, which helps separate driver problems from game problems.

## Layout

```
app/src/main/java/com/devziyad/necesse/   launcher, game activity, driver manager, Steam login, mods screen, touch overlay
app/src/main/cpp/                         GLFW shim, Vulkan driver loader, native OpenGL lookup, JNI bridge, Steam client host
tools/                                    fetch-deps.sh, JRE patches, self-test build
steamworks4j-fair/                        Steam bridge sources and build script
steamlogin/                               adb-driven Steam sign-in test
downloads/                                (gitignored) upstream packages and your SDK
```

## Limits

- arm64 only, Android 11 (API 30) or newer. Developed on one phone, a Samsung S23 Ultra (Snapdragon 8 Gen 2); other devices are untested.
- No Steam Cloud saves. Back up `files/home/` before uninstalling.
- Android will not load native libraries from the game folder, so every `.so` must be inside the APK. That is why the build step exists.
- Sound, long play sessions and multiplayer have had little testing.
- The game download uses Steam's public content protocol through JavaSteam. It only works for accounts that own Necesse, and has only been tested over Wi-Fi. Downloading with the screen off or the app in the background has not been tested.

## Credits

Necesse is made by Fair Games. This port relies on the work of AngelAuraMC (Amethyst and its OpenJDK builds), LWJGL, Mesa, OpenAL Soft, GLFW, libadrenotools, steamworks4j, JavaSteam and the Turnip driver packagers. Each is under its own license.

## License

The code in this repository is under the [MIT License](LICENSE). That does not cover Necesse, Valve's SDK and Steam client, or the other components the build downloads, which keep their own licenses.
