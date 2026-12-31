# Third-party notices

This file records third-party code embedded in or directly adapted into Agclio, along with historical project acknowledgements.

## Historical acknowledgement

Agclio’s earlier Android implementation originated from [AntiGem](https://github.com/antigem/antigem). The Rust branch has been substantially reworked and is maintained independently; AntiGem is not presented as its current upstream project or runtime dependency. We thank the earlier contributors. Existing copyright and license notices for any retained or adapted portions remain applicable; the repository continues to include its [GPL-3.0 license](../LICENSE).

## Icon assets

The Lobe Icons and Simple Icons license texts remain available in [lobe-icons/LICENSE](lobe-icons/LICENSE) and [simple-icons/LICENSE.md](simple-icons/LICENSE.md), with the Simple Icons [notice](simple-icons/NOTICE.md).

## Kyant0 AndroidLiquidGlass (Backdrop)

The `:kyant-backdrop` module under `third_party/backdrop/` embeds `backdrop/src` from [Kyant0/AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass/tree/e09a0cb02de6d566c9de0070fcd3329d759ea005/backdrop) (`2.0.2`), licensed under the Apache License 2.0. See [third_party/backdrop/README.md](backdrop/README.md) and the packaged license copy at `core-designsystem/src/main/assets/licenses/Kyant-Backdrop.txt`.

## Prism UI popup fluid choreography

Agclio’s `PopupFluidMotion.kt` adapts the two-body popup motion model from [chen08209/prism_ui](https://github.com/chen08209/prism_ui), specifically `lib/popup.dart`, `lib/motion.dart` and `lib/goo.dart` at commit `c661c8040033daac613f12e8bedae0f4d061e69f`, pinned by FlClash at `d488ab617865816df06690b39a98f5a14c9b7f46`. Copyright belongs to the respective upstream contributors. The adapted code is distributed under the GNU General Public License version 3; see [LICENSE](../LICENSE) and [the upstream license](https://github.com/chen08209/prism_ui/blob/c661c8040033daac613f12e8bedae0f4d061e69f/LICENSE).

## Telegram iOS LiquidLensFlex

Agclio’s `LiquidLensFlex.kt` adapts the velocity/acceleration flex integrator from [TelegramMessenger/Telegram-iOS](https://github.com/TelegramMessenger/Telegram-iOS/blob/4334a025cfdfcbf10ed5d98d5f07914797e7c19f/submodules/TelegramUI/Components/LiquidLens/Sources/LiquidLensFlex.swift) (`LiquidLensFlex.swift` at commit `4334a025cfdfcbf10ed5d98d5f07914797e7c19f`). Copyright belongs to the respective upstream contributors. The upstream file is licensed under the GNU General Public License version 2 or later, and the adapted Kotlin implementation is distributed under GPL-3.0; see [LICENSE](../LICENSE).
