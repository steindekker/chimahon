<div align="center">

<img width="160" height="160" src="./app/src/main/res/drawable/chimahon.png" alt="chimahon-fold8 icon" />
<h1 align="center">chimahon-fold8</h1>

**A [Chimahon](https://github.com/Chimahon/chimahon) fork with on-device image upscaling and OCR tuned for the Galaxy Z Fold 8.**

[![Upstream](https://img.shields.io/badge/Upstream-Chimahon%2Fchimahon-27303D?logo=github&style=flat)](https://github.com/Chimahon/chimahon)
[![License](https://img.shields.io/badge/License-GPLv3-blue?style=flat)](./LICENSE)

</div>

---

## ⚡ On-Device Image Upscaler

**HoshiKanji 2x (v5.1 Pro)** is a custom-trained **18.6M fused WaveRep-PLK** model compiled for the Fold 8 Hexagon NPU (`QNN v81`). Enabled by default, it removes JPEG artifacts and restores native-digital kanji, furigana, and halftones while staying faithful to the original scan:

- **~326 ms/page** on Fold 8 Hexagon NPU
- **Custom-trained (36k steps)** for Japanese manga kanji, tiny furigana, and clean screentones
- **1.26% bubble halo** — speckle-free speech bubbles and crisp ink lines; color pages auto-route to Real-ESRGAN Anime v3

<p align="center">
  <img src="./.github/readme-images/upscaler-compare.png" alt="Original vs HoshiKanji 2x (Fold 8 NPU) comparison" width="100%" />
</p>

## 🎴 Hoshi Omakase Mining

By default, chimahon-fold8 keeps stock Chimahon's Anki settings untouched. Enable **Hoshi Omakase Setup** in **More → Settings → Anki** (or from the Dictionary tab when no dictionaries are imported) for a one-tap Japanese mining workflow:

- Installs starter Japanese dictionaries, offline word audio, the Hoshi enrichment pack, and the on-device sentence pitch model.
- Creates the **Hoshi** Anki note type—producing cards with pitch-marked sentences, pitch accent graphs, monolingual + English definitions, example sentences, audio, and the manga page automatically.

<p align="center">
  <img src="./.github/readme-images/hoshi-mining-flow.png" alt="Tap and mine on Fold 8 to resulting Hoshi Anki card" width="100%" />
</p>

## ✨ Custom Features

- **Image Upscaler** — HoshiKanji 2x (Fold 8 NPU / Host GPU) + IllustrationJaNai 2x (Vulkan fallback). *Enabled by default · Reader → Settings → General → Image upscaler.*
- **Hayai OCR v2.7** — Runs on 2x upscaled pages for cleaner kanji/furigana recognition. *More → Settings → OCR → Hayai OCR.*
- **Desktop / Waydroid (144Hz)** — Host GPU offload, off-UI-thread `HARDWARE` bitmap swaps, AnkiConnect bridge, Shift-hover OCR, scroll zoom, and `Z` hover-pan. *Automatic on x86.*
- **Archive Manga** — Archive finished or backlog series out of your main library with long-press reveal. *Long-press entry → Archive.*

## 📥 Download

Get the latest APK from [Releases](https://github.com/steindekker/chimahon/releases/latest) or build with `./gradlew :app:assembleRelease`.

*GPLv3 · Built on [Chimahon](https://github.com/Chimahon/chimahon), [Komikku](https://github.com/komikku-app/komikku), and [Mihon](https://github.com/mihonapp/mihon).*
