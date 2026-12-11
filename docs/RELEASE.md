# Release & signing

Debug APKs are built by CI on every push (artifact `hamsafar-debug-apk`). Release builds are signed
and published from git tags.

## One-time: create the upload keystore (on your machine, never in CI)

```bash
keytool -genkeypair -v -keystore hamsafar-release.jks -alias hamsafar \
  -keyalg RSA -keysize 4096 -validity 10000
```

Back up `hamsafar-release.jks` and the passwords somewhere safe. Losing the keystore means you can
never update the app in place again.

## One-time: add GitHub Actions secrets

Repo → Settings → Secrets and variables → Actions → New repository secret:

- `ANDROID_KEYSTORE_BASE64` — the whole keystore, base64-encoded:
  `base64 -w0 hamsafar-release.jks`
- `KEYSTORE_PASSWORD` — keystore password
- `KEY_ALIAS` — `hamsafar`
- `KEY_PASSWORD` — must equal `KEYSTORE_PASSWORD` for PKCS12 keystores
  (`keytool -genkeypair` ignores `-keypass` for PKCS12 and encrypts the key with the
  store password; a different `KEY_PASSWORD` fails with
  `Get Key failed: Given final block not properly padded`)

Never commit the keystore, its base64, or the passwords. `.gitignore` already blocks `*.jks`,
`*.keystore`, `*.apk`.

## Cut a release

```bash
# bump versionCode/versionName in app/build.gradle.kts, commit, push
git tag v0.2.0
git push origin v0.2.0
```

The `Release` workflow (`.github/workflows/release.yml`) then:

1. decodes `ANDROID_KEYSTORE_BASE64` to a temp keystore,
2. runs `:app:assembleRelease` with the signing config injected via env vars,
3. verifies the APK is signed (`apksigner verify`),
4. creates a GitHub Release named after the tag with `hamsafar-<tag>-release.apk` attached.

If the secrets are missing the workflow fails before building — it never publishes an unsigned APK.

## How signing is wired

`app/build.gradle.kts` reads the four env vars at configuration time; when `ANDROID_KEYSTORE_BASE64`
is absent (local dev, normal CI pushes) no signing config is created and `assembleRelease` stays
unsigned. The keystore file is materialized by the workflow, not stored in the repo.

## Manual dry run

Actions → Release → Run workflow (choose the `main` branch) performs the same build without creating
a release; download the APK from the run's artifacts.
