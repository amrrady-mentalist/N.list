# Signing N.list

Every build must be signed with the same key, otherwise Android refuses to
install it over the existing app and the only way forward is an uninstall
(which wipes the app's data).

## The key

- File: `nlist-release.keystore` (PKCS12, RSA 4096, alias `nlist`, valid until 2054)
- Certificate: CN=N.list, OU=Magic, O=amrrady-mentalist, L=Alexandria, ST=ALX, C=EG
- SHA-256 fingerprint: `6d81a249d795a5dc93c8c12699dc10d1484cc1d192a0fb03343b5a5f41896717`

The key file and its password are **not** in this repository and must never be
committed: the repository is public, and anyone holding the key could sign an
APK that installs over a real one. `.gitignore` already covers `*.keystore`,
`*.jks`, `keystore.properties` and `local.properties`.

## Where the password lives

Not here. It is held by the owner of the app (Amr) in his own storage, and in
his Instinct vault as a login entry named "N.list release keystore". The vault
cannot be read back, so his own saved copy is the one that matters: without it
the key file is useless and the next build would need a new key.

## Building locally

```bash
export NLIST_KEYSTORE=/absolute/path/nlist-release.keystore
export NLIST_KEYSTORE_PASSWORD='...'   # the keystore password
export NLIST_KEY_PASSWORD='...'        # same value
export NLIST_KEY_ALIAS=nlist
export ANDROID_HOME=/path/to/android-sdk
./scripts/build-release.sh
```

The same four values can go in `local.properties` at the repo root instead, as
`nlist.keystore`, `nlist.keystore.password`, `nlist.key.alias`,
`nlist.key.password`; `app/build.gradle.kts` reads either.

## Building in CI

`.github/workflows/build-apk.yml` builds a release APK on every push to `main`
and uploads it as an artifact. It signs with the stable key when these three
repository secrets exist (Settings -> Secrets and variables -> Actions):

| Secret | Value |
| --- | --- |
| `NLIST_KEYSTORE_BASE64` | the keystore file, base64-encoded, no line breaks |
| `NLIST_KEYSTORE_PASSWORD` | the keystore password |
| `NLIST_KEY_PASSWORD` | the key password (same value) |

```bash
base64 -w0 nlist-release.keystore   # Linux
base64 -i nlist-release.keystore | tr -d '\n'   # macOS
```

Without those secrets the workflow still builds, but signed with a throwaway
debug key, and that APK will not install over the real app.

## Before every release

Bump `versionCode` in `app/build.gradle.kts` (it must increase, or Android
refuses the update), then build and check the output:

```bash
apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
```
