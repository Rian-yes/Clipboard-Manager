## Clipboard Manager v1.2.1

### What's Changed
- **Improved LSPosed hook detection:** Added `XposedServiceHelper` integration (`libxposed:service:101.0.0`) to detect whether the module is enabled in LSPosed Manager even when the app itself is not in scope.
- **Immediate post-reboot detection:** Probing `system_server` on app startup and resume (`pingHook` / `checkHookStatus`) instead of waiting for the first clipboard copy event.
- **Clearer status states:** Distinguishes between **Active**, **Enabled (reboot required)**, and **Not enabled** in Settings, and removed the legacy `onPackageLoaded` self-hook.

---

## Clipboard Manager v1.2.0

Initial Release of Clipboard manager apk

### Requirements
- Android 10.0 (API 29) or higher
- **Shizuku** (Wireless Debugging / ADB / Root) **or** **LSPosed** (enable module with `system` and `nocom.rian.clipboardmanager` scopes)

### Feedback
Any feedback is welcomed and for any issues found report those in the issues section.
