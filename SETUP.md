# Setup (minSdk 26)

Dependency: `implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")`

## AndroidManifest.xml
```xml
<!-- inside <manifest> -->
<queries><package android:name="com.lemon.lvoverseas"/></queries>

<!-- inside <application> -->
<service android:name=".CapCutService" android:exported="false"
    android:permission="android.permission.BIND_ACCESSIBILITY_SERVICE">
  <intent-filter>
    <action android:name="android.accessibilityservice.AccessibilityService"/>
  </intent-filter>
  <meta-data android:name="android.accessibilityservice"
      android:resource="@xml/service_config"/>
</service>
```

## res/xml/service_config.xml
```xml
<accessibility-service xmlns:android="http://schemas.android.com/apk/res/android"
    android:accessibilityEventTypes="typeWindowStateChanged"
    android:accessibilityFeedbackType="feedbackGeneric"
    android:accessibilityFlags="flagReportViewIds"
    android:canRetrieveWindowContent="true"
    android:canPerformGestures="true"/>
```

## Run
1. Install, then enable the service under Settings > Accessibility.
2. `adb push beat.mp3 /sdcard/Android/data/com.oceanmedia.beatcut/files/`
3. Open a **copy** of your CapCut project, playhead at 0:00, and tap **Beat cut**.

## Calibrate
- Drag the timeline a known distance, note how many seconds it moved, and set `pxPerSec` = pixels / seconds. Don't zoom afterwards.
- Set `timelineY` (fraction of screen height, default 0.72) to the video track.
- Selectors and overlay steps are guesses. Check them against your CapCut version.

# AI chat version
Add inside `<manifest>`: `<uses-permission android:name="android.permission.INTERNET"/>`

Add inside `<application>`:
```xml
<activity android:name=".MainActivity" android:exported="true"
    android:theme="@android:style/Theme.Material.Light.NoActionBar"
    android:windowSoftInputMode="adjustResize">
  <intent-filter>
    <action android:name="android.intent.action.MAIN"/>
    <category android:name="android.intent.category.LAUNCHER"/>
  </intent-filter>
</activity>
```
Get a free key in Google AI Studio (aistudio.google.com). You no longer need to copy `beat.mp3` by hand.

Use: pick files, chat, tap **Make edit**. In CapCut, add the same song at 0:00, set the playhead to 0:00, tap **Beat cut**.
