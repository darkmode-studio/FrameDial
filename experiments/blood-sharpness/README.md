# FrameDial Blood-Lab experiment

This isolated branch starts at FrameDial 2.5.0. It rebuilds **our** Blood-Lab fork at
`fd1735f5ce4f379fc3f051f08945f0b81eda70b3` with a SHA-256-verified upstream
0.0.30 seed, then uses that binary and the fork's standard library source.

- The Blood scorer implements the same ARGB luminance and sampled Sobel mean as the actual Rust scorer. The host benchmark compiles the original Rust source directly, exercises valid/clamped/tiny/invalid cases, and rejects any bitwise score discrepancy or Blood trap. Seven alternating trials are reported, not cherry-picked; Rayon has four threads on the GitHub runner.
- The ARM64 preview installs independently as **FrameDial Blood Lab** (Android 9+).
  In the tone panel tap **Compare Blood / Rust**, then scan a video.
  It reports the average scorer call time including equivalent JNI copies,
  mismatch and failure counts. Comparison is off by default, and even when enabled
  Rust's score remains authoritative. This avoids silently changing frame selection.
- Other image-processing functions, UI, codecs and export remain the existing implementation.
- APK inspection checks both native scorer libraries, JNI wrapper, debug certificate,
  separate package ID and license notices. CI does not publish a release or use production
  signing secrets. Host measurements are not phone measurements. APK native-library
  sizes are inventory, not a claimed savings. Real-device speed, peak memory,
  export and compatibility still require testing on the Redmi Note 12 5G.

Open the experiment workflow under Actions for logs and the unsigned-for-production debug
APK artifact. Do not merge this branch until results justify it.
