# Android RR3 Tool

An Android-native port of the Real Racing 3 parts of [Monkey Tool](https://github.com/zimex25/Monkey-Tool).

## Scope

The first Android releases focus on Real Racing 3. The initial port deliberately leaves out:

- 3D model editing, replacement and conversion workflows.
- Texture extraction, conversion and editing (handled by a separate app).

The current Android foundation includes:
- RR3 save inspection, a searchable advanced field view, calibration for hidden currency/level values, and guarded save writes.
- A standalone read-only 3D Viewer that loads installed car exterior models, positions available hardpoints, reads available car textures, and supports rotate/zoom camera controls.
- Reversible .nct / .gui and .bin / .xml conversion using the upstream embedded RR3 RC4 table and key material.
- The separate RR3 game-text cipher for `gametext.txt` and `text_<language>.txt`.
- An editable-text data editor for supported RR3 `.sounddef`, `.evt`, table and text files, rebuilt by the upstream C++ serializer.
- Storage Access Framework file/folder selection plus optional `su` access to locate and index RR3's private `.depot` folder on rooted devices; private calibration-key storage and persistent pre-write save backups.
- A searchable RR3 `.depot` browser that lists supported non-texture/non-model files, with raw export, RR3 `.z` / frame-container unwrapping, NCT/GUI transforms, game-text decoding, supported text-data editing, and PCM/float/IMA-ADPCM WEM plus GNSU-to-WAV conversion.

The remaining RR3 workflows are being ported in stages: structured car/career editing, embedded bank splitting, Wwise Vorbis decoding (which needs vgmstream), and supported mod workflows where they do not depend on the omitted 3D or texture features.

## Engine and keys

The upstream C++17 engine is kept as a Git submodule at `third_party/Monkey-Tool`, so the Android app can reuse its format readers instead of maintaining a divergent copy.

The upstream RR3 NCT/GUI decoder includes its RC4 initialization table and key material in `src/nct_rc4.inc`. This is separate from the Save Editor's calibration values: hidden save fields such as R$ and Gold are calibrated against values currently displayed by the game and stored locally on the device.

## Android approach

- Kotlin for the Android UI and Storage Access Framework integration.
- C++17 via the Android NDK for the reused parsing and save-format code.
- JNI for the Kotlin/native boundary.
- User-selected document trees for game data and save locations; no hard-coded private storage path.

## Build

Open this repository in Android Studio (JDK 17, Android SDK 36, NDK 28.2.13676358 and CMake 3.22.1), or run:

```sh
git clone --recurse-submodules https://github.com/SF12-YT/Android-RR3-Tool.git
cd Android-RR3-Tool
gradle assembleDebug
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

### Release APK signing

Release signing is optional; the debug build continues to use its separate CI debug key. Never commit a keystore or signing passwords to Git.

For a local signed release build, set these environment variables before running `gradle assembleRelease`:

- `RR3_RELEASE_KEYSTORE_PATH`: path to your `.jks` / `.keystore` file.
- `RR3_RELEASE_STORE_PASSWORD`: keystore password.
- `RR3_RELEASE_KEY_ALIAS`: key alias.
- `RR3_RELEASE_KEY_PASSWORD`: key password.

For GitHub Actions, add these four repository Actions secrets under **Settings → Secrets and variables → Actions**:

- `RR3_RELEASE_KEYSTORE_BASE64`: the keystore file encoded as one Base64 string.
- `RR3_RELEASE_STORE_PASSWORD`
- `RR3_RELEASE_KEY_ALIAS`
- `RR3_RELEASE_KEY_PASSWORD`

Encode the keystore without changing it (for example, on macOS/Linux use `base64 -w 0 my-release-key.jks`; on PowerShell use `[Convert]::ToBase64String([IO.File]::ReadAllBytes("my-release-key.jks"))`). Copy the resulting Base64 text into the first secret. Keep a secure offline backup of the keystore; losing it can prevent future updates from being signed with the same app identity.

To build it, open **Actions → Android build → Run workflow**, set `build_signed_release` to `true`, and run the workflow. The workflow decodes the secret keystore into the temporary runner directory, builds `app-release.apk`, verifies its signature and alignment, and uploads it as the `rr3-signed-release-apk` artifact. It does not print the key or passwords in the logs. The signed release artifact is separate from the debug APK and preview prerelease.

For a private preview release, open **Actions → Android build → Run workflow**, set `publish_preview` to `true`, and run it. The workflow attaches the APK to a prerelease. Normal pushes only compile the APK; they do not publish a release. A one-off push commit whose message contains `[publish-apk]` also publishes that build as a prerelease, without using GitHub Actions artifact storage.

## Upstream and licences

Monkey Tool is Copyright (c) 2026 GM25 and is distributed under the MIT License. See [LICENSE-MONKEYTOOL](LICENSE-MONKEYTOOL) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md). Third-party code retains its original licence terms.

This is an unofficial community tool. It is not affiliated with or endorsed by Electronic Arts or Firemonkeys. Use it only with game files and saves you are entitled to access. Editing online-game data may violate the game's terms or risk account/save integrity.


### Latest Android preview work

- Large `.nct` files are decoded through a persistent native RC4 stream in 512 KiB chunks and written to a cache file, avoiding a full-size Java input/output array.
- The Career Inspector uses the same streaming decode path and passes a decoded temporary file to the native career reader.
- `events.dat` has a disk-backed editable text workflow: series, tier and event fields are exported to a temporary `.txt`, then rebuilt with the native RRCE writer while opaque original data remains intact; `.dat.nct` inputs are re-encoded on export.
- A Track Inspector reads RR3 `Tracks/data/*.bin.nct` records, including track ID, display name, folder, layout, time and country.
- The native startup status checks that the chunked RC4 implementation matches the upstream full-buffer NCT decoder across varied chunk boundaries.
