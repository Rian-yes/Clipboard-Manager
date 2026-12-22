## Clipboard Manager v1.3.1

### What's Changed
- **Lazy loading for large databases (12,000+ clips):** Migrated list loading to Room + Jetpack Paging 3 (`@RawQuery`) with unbounded in-memory summary caching and bidirectional fast-scroll viewport recovery.
- **Truncated summary projection (`ClipboardSummary`):** List rows load a 500-character preview to stay well under SQLite's `CursorWindow` limit; full clip text is fetched on demand for expand, copy, share, edit, and safe Undo restore.
- **Fast full-text search (SQLite FTS4):** Added `clipboardmanager_fts` (`unicode61`) indexing all 10 searchable fields with automatic Room sync triggers, sanitized prefix matching, and `LIKE` fallback for symbol-only queries.
- **SQLite indexes & v5 → v6 migration:** Added 5 secondary indexes (`idx_clips_pinned_timestamp`, `idx_clips_timestamp`, `idx_clips_favorite`, `idx_clips_sensitive`, `idx_clips_mime_type`) and FTS4 rebuild.
- **Alphabetical sort & scrollbar bubble:** `ALPHA` now sorts text clips strictly by content (with first-letter bubbles) and image clips by date (with date bubbles); `ALPHA_APP` shows app first-letter bubbles.
- **Scroll performance:** Moved image bitmap decoding off the main thread with an `LruCache` and skipped word-count calculation on collapsed cards.

---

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
