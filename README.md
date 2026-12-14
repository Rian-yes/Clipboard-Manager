# Clipboard Manager

A modern, context-aware clipboard manager for Android 10 and above. By leveraging **Shizuku** or an **LSPosed (Xposed) system-server hook**, this application securely bypasses background clipboard access limitations introduced in modern Android versions, providing reliable background monitoring, comprehensive metadata capture, automated clip organization, and quick-access overlay tools.

---

## 🚀 Key Features

* **Background Monitoring via Shizuku or LSPosed Hook:** Seamlessly monitors clipboard changes in the background either by communicating with Android system services via Shizuku shell-level IPC (no root required) or by hooking directly into `system_server` via an **LSPosed** (`libxposed`) module.
* **Context-Aware Metadata Harvesting:** Records rich origin telemetry for every clip—including source app identity, window labels, activity names, user profiles, and previous foreground app context to trace copy-paste workflows.
* **Text & Media Support:** Captures standard text snippets as well as images, storing image binaries securely with automated deduplication.
* **Automation Rules Engine:** Automatically tags, labels, pins, favorites, or flags incoming clips as sensitive based on customizable condition matchers (app package, app name, window title, previous app context, content type, and regex patterns).
* **Floating Overlay Window:** Provides a draggable, quick-access floating button and overlay window to search, copy, pin, or edit clips directly over any active app.
* **Advanced Developer & Power Tools:**
  * *SQL Console:* An interactive pane to execute raw SQLite queries directly on the local database.
  * *Intent Sender:* Broadcasts newly captured or updated clips as custom intents to external automation apps and services.
  * *Automation Rules UI:* An intuitive editor to manage if-then processing rules.
* **Multi-User & Work Profile Awareness:** Identifies and distinguishes clips originating from secondary user accounts, cloned apps, or managed work profiles.
* **Backup & Restore:** Exports and imports complete database records, image assets, automation rules, and preferences as compressed `.zip` archives via Android's Storage Access Framework (SAF).
* **Granular Privacy & Retention:** Supports blacklisted/excluded applications, auto-sensitive application rules, selectable metadata logging and display toggles, auto-deletion after a set number of days, and maximum clip count caps.
* **Quick Settings Tile:** Easily toggle clipboard monitoring on and off directly from the Android Quick Settings shade.

---

## 📋 Clipboard Capture & Metadata Engine

The core capture mechanism runs continuously inside a background foreground service. Below is a detailed breakdown of how clips and their associated context are processed:

### 1. Dual Capture Backends: Shizuku IPC & LSPosed System Hook
Starting in Android 10, standard applications are restricted from reading clipboard data while running in the background. This application supports two methods to bypass that restriction:
* **Shizuku (Shell-Level IPC):** Interfaces with system clipboard services via Shizuku shell privileges, ensuring reliable, low-latency clip detection without needing root access.
* **LSPosed Hook (`system_server`):** An integrated `libxposed` module (`hook/Entry.kt` & `hook/LsposedBridge.kt`) that hooks into the Android system server (`system` scope) to intercept clipboard updates directly at the system service level and relay them to the app, with a self-hook on `nocom.rian.clipboardmanager` to report module activation status.

### 2. Supported Clip Types
* **Text Clips:** Captures plain text, formatted strings, and URLs.
* **Image Clips:** Extracts and saves image payloads into dedicated app storage, associating the record with the generated file path.

### 3. Metadata Captured Per Clip
Every captured clip can record a comprehensive set of origin and environmental metadata:
* **Source App Name:** Human-readable display label of the application where the copy occurred.
* **Source Package Name:** Unique package identifier of the source application.
* **Source Window & Activity Label:** The specific window title and foreground activity name active at the moment of capture.
* **Previous Foreground App Context:** The app name, package name, window label, and activity name of the app used immediately *before* the source app (allowing users to trace copy-paste origins across app switches).
* **User & Profile ID:** The Android User ID (e.g., primary user `0`, work profile, or secondary user) associated with the clip source.
* **Timestamp & Date:** Exact system time and formatted calendar date of capture.
* **MIME Type:** Classification of content (e.g., `text/plain`, `image/png`, `image/jpeg`).
* **Image Hash:** Cryptographic content hash computed from image binaries, used for content-based deduplication and asset integrity.

### 4. Duplicate Detection & Rapid Filtering
To prevent clutter from rapid double-copies or repeated system broadcasts, the service checks incoming content and image hashes against recent entries, refreshing existing timestamps or ignoring duplicate events within a short debounce window.

### 5. Privacy, Exclusion & Sensitive Data Handling
* **Excluded Apps List:** Applications added to the exclusion list are completely skipped during capture.
* **Auto-Sensitive Apps:** Clips originating from designated sensitive apps (e.g., password managers, banking apps) are automatically flagged as sensitive, hiding their content behind a tap-to-reveal barrier.
* **System Sensitivity Flags:** Honors Android's native sensitive content flags provided by source applications.
* **Configurable Field Logging:** Users can selectively disable logging for specific metadata fields (such as window titles or previous app context) to suit their privacy preferences.
* **Lock-Screen Awareness:** If a clip event occurs while the device is locked, clipboard reading is safely deferred until the device is unlocked by the user.

---

## 🛠️ Architecture & Component Breakdown

### 1. Application Core & Lifecycle
* **`MainApplication.kt`**: Handles top-level application initialization, initializes Shizuku multi-process support, and configures runtime environments.
* **`BootReceiver.kt`**: Listens for device boot completion broadcasts to automatically launch clipboard monitoring when enabled in settings.
* **`PermissionActivity.kt`**: Centralized onboarding screen to check and request Shizuku binder authorization, notification permissions, overlay draw permissions, and battery optimization exclusions.

### 2. Background Services, Overlay & LSPosed Hook
* **`hook/` (`Entry.kt`, `LsposedBridge.kt`, `Common.kt`)**: Integrated LSPosed (`libxposed`) module that hooks `system_server` to capture clipboard events and self-hooks `LsposedBridge.isModuleActive()` to report active status to `ClipboardService`.
* **`ClipboardService.kt`**: The primary foreground service that listens for system clipboard change events, extracts clip contents and context metadata, enforces deduplication and retention rules, evaluates automation triggers, and optionally broadcasts outbound intents.
* **`OverlayWindowManager.kt`**: Manages the floating quick-access trigger button on top of other apps, handling touch interactions, drag-and-snap animations, and dismiss drop zones.
* **`ClipboardTileService.kt`**: Quick Settings tile implementation allowing users to toggle clipboard monitoring directly from the system shade with real-time state synchronization.

### 3. UI & Reactive Presentation Layer
* **`MainActivity.kt`**: The main user interface providing a searchable, filterable clip list with swipe-to-delete, multi-selection batch operations, manual clip entry, and navigation to settings and advanced tools.
* **`OverlayActivity.kt`**: A compact, floating dialog interface launched from the overlay trigger button, enabling quick searching, copying, pinning, and editing of clips without switching away from the active app.
* **`ClipboardViewModel.kt`**: Exposes reactive data streams for clip filtering (by content type, favorites, pinned status, sensitive status, labels), live field-specific search queries, sorting preferences, multi-selection state, and file cleanup routines.
* **`ClipboardAdapter.kt`**: High-performance `ListAdapter` supporting expandable metadata telemetry panels, sensitive content masking, quick copy/share actions, and dynamic field visibility toggles.
* **`EditClipActivity.kt` & `EditClipViewModel.kt`**: Dedicated editing interface to inspect and modify clip text, labels, sensitive flags, pinned status, and associated metadata.

### 4. Advanced Management & Storage
* **`AdvancedActivity.kt`**: Multi-tab management workspace hosting:
  1. *Automation Rules:* Visual rule builder to create, edit, reorder, and toggle conditional rules.
  2. *Intent Sender:* Broadcast configuration to relay clip data to external tools and task automation workflows.
  3. *SQL Console:* Query interface for executing custom SQLite queries directly against the Room database with results table rendering.
* **`SettingsActivity.kt`**: Comprehensive configuration center for service monitoring toggles, floating overlay settings, clip retention limits (auto-delete and clip cap), display and logging field visibility, multi-user app pickers for exclusions and sensitive flags, and backup operations.
* **`BackupManager.kt`**: Streaming backup and restore engine that packages database records, referenced media assets, automation rules, preferences, and an integrity manifest into standard `.zip` archives.
* **`AutomationRule.kt`**: Defines data models, serialization routines, and rule matching logic for automation workflows.
* **`db/` (`AppDatabase.kt`, `ClipboardItem.kt`, `ClipboardRepository.kt`, `ClipboardDao.kt`, `Migrations.kt`)**: Room database layer providing transactional persistence, schema migrations, and structured queries.

---

## 📋 Setup & Requirements

1. **Android Version:** Android 10.0 (API 29) or higher.
2. **Capture Backend (choose one):**
   * **Shizuku Setup (No Root):** A working instance of [Shizuku](https://shizuku.rikka.app/) on the target device, activated via Wireless Debugging, ADB, or Root.
   * **LSPosed Setup (Root / Zygisk):** [LSPosed](https://github.com/LSPosed/LSPosed) installed on the device. Enable the **Clipboard Manager** module in LSPosed Manager with the **`system`** (System Framework) and **`nocom.rian.clipboardmanager`** scopes enabled, then reboot.
3. **Permissions:**
   * **Shizuku Service Access** *(if using Shizuku)*: Requested at runtime to interact with system clipboard and activity services.
   * **Post Notifications:** Required to maintain the foreground monitoring service and show clip capture status.
   * **Display Over Other Apps (Overlay):** Required if using the floating quick-access trigger and overlay dialog.
   * **Battery Optimization Exclusion (Recommended):** Prevents the Android system from terminating the background service during deep sleep.
