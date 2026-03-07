# JJ Wake

An Android app that listens for a custom wake word in the background and automatically records and sends voice messages to a Telegram contact when activated.

## Features

- **Custom Wake Word Detection** — Train the app to recognize any word or phrase using on-device machine learning. Uses [YAMNet](https://www.tensorflow.org/hub/tutorials/yamnet) (TensorFlow Lite) to extract 1024-dimensional audio embeddings, then runs a logistic regression classifier trained on your voice samples.
- **On-Device Training** — All training happens locally on your phone. No data leaves the device during calibration.
- **Voice Message Recording** — After detecting the wake word, records a voice message (configurable 5–60 seconds, default 10s) and auto-stops when silence is detected for 3 seconds.
- **Telegram Integration** — Sends recorded WAV files via Telegram using TDLib (official Telegram Database Library) for user-account authentication with a fallback to the Telegram Bot API.
- **Background Operation** — Runs as an Android foreground service with a partial wake lock, continuously listening in 2-second sliding windows.
- **Recording Overlay** — Full-screen overlay appears when recording a message, with cancel/send-now controls via notification actions.

## Requirements

- Android 8.0+ (API 26)
- Microphone permission
- Notification permission
- A Telegram account with API credentials (see setup below)

## Setup

### 1. Telegram API Credentials

You need a **Telegram API ID and Hash** from [my.telegram.org](https://my.telegram.org):

1. Log in at [my.telegram.org](https://my.telegram.org)
2. Go to **API Development Tools**
3. Create a new application — copy the **api_id** and **api_hash**

You also need a **Telegram Bot** to receive messages:

1. Open Telegram and search for **@BotFather**
2. Send `/newbot` and follow the prompts
3. Copy the **bot username** (e.g. `my_wake_bot`)
4. Start a conversation with your new bot (send it any message so it can receive messages from you)

### 2. Build & Install

```bash
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

> **Note:** The build uses `ANDROID_HOME` or `ANDROID_SDK_ROOT` environment variables to locate the Android SDK. Set one of these in your shell if the build can't find the SDK automatically.

### 3. Configure the App

1. Open JJ Wake
2. Grant microphone and notification permissions
3. Enter your **API ID**, **API Hash**, and **bot username**
4. Complete the Telegram phone number verification (code + optional 2FA password)

### 4. Train the Wake Word

See [Training / Calibration](#training--calibration) below.

### 5. Start Listening

Tap **Start Listening**. The app runs as a foreground service. When it hears the wake word it plays a beep, records your voice message, and sends it to the configured Telegram bot.

## Training / Calibration

Training teaches the app to distinguish your wake word from background noise. All processing uses YAMNet embeddings and happens entirely on-device.

### How to Record Samples

1. Tap **Record Wake Word Sample**
2. Say your chosen wake word clearly (each recording is ~1.5 seconds)
3. Repeat at least **3 times**, up to **10** — vary your tone, volume, and distance from the mic slightly each time
4. Optionally tap **Record Background Noise** to capture ambient noise samples (improves accuracy in noisy environments)
5. The status will show "ready" when you have enough samples

### What Happens Under the Hood

1. **Positive samples**: Each wake word recording is silence-trimmed, then passed through the YAMNet model to produce a 1024-dimensional embedding vector. The embedding is saved to disk (`pos_N.emb`).

2. **Negative samples**: Collected in three ways:
   - **Automatic**: silence from the beginning of each wake word recording (before you start speaking) is extracted as a negative sample
   - **Explicit**: you can record dedicated background noise samples
   - **Synthetic**: if not enough negatives are available, low-amplitude white noise is generated to fill the gap

3. **Classifier training**: A logistic regression model is trained via SGD (300 epochs, learning rate 0.05, L2 regularization 0.001) on the positive vs. negative embeddings. The resulting weights and bias are saved to `classifier.bin`.

4. **Detection**: During listening, audio is continuously captured at 16 kHz mono in a 2-second sliding window. Every ~250 ms the window is silence-trimmed, embedded via YAMNet, and scored by the classifier (`sigmoid(dot(weights, embedding) + bias)`). Two consecutive high-confidence hits above the threshold trigger the wake word callback, followed by a 5-second cooldown.

### Tips for Better Accuracy

- Record samples in the environment where you'll use the app (same room, same background noise level)
- Vary your pronunciation slightly between samples — don't use the exact same cadence every time
- Add 1–2 background noise samples if you're in a noisy environment
- Start with the default sensitivity threshold (0.95) and lower it if the app misses your wake word, or raise it if you get false positives

## Detection Settings

| Setting | Range | Default | Description |
|---------|-------|---------|-------------|
| **Sensitivity threshold** | 0.0 – 1.0 | 0.95 | Classifier confidence required to trigger. Lower = more sensitive (more false positives). |
| **Message duration** | 5 – 60 s | 10 s | Maximum recording length after wake word detection. Recording stops early on 3 seconds of silence. |

## Architecture

```
┌─────────────────────────────────────────────────┐
│                  MainActivity                    │
│  (Settings UI, training controls, Telegram auth) │
└──────────────────┬──────────────────────────────┘
                   │ starts
┌──────────────────▼──────────────────────────────┐
│              WakeWordService                     │
│  (Foreground service, wake lock, notifications)  │
│  - Manages detection lifecycle                   │
│  - Records voice messages as WAV                 │
│  - Sends via TelegramUserClient                  │
└──────────────────┬──────────────────────────────┘
                   │ uses
┌──────────────────▼──────────────────────────────┐
│            WakeWordDetector                      │
│  - YAMNet TFLite inference                       │
│  - Logistic regression classifier                │
│  - Training sample recording & management        │
│  - Continuous audio capture & sliding window     │
└─────────────────────────────────────────────────┘

┌─────────────────────────────────────────────────┐
│         TelegramUserClient (TDLib)               │
│  - Official Telegram user-account auth           │
│  - Sends documents to bot via TDLib native lib   │
├─────────────────────────────────────────────────┤
│         TelegramSender (Bot API fallback)        │
│  - HTTP-based Bot API via OkHttp                 │
│  - sendVoice / sendDocument / sendMessage        │
└─────────────────────────────────────────────────┘
```

## Environment Variables

| Variable | Purpose |
|----------|---------|
| `ANDROID_HOME` or `ANDROID_SDK_ROOT` | Path to Android SDK (used by Gradle build) |

All user-specific configuration (API credentials, thresholds, recording duration) is stored in Android SharedPreferences at runtime — no values are hard-coded in the source.
