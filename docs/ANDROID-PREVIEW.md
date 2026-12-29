# FrameDial Android preview

## Next milestone and acceptance test

Check frame selection against known timestamps in variable-rate clips. Preserve orientation and compare exported pixels with the preview.

## Build verification

Use the Verify Android preview run for the exact commit under test. Extract android-preview, run `sha256sum -c SHA256SUMS` inside it and confirm the application ID and version in the badging report. Install on a clean test device. Preview keys may differ between builds. Preserve existing user data and use the original signing identity for an upgrade test before release.
