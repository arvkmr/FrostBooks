# Release build

Use Google Play App Signing and keep the upload keystore outside this repository.
Configure these values as CI environment variables or protected Gradle properties:

- `FROSTBOOKS_UPLOAD_STORE_FILE` — absolute path to the upload keystore
- `FROSTBOOKS_UPLOAD_STORE_PASSWORD`
- `FROSTBOOKS_UPLOAD_KEY_ALIAS`
- `FROSTBOOKS_UPLOAD_KEY_PASSWORD`

`versionCode` and `versionName` are set in `app/build.gradle`. Bump `versionCode`
there before every upload — the build does not read `-PVERSION_CODE`/`-PVERSION_NAME`,
so passing them has no effect and Play will reject a duplicate version code.

```shell
./gradlew :app:bundleRelease
```

A `verifyReleaseSigning` task exists but is **not currently wired** to
`assembleRelease`/`bundleRelease` (the `dependsOn` block in `app/build.gradle` is
commented out), so an unsigned artifact will build without complaint. Check that the
output is signed before uploading, or re-enable that wiring.

Archive the matching files from `app/build/outputs/mapping/release/` and
`app/build/outputs/native-debug-symbols/release/` for every published version.

## Model assets

TTS models and voice sources are pinned by commit and content hash in
`PocketTtsAssetManifest.kt`. After publishing a new revision of the HuggingFace model
repository, regenerate it and commit the result:

```shell
python3 tools/regenerate_pocket_tts_manifest.py
```

## Database changes

Room schemas are exported to `app/schemas/`. Commit each new schema. Before a
database version bump, add and test a migration from the currently published
version; do not restore destructive migration fallback in a release build.

## Native packaging

The app ships PocketTTS for armeabi-v7a, arm64-v8a and x86_64. Keep the app ABI
filters, PocketTTS filters, and extracted ONNX Runtime ABIs in sync. 32-bit x86 is
deliberately excluded: no Play device ships it, and it was 35 MB of native payload.
The QNN runtime is excluded because the engine selects XNNPACK exclusively.
