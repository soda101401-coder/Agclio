# Kyant Backdrop 2.0.2 (Android)

Source: [Kyant0/AndroidLiquidGlass, tag 2.0.2](https://github.com/Kyant0/AndroidLiquidGlass/tree/e09a0cb02de6d566c9de0070fcd3329d759ea005/backdrop).
[Apache-2.0 license](../../core-designsystem/src/main/assets/licenses/Kyant-Backdrop.txt) is shipped in the app's assets.

The 34 Kotlin files under `src/{commonMain,androidMain}/kotlin` come from
`backdrop/src` at this commit. Agclio adds `LayerBackdrop.inScreenSpace()` to sample
the same capture from a separate Compose window. The build script uses one Android
target, the project's SDK/Compose BOM, and no publication.
Do not also add the published Backdrop artifact. Kyant Shapes remains a Maven dependency.

On update, compare both source sets against the pinned upstream tree, review its
dependencies and license, then run `./gradlew :kyant-backdrop:compileAndroidMain :app:checkReleaseAarMetadata :app:compileReleaseKotlin`.
Check frosted edges, asymmetric highlights and pressed capsules on device.
