# JJ Wake

Android app that listens for a custom wake word and sends a voice message to a Telegram user.

## Setup

### 1. Create a Telegram Bot

1. Open Telegram and search for **@BotFather**
2. Send `/newbot` and follow the prompts
3. Copy the **bot token** (looks like `123456:ABC-DEF1234ghIkl-zyx57W2v1u123ew11`)

### 2. Get the Target Chat ID

1. Send a message to your bot from the target Telegram account
2. Open `https://api.telegram.org/bot<YOUR_TOKEN>/getUpdates` in a browser
3. Find `"chat":{"id": 123456789}` — that number is the **chat ID**

### 3. Build & Install

```bash
./gradlew assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

### 4. Configure the App

1. Open JJ Wake
2. Grant microphone and notification permissions
3. Enter your **bot token** and **chat ID**, tap **Save**
4. Tap **Test** to verify the connection

### 5. Train the Wake Word

1. Tap **Record Wake Word Sample**
2. Say your wake word clearly (recording lasts ~1.5 seconds)
3. Repeat at least **3 times** (up to 5) — vary your tone slightly each time
4. The status will show "ready" when you have enough samples

### 6. Start Listening

Tap **Start Listening**. The app runs as a foreground service. When it hears the
wake word, it records a voice message (default 10 seconds) and sends it to the
configured Telegram chat.

## How It Works

- **Wake word detection**: Extracts mel-frequency energy features from audio and
  uses Dynamic Time Warping (DTW) to compare against stored training templates.
- **Audio capture**: Uses Android `AudioRecord` at 16kHz mono PCM.
- **Telegram delivery**: Sends the recorded WAV file via Telegram Bot API.
- **Background operation**: Runs as a foreground service with a wake lock.

## Detection Settings

- **Sensitivity** (0.0–1.0): Higher = more false positives, lower = may miss the
  wake word. Start at 0.60 and adjust based on testing.
- **Message duration** (5–60s): How long to record after the wake word is detected.
