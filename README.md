<div align="center">

<img src="docs/media/hero_banner.svg" alt="Sarah Voice Agent Banner" width="100%" />

<br />

<img src="https://readme-typing-svg.demolab.com?font=Fira+Code&weight=600&size=19&duration=3200&pause=900&color=C0563B&center=true&vCenter=true&width=680&height=40&lines=100%25+Offline+openWakeWord+ONNX+%22Sarah%22+Wake+Engine;Real-Time+Deepgram+STT+%2B+Fish+Audio+S2.1+Pro+TTS;Codiv+AI+(openjev-latest)+Decide+%2B+Gemini+4+Hydrogen+Pool;Universal+60fps+Dynamic+Island+%26+Shizuku+Automation" alt="Typing Animation" />

<br />

[![Android](https://img.shields.io/badge/Android-SDK%2026%E2%80%9336-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com)
[![Kotlin](https://img.shields.io/badge/Kotlin-2.x%20%2B%20Compose%20M3-7F52FF?style=for-the-badge&logo=kotlin&logoColor=white)](https://kotlinlang.org)
[![ONNX Runtime](https://img.shields.io/badge/ONNX%20Runtime-openWakeWord-005CED?style=for-the-badge&logo=onnx&logoColor=white)](https://onnxruntime.ai)
[![Shizuku](https://img.shields.io/badge/Shizuku-Rootless%20System%20Control-E07A5F?style=for-the-badge)](https://shizuku.rikka.app)

<br /><br />

[![Download Latest APK](https://img.shields.io/badge/Download%20APK-v1.2.0-C0563B?style=for-the-badge&logo=android&logoColor=white)](https://github.com/Sumit3972/sarah-voice-agent/releases/latest/download/sarah-v1.2.0-release.apk)
[![GitHub Releases](https://img.shields.io/github/v/release/Sumit3972/sarah-voice-agent?style=for-the-badge&color=292420)](https://github.com/Sumit3972/sarah-voice-agent/releases)

</div>

---

**Sarah** is an open-source, hands-free **Android AI voice & screen action companion**. It listens locally on-device for `"Sarah"` using a custom-trained **offline openWakeWord ONNX pipeline** (zero cloud traffic while idle), streams low-latency **Deepgram Nova-3 / Flux** speech-to-text, classifies intent, tools, and follow-up relevance via **Codiv AI (`openjev-latest`)** + zero-LLM local fast-paths, executes reasoning, tool loops, and Set-of-Marks vision via pooled **Google Antigravity OAuth (`gemini-4-hydrogen-sonar`)**, shows live progress in a universal **60fps Android Dynamic Island**, operates apps via **Android Accessibility + Shizuku**, and replies aloud with **Fish Audio S2.1 Pro** expressive voice synthesis.

---

<h2 align="center">✨ App Showcase & Live UI Walkthrough</h2>

<div align="center">
  <img src="docs/media/app_walkthrough.gif" width="420" alt="Sarah Android App Animated Walkthrough" />
</div>

<br />

<div align="center">
  <table width="100%">
    <tr>
      <td align="center" width="25%"><b>1 · Companion Home</b></td>
      <td align="center" width="25%"><b>2 · Live Voice Orb</b></td>
      <td align="center" width="25%"><b>3 · Offline Wake Settings</b></td>
      <td align="center" width="25%"><b>4 · System &amp; Shizuku</b></td>
    </tr>
    <tr>
      <td align="center"><img src="docs/media/screen_home.png" width="95%" alt="Sarah Home Screen" /></td>
      <td align="center"><img src="docs/media/screen_voice.png" width="95%" alt="Hands-Free Voice Mode Orb" /></td>
      <td align="center"><img src="docs/media/screen_settings.png" width="95%" alt="Companion Settings" /></td>
      <td align="center"><img src="docs/media/screen_shizuku.png" width="95%" alt="System and Shizuku Permissions" /></td>
    </tr>
    <tr>
      <td align="center"><sub>Always-on standby pill, quick actions &amp; live audio floor telemetry</sub></td>
      <td align="center"><sub>Hands-free voice orb with instant natural interruption (<code>"Stop"</code> / <code>"Wait"</code>)</sub></td>
      <td align="center"><sub>Strictly offline <code>openWakeWord</code> engine, sensitivity &amp; Obsidian Dark toggle</sub></td>
      <td align="center"><sub>Rootless Shizuku power bridge, Accessibility &amp; OTP Notification Reader</sub></td>
    </tr>
  </table>
</div>

---

## 🧠 Architecture & Voice Pipeline

```mermaid
flowchart LR
    MIC["16 kHz · 16-bit PCM Mic"] --> PIP["AudioPipeline<br/>85Hz Biquad + Silero VAD"]
    PIP --> KWS["LocalWakeWordEngine<br/>openWakeWord ONNX (mel + emb + sarah.onnx)<br/>(100% Offline Standby)"]
    KWS -- "Sarah detected" --> STT["Deepgram Realtime WS<br/>Nova-3 / Flux EN & Hinglish"]
    STT --> FP{"LocalFastPathMatcher<br/>Calls · Toggles · Apps"}
    FP -- "Unambiguous 1-shot" --> TOOLS["Android Tool Layer<br/>TelecomManager · Accessibility SoM · Shizuku · Room Memory"]
    FP -- "General / Multi-step" --> DEC["Codiv AI Decide Router<br/>openjev-latest (Tools, Thinking Tier & Chatter Gate)"]
    DEC --> AGY["Antigravity OAuth Pool<br/>Gemini 4 Hydrogen (LOW / MEDIUM / HIGH)"]
    AGY --> TOOLS
    TOOLS --> TTS["Fish Audio Live WS<br/>S2.1 Pro Expressive TTS (Lazy WS + Watchdog)"]
    TTS --> SPK["Speaker + Echo Barge-In Guard"]
```

### Key Highlights
- **100% Offline Wake Word ([LocalWakeWordEngine.kt](app/src/main/java/com/voiceagent/audio/LocalWakeWordEngine.kt)):**
  - Captures 16 kHz signed **16-bit PCM** with a 2.0 s pre-speech ring buffer (`0%` ONNX CPU while silent), then scores every 80 ms step through the custom-trained **openWakeWord ONNX** pipeline (`melspectrogram.onnx` → `embedding_model.onnx` → `sarah.onnx`) via `onnxruntime-android`, with adaptive low-voice gain and optional speaker voiceprint verification ([SpeakerVerifier.kt](app/src/main/java/com/voiceagent/audio/SpeakerVerifier.kt)).
  - **Zero cloud audio** leaves your phone until `"Sarah"` actually triggers.
- **Codiv AI Decision Router + Zero-LLM Fast-Paths ([MercuryDecideRouter.kt](app/src/main/java/com/voiceagent/llm/MercuryDecideRouter.kt), [TurnStateMachine.kt](app/src/main/java/com/voiceagent/orchestrator/TurnStateMachine.kt)):**
  - **Codiv AI (`openjev-latest`)** classifies intent bundles, `needs_vision`, thinking effort (`LOW` / `MEDIUM` / `HIGH`), dynamic progress cues, and follow-up room-chatter filtering (`addressed_to_assistant` / `is_room_chatter_or_third_party`) in one structured `/v1/decisions` call, with local keyword fallback when offline/unconfigured.
  - Common 1-shot commands — including English/Hindi voice calling (`"call to babhi"`, `"babhi ko call karo"`), app launches, toggles, volume, brightness, and stopping tasks — execute locally in `<500 ms` via `LocalFastPathMatcher` + `TelecomManager.placeCall` verification without waiting on an LLM round-trip.
- **Pooled Gemini 4 Hydrogen Reasoning & Vision ([AntigravityCodeAssistProvider.kt](app/src/main/java/com/voiceagent/llm/AntigravityCodeAssistProvider.kt), [OAuthAccountPool.kt](app/src/main/java/com/voiceagent/llm/OAuthAccountPool.kt)):**
  - Streams `gemini-4-hydrogen-sonar` across pooled Google Antigravity OAuth accounts with automatic `thinking=LOW` retry on empty SSE responses, live Hydrogen quota telemetry, and parallel headless tool execution.
- **Universal 60fps Android Dynamic Island ([CutoutGeometryResolver.kt](app/src/main/java/com/voiceagent/ui/CutoutGeometryResolver.kt), [FloatingOverlayController.kt](app/src/main/java/com/voiceagent/ui/FloatingOverlayController.kt)):**
  - Queries real `DisplayCutout` geometry (`currentWindowMetrics` on Android 11+, `Display.cutout` on Android 9–10, status-bar fallback on Android 8) to classify `CENTER_PUNCH_HOLE`, `LEFT_CUTOUT`, `RIGHT_CUTOUT`, `WIDE_NOTCH`, `NO_CUTOUT`, and landscape auto-hide (`LANDSCAPE_OR_FULLSCREEN`).
  - Uses discrete fixed-bounds `WindowManager` updates (`fitInsetsTypes = 0`), snappy spring morphs (`dampingRatio = 0.85f, stiffness = 620f`), zero per-frame `relayoutWindow()` / `Outline` / `shadowElevation` rebuilds, ~2 s post-turn cooldown auto-hide, immediate hide during phone calls, and tap-outside collapse (`FLAG_WATCH_OUTSIDE_TOUCH`).
- **Closed-Loop Phone Automation & Autonomous Loops ([TreeCompressor.kt](app/src/main/java/com/voiceagent/accessibility/TreeCompressor.kt), [SetOfMarksRenderer.kt](app/src/main/java/com/voiceagent/accessibility/SetOfMarksRenderer.kt), [AutonomousTaskEngine.kt](app/src/main/java/com/voiceagent/autonomous/AutonomousTaskEngine.kt)):**
  - Compresses live Android Accessibility UI trees with zone tags (`[TOP_BAR]`, `[MAIN]`, `[BOTTOM_TAB]`), renders numbered Set-of-Marks screenshots for vision verification, detects UI stagnation automatically, runs scheduled/watch/chat autonomous tasks, and executes privileged actions via rootless **Shizuku**.
- **Long-Term Memory & Natural Turn Control ([SmartTurnDetector.kt](app/src/main/java/com/voiceagent/audio/SmartTurnDetector.kt)):**
  - Room + FTS4 session storage, automatic background fact extraction, patient dynamic end-of-turn windows, echo-gated `"Stop"` / `"Wait"` barge-in, and lazy **Fish Audio S2.1 Pro** WebSocket TTS with an audio-progress stall watchdog.

---

## 🔑 Getting Required API Keys & Antigravity Gemini Quota

All secrets stay **local on your machine** in `secrets.properties` (gitignored) or inside encrypted on-device Android `SharedPreferences` via **Companion Settings → AI Services & Keys**.

| Provider | Role in App | Where to Get Key | Notes |
| :--- | :--- | :--- | :--- |
| **Deepgram** | Real-time Speech-to-Text (`nova-3` / `flux`) | [console.deepgram.com](https://console.deepgram.com) | Free credit tier available; sign up → **API Keys → Create a New API Key** |
| **Codiv AI** | Fast Intent, Tool Bundle & Follow-Up Decision Router (`openjev-latest`) | [api.codiv.ai](https://api.codiv.ai) | Add `CODIV_API_KEY`; falls back gracefully to local keyword routing if omitted |
| **Fish Audio** | Expressive S2.1 Pro Voice Output (TTS) | [fish.audio/app/api-keys](https://fish.audio/app/api-keys/) | Default voice/model (`s2.1-pro-free`) is pre-configured; add your `FISH_AUDIO_API_KEY` |
| **Google Antigravity OAuth** *(Recommended)* | **Gemini 4 Hydrogen** (`gemini-4-hydrogen-sonar`) reasoning, tools & vision with multi-account quota pooling | In-app **Sign in with Google** or `accounts.json` | Supports FREE / PRO / ULTRA Hydrogen quota sync & automatic failover |

### How to Set Up Google Antigravity OAuth (Gemini 4 Hydrogen Quota Pooling)
Sarah includes a built-in OAuth pool manager ([AntigravityOAuthManager.kt](app/src/main/java/com/voiceagent/llm/AntigravityOAuthManager.kt) & [OAuthAccountPool.kt](app/src/main/java/com/voiceagent/llm/OAuthAccountPool.kt)) that tracks per-account **Gemini 4 Hydrogen** quota percentages and automatically rotates across connected Google accounts on rate limits:

1. **Create a Google OAuth Client ID (Desktop/Loopback):**
   - Go to [Google Cloud Console → Credentials](https://console.cloud.google.com/apis/credentials).
   - Create an **OAuth 2.0 Client ID** (Application type: **Desktop app** so loopback `http://127.0.0.1` redirects work seamlessly).
   - Put your `ANTIGRAVITY_CLIENT_ID` and `ANTIGRAVITY_CLIENT_SECRET` inside `secrets.properties` before building (pre-built GitHub release APKs already include the Desktop OAuth client).
2. **Connect Accounts in the App (Supports Multiple Accounts):**
   - Open Sarah → **Settings (⚙) → AI Services & Keys → Sign in with Google**.
   - Authorize with Chrome Custom Tabs; if the browser redirect doesn't auto-return on a custom OEM ROM, tap **"Redirect didn't return automatically? Paste callback URL / code"** right below the button.
   - *(Optional)* Tap **Import `accounts.json`** in AI Services & Keys, or pre-bundle accounts at build time via Base64-encoded JSON in `ANTIGRAVITY_ACCOUNTS_B64`:
     ```json
     [
       {
         "email": "account1@gmail.com",
         "refresh_token": "1//...",
         "tier": "FREE",
         "project_id": ""
       },
       {
         "email": "account2@gmail.com",
         "refresh_token": "1//...",
         "tier": "PRO",
         "project_id": "your-gcp-project-id"
       }
     ]
     ```
   - Connected accounts display live Hydrogen quota pills (`Hydrogen %`, `FREE` / `PRO` / `ULTRA`) and rotate automatically.

---

## 📱 Step-by-Step Build & Phone Setup

### 1. Configure Local Credentials (Never Committed)
```powershell
git clone https://github.com/Sumit3972/sarah-voice-agent.git
cd sarah-voice-agent
copy secrets.properties.example secrets.properties
```
Open `secrets.properties` and fill in your keys:
```properties
DEEPGRAM_API_KEY=your_deepgram_key
FISH_AUDIO_API_KEY=your_fish_audio_key
FISH_AUDIO_BACKUP_KEY=
FISH_AUDIO_MODEL=s2.1-pro-free
FISH_AUDIO_VOICE_ID=933563129e564b19a115bedd57b7406a

CODIV_API_KEY=your_codiv_key
CODIV_BASE_URL=https://api.codiv.ai/v1
CODIV_DECIDE_MODEL=openjev-latest

ANTIGRAVITY_CLIENT_ID=your_oauth_client_id
ANTIGRAVITY_CLIENT_SECRET=your_oauth_client_secret
ANTIGRAVITY_ACCOUNTS_B64=
```
> You can also skip build-time secrets and enter or override **Deepgram**, **Codiv AI**, **Fish Audio**, and **Google OAuth** directly inside the app UI at **Settings → AI Services & Keys**.

### 2. Build & Install on Your Android Phone
Requires **JDK 21**, Android SDK (`compileSdk 36`, `minSdk 26`), and USB Debugging enabled:
```powershell
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```
To build a clean public release APK (strips personal API keys while preserving Desktop OAuth client config):
```powershell
.\gradlew.bat -PpublicRelease=true :app:assembleRelease
```

### 3. Enable Shizuku (Rootless System Control, Android 11+)
Shizuku allows Sarah to execute fast `am start`, app closing, system toggles, and fallback taps without root:
1. Enable **Developer Options** on your phone (**Settings → About phone → tap Build number 7 times**).
2. Install **Shizuku** from [shizuku.rikka.app](https://shizuku.rikka.app) / Google Play.
3. In **Developer options**, enable **Wireless debugging**.
4. Open **Shizuku → Pairing → Pair device with pairing code** and enter the 6-digit code in the notification prompt.
5. Tap **Start** in Shizuku (`Shizuku is running`), then open **Sarah → System & Shizuku → Re-check** and grant permission.

### 4. Grant Companion Permissions
Inside **System & Shizuku** (screenshot #4 above) and **Settings**, enable:
- **Microphone Access** — Always-on offline `"Sarah"` detection and speech commands.
- **Post Notifications** — Foreground listener reliability and voice reminders.
- **Screen Control (Accessibility)** — UI observation, Set-of-Marks vision screenshots, and screen taps/scrolls.
- **Notification & OTP Reader** — Read unread notifications and extract verification OTPs aloud.
- **Unrestricted Battery** — Prevents OEM battery killers from stopping background wake listening.
- **Display Over Other Apps** *(Optional)* — Enables the cutout-aware 60fps Dynamic Island overlay.

---

## 🔒 Security & Repository Hygiene
- [.gitignore](.gitignore) blocks `secrets.properties`, `local.properties`, `keystore.properties`, `.env*`, `*accounts*.json`, `antigravity_accounts*.json`, `*.jks`, `*.keystore`, `google-services.json`, `.gradle/`, `.kotlin/`, and build outputs.
- All accessibility trees and notification payloads passed to LLMs are wrapped inside `<untrusted_screen_data>` / `<untrusted_notification_data>` boundaries with `ConfirmPolicyGate` safety confirmation prompts before sensitive actions (purchases, deletions, permission changes, or sending ambiguous messages).

---

<div align="center">
  <sub>Built with Kotlin, Jetpack Compose Material 3, ONNX Runtime (openWakeWord), Silero VAD, Deepgram, Codiv AI, Antigravity Gemini 4 Hydrogen, Fish Audio &amp; Shizuku.</sub>
</div>
