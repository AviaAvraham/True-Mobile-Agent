# PR template

## What

<!-- One paragraph: what changed and why. -->

Closes #

## How verified

- [ ] `cd android && ./gradlew testDebugUnitTest lintDebug` clean (Windows: `.\gradlew.bat ...`; two known `MissingPermission` lint errors in `PlatformFacade.kt` are expected)
- [ ] Instrumentation suite: `docs/testing.md` (device/emulator run, or CI emulator lanes)
- [ ] Device smoke: APK built, installed, feature exercised on a phone (say which provider/model and what you saw)

## Notes

<!-- Breaking changes, follow-ups, known gaps. Delete if empty. -->

## Screenshots / recordings

<!-- UI changes: before/after. Delete if none. -->
