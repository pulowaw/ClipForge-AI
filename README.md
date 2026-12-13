# ClipForge AI — Android build

1. Upload the file `ClipForgeAI_Android_Whisper.zip` to the root of this repository.
2. Open the **Actions** tab.
3. Select **Build ClipForge AI APK** and tap **Run workflow** (or wait for the upload-triggered run).
4. When the workflow finishes successfully, open its run and download the `ClipForgeAI-debug-apk` artifact.

**Important:** this ZIP is a starter Android WebView/Whisper.cpp scaffold, not a finished end-to-end video clipper. It still needs audio extraction, model installation/loading, and subtitle export integration before Whisper transcription works from a selected video. The Whisper model file is not bundled.
