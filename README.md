# Smodr

[![Android CI](https://github.com/cascadiacollections/smodr/actions/workflows/android.yml/badge.svg)](https://github.com/cascadiacollections/smodr/actions/workflows/android.yml)

Android podcast player for SModcast shows, built with Kotlin and AndroidX.

[<img src="https://play.google.com/intl/en_us/badges/images/generic/en_badge_web_generic.png"
      alt="Get it on Google Play"
      height="70">](https://play.google.com/store/apps/details?id=com.kevintcoughlin.smodr&pcampaignid=web_share)

## Modules

- `:Smodr` — Android application (`com.kevintcoughlin.smodr`)
- `:common-android` — shared Android library code
- `docs/` — project site and privacy policy

## Requirements

- JDK 17 (Eclipse Temurin configured via Gradle toolchain)
- Android SDK with API 37 (`compileSdk 37`, `targetSdk 36`, `minSdk 33`)
- Gradle wrapper (`./gradlew`, AGP 9.5.3, Kotlin 2.5.0)

## Building and testing

```sh
./gradlew assembleDebug
./gradlew testDebugUnitTest
./gradlew lint
```

Release builds enable R8 minification and resource shrinking.

## License

MIT — see [LICENSE](LICENSE). See [TRADEMARK.md](TRADEMARK.md) for trademark notices.
