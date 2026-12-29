# Dialer

Android dialer application, version 3.7. Release APKs are built for **ARM64 only** (`arm64-v8a`).

## Build

```sh
gradle :app:assembleRelease
```

The release build uses the existing project signing key, supplied to GitHub Actions as encrypted repository secrets. The keystore itself is intentionally excluded from Git. The workflow requires these repository secrets: `SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, and `SIGNING_KEY_PASSWORD`.

Push a tag beginning with `v` (for example, `v3.7`) to build the ARM64 APK and publish it as a GitHub Release. The workflow can also be started manually from a tag.
