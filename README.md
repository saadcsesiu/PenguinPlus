# Penguin Plus+ (Android Studio Project)

Penguin Plus+ is a Kotlin + Jetpack Compose Material 3 Android media downloader application supporting YouTube, Instagram, TikTok, Facebook, X (Twitter), and direct media URLs, with MediaStore Gallery saving (`Movies/Penguin Plus`, `Pictures/Penguin Plus`, `Music/Penguin Plus`) and offline persistence.

---

## Requirements (Windows PC)

- **Android Studio** (Ladybug / Meerkat or newer recommended)
- **JDK 17 or JDK 21** (Android Studio includes JetBrains Runtime; Project SDK / Gradle JDK 21 recommended)
- **Android SDK Platform 36** (automatically prompted by Android Studio on first sync if not installed)
- **Internet connection** on first Gradle Sync to download dependencies from Google Maven and Maven Central

---

## Step 1: Extract the Project

1. Extract the downloaded ZIP archive into a short folder path on Windows, for example:
   `C:\AndroidProjects\PenguinPlus`
   *(Using a short path helps avoid Windows 260-character path issues during Gradle builds.)*

---

## Step 2: Create the Local `debug.keystore` (One-Time Setup)

For security, private/generated keystore binaries and `.env` files are excluded from clean exports. The Debug build uses `debug.keystore` in the project root folder.

Open **PowerShell** inside the extracted project folder (`C:\AndroidProjects\PenguinPlus`) and run **one** of these commands:

**Option A — Decode the included public debug keystore (recommended):**
```powershell
[IO.File]::WriteAllBytes("debug.keystore", [Convert]::FromBase64String((Get-Content "debug.keystore.base64" -Raw).Trim()))
```

**Option B — Generate a fresh local debug keystore with `keytool`:**
```powershell
keytool -genkeypair -v -keystore debug.keystore -storepass android -alias androiddebugkey -keypass android -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
```

---

## Step 3: Open in Android Studio

1. Launch **Android Studio**.
2. Click **Open** (or **File → Open...**).
3. Select the extracted root folder (`C:\AndroidProjects\PenguinPlus` — the folder containing `settings.gradle.kts` and `build.gradle.kts`) and click **OK**.
4. Wait for **Gradle Sync** to complete.
   - If prompted to install Android SDK 36 or Build-Tools, accept and let Android Studio install them.
   - Verify **File → Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK** is set to **JDK 21** (or Android Studio's embedded JDK 21).

> **Optional Backend Configuration (`.env`):**
> The project already builds and runs using `.env.example` defaults. If you have your own Google Apps Script Web App URL for Pro/payment verification, copy `.env.example` to `.env` in the root folder and set `GOOGLE_APPS_SCRIPT_URL=https://...`.

---

## Step 4: Build a Debug APK

1. In Android Studio top menu, click:
   **Build → Build Bundle(s) / APK(s) → Build APK(s)**
2. When the build finishes, click **locate** in the notification popup, or open:
   `app\build\outputs\apk\debug\app-debug.apk`
3. You can copy `app-debug.apk` to your Android phone and install it, or run directly over USB (Step 5).

*(To run local unit & Robolectric tests from Android Studio Terminal, run `gradle :app:testDebugUnitTest` or use Android Studio's test runner.)*

---

## Step 5: Run Directly on Your Android Phone (USB Debugging)

1. On your Android phone, open **Settings → About phone** and tap **Build number** 7 times to enable **Developer options**.
2. Open **Settings → System → Developer options** and turn on **USB debugging**.
3. Connect your phone to your Windows PC with a USB cable and tap **Allow** on the USB debugging prompt on your phone.
4. In Android Studio, select your phone from the top device dropdown and click the green **Run ▶** button.

---

## Third-Party Notices

- Uses `io.github.junkfood02.youtubedl-android` (`library` & `ffmpeg`, **GPL-3.0**), `yt-dlp`, `FFmpeg`, `OkHttp`, `Coil`, and Jetpack Compose / AndroidX libraries.
