# Aedex — experimental development branch

This branch of [devAGMi/extensions-source](https://github.com/devAGMi/extensions-source) is trimmed for local Android Studio development of Aedex only. It is based on [Keiyoushi extensions-source](https://github.com/keiyoushi/extensions-source); the original project documentation and license are retained.

## Build

Open the repository root in Android Studio, sync Gradle, and build the Aedex module.

Windows:

```powershell
.\gradlew.bat :src:es:aedex:assembleDebug
```

Linux/macOS:

```bash
./gradlew :src:es:aedex:assembleDebug
```

To compile and install on a connected Android device, use `:src:es:aedex:installDebug` instead. See [CONTRIBUTING.md](CONTRIBUTING.md) for the upstream development guide.

## Retained modules

- `src/es/aedex`
- `lib-multisrc/catharsis`
- `lib/cronet` and `lib/cronetruntime`
- `core`, `compiler`, and `lint-rules`

The shared manifest, ProGuard rules, Gradle wrapper and build logic remain unchanged. Upstream release/publishing workflows are not included in this local development branch.

## Restore additional modules

The complete repository remains on `main`. For example:

```bash
git fetch origin main
git restore --source=origin/main -- src/es/olympus/
```

Add the restored module and all its dependencies to `settings.gradle.kts` before syncing. Avoid merging the entire main branch solely to restore an individual module.

## License

See [LICENSE](LICENSE).
