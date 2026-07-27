# Release build

Use Google Play App Signing and keep the upload keystore outside this repository.
Configure these values as CI environment variables or protected Gradle properties:

- `FROSTBOOKS_UPLOAD_STORE_FILE` — absolute path to the upload keystore
- `FROSTBOOKS_UPLOAD_STORE_PASSWORD`
- `FROSTBOOKS_UPLOAD_KEY_ALIAS`
- `FROSTBOOKS_UPLOAD_KEY_PASSWORD`

Set an unused Play version code and the public version name when building:

```shell
./gradlew :app:bundleRelease -PVERSION_CODE=1 -PVERSION_NAME=1.0
```

`bundleRelease` and `assembleRelease` fail when signing is missing. For local
artifact inspection only, bypass that check with `-PallowUnsignedRelease=true`;
never upload an artifact produced with that flag.

Archive the matching files from `app/build/outputs/mapping/release/` and
`app/build/outputs/native-debug-symbols/release/` for every published version.

## Database changes

Room schemas are exported to `app/schemas/`. Commit each new schema. Before a
database version bump, add and test a migration from the currently published
version; do not restore destructive migration fallback in a release build.

## Native packaging

The app ships PocketTTS for armeabi-v7a, arm64-v8a, x86, and x86_64. Keep the
app ABI filters, PocketTTS filters, and extracted ONNX Runtime ABIs in sync.
The QNN runtime is excluded because the engine selects XNNPACK exclusively.
