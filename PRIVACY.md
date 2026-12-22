# Privacy Policy

**Last updated:** December 22, 2026

Supertonic TTS is an open-source, on-device text-to-speech application. This service is provided by the developer at no cost and is intended for use as is.

This page is used to inform users regarding the policies with the collection, use, and disclosure of Personal Information if anyone decides to use the Service.

## Information Collection and Use

TeraTTS keeps reading positions, saved quotes and notes, listening statistics and up to 30 recent jumps per book in the app's local storage.

Reading position sync is off by default. If you select a shared folder for sync, the app writes a JSON file containing book identifiers, chapter numbers, positions, timestamps and excerpts of up to 80 characters from the text. The file name includes a random identifier for this installation. Anyone with access to that folder may read the files. Use a private folder. Disabling sync stops future exchanges and leaves existing files in the folder.

Automatic copy (Android 10 and later) is off until you turn it on. When on, the app writes a JSON file to Download/TeraTTS at most once a day and keeps the last three. The file contains reading positions with short excerpts, quotes, notes, voice settings of books, stresses, your dictionary, listening statistics and reading filters as plain text. Other apps with access to files may read it. The files stay when the app is removed.

*   **Offline Processing:** Local speech synthesis uses ONNX Runtime and a native Rust core. Optional export, backup and sync can transfer data off the device when you use them.
*   **Permissions:** The app requests certain permissions strictly for core functionality:
    *   **Internet:** Used for downloading additional models (if applicable) and standard Android library updates.
    *   **Storage (READ_EXTERNAL_STORAGE):** Used to read ebook files or documents for text extraction.
    *   **Foreground Service:** Used to allow continuous audio playback while the app is in the background or when the screen is off.
    *   **Wake Lock:** Ensures the device doesn't sleep during synthesis or playback.
*   **No Tracking:** We do not use any third-party analytics, tracking SDKs, or advertising libraries.

## Changes to This Privacy Policy

I may update our Privacy Policy from time to time. You are advised to review this page periodically for any changes. Any changes will be posted on this page and are effective immediately.

## Contact Us

If you have any questions or suggestions about this Privacy Policy, please contact:

**Email:** dev.brahmadeo@gmail.com
