# FrameDial v2.5.1

Offline Kotlin & Jetpack Compose video frame grabber with a **Rust native imaging & scoring core** (`framedial_core` v0.2.1, `arm64-v8a`, `rayon` + fat LTO).

## Highlights
- **Rust Pro Enhance Pipeline (`processProEnhance`)**: Parallel Brightness, Contrast, Shadows lift, Highlights recovery, Warmth/WB, Saturation, skin-safe Vibrance, edge-preserving 3×3 luma Denoise (before sharpening), and luminance-only Crisp unsharp mask — with in-place single-buffer reuse when spatial filters are inactive.
- **1-Tap Auto Enhance & Exposure Analysis (`analyzeFrameMetrics`)**: Rust luminance histogram percentiles + clipping/noise estimation power one-tap Auto grading and exposure-aware peak ranking.
- **Smart Unique Peaks (`selectUniquePeaks`)**: Combines temporal gap filtering with Rust perceptual `dHash` Hamming distance deduplication so tripod/slow-pan clips surface genuinely distinct moments.
- **Instant Cached Preview**: Decodes the preview frame once per timestamp so slider tweaks and look presets (`Orig`, `Natural`, `Crisp`, `Warm`, `Vivid`, `B&W`) re-render purely in Rust.
- **Flexible Scan & Export Options**: Choose scan density (`Fast 24`, `Std 36`, `Deep 60`), peak count (`4`, `8`, `12`, `16`), format (`PNG`, `JPG`, `WebP`), quality (`85`, `92`, `98`), and output scale (`Orig`, `1080p`, `2160p`), plus live Before/After compare.

## 2.5.1 optimization
The ARM64 release compresses native libraries for a smaller download, retains bundled offline face models and full-resolution export, and fixes preview cache and Rust geometry/percentile issues. The release workflow compares the new APK and signing certificate against the published v2.5.0 before publishing.
