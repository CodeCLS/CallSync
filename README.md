# CallSync

An Android app that sends your phone's call history to a Notion database, and records and transcribes (German + English) the calls you choose.

## How it works

1. **Every call goes to Notion automatically.** CallSync reads the phone's call log and creates one page per call: who, incoming/outgoing/missed, start and end time, and length. On first launch it backfills the last 30 days.
2. **You choose which contacts.** The home screen lists your call history. Switch a contact off and none of their calls go to Notion, now or later. Pages already sent for that contact move to Notion's trash (restorable for 30 days). Switch them back on and their calls are sent again.
3. **Record when you want a transcript.** When a call connects, a small round Tundra bubble floats over the call screen. Tap it to record; snow falling in the bubble shows that recording is running (it freezes while paused), and tapping it again opens the recording screen. Drag it to the ✕ at the bottom to remove it; it stays away, for later calls too, until you open CallSync again. If you record, the call is transcribed with Deepgram (`nova-3`, multilingual) and the transcript is added to that call's Notion page. On a locked phone, a notification asks whether to record.

Settings has a switch to turn off the bubble, so every call records automatically.

The bubble needs "Display over other apps". CallSync grants this to itself through Shizuku, together with a battery-optimisation exemption so the call watcher keeps running. Without Shizuku you can allow it under **Settings → Allow display over other apps**.

## Requirements

- Android 14 or newer (API 34+)
- [Shizuku](https://shizuku.rikka.app/) installed and running. The recorder runs through Shizuku because a normal app can't capture call audio.
- A Notion account and a Deepgram API key (the free tier is enough to start)

## Install

```bash
git clone https://github.com/CodeCLS/CallSync.git
```

Open the folder in Android Studio and run the `app` configuration on your phone. You can also run `./gradlew :app:installDebug` with the phone connected over USB.

## First launch (onboarding)

The app asks for:

| Field | Where to get it |
|---|---|
| **Your name** | Appears as "recorded by …" on each Notion page |
| **Notion integration secret** | [notion.so/profile/integrations](https://www.notion.so/profile/integrations) → *New integration* (internal) → copy the secret (`ntn_…`) |
| **Notion database link** | Open the database → `•••` → *Connections* → add your integration. Then *Share → Copy link* and paste the whole link. |
| **Deepgram API key** | [console.deepgram.com](https://console.deepgram.com/signup) → API Keys |

The database needs a `Name` (title) property and a `Date` property. The **Test connection** button checks that the integration can see the database.

Then grant the permissions (microphone, phone, call log, notifications) and Shizuku in **Settings**. Once every status light is green, CallSync is armed.

You can change these values later under **Settings → Edit name, Notion & Deepgram**. They are stored only on the phone.

## Developer fallback keys (optional)

When building, you can put keys in `local.properties` (gitignored) instead of typing them into the app:

```properties
NOTION_TOKEN=ntn_...
NOTION_DATABASE_ID=...
TRANSCRIBE_API_KEY=...
```

Values entered in the app override these. **Don't share an APK built with these keys**: the keys are compiled into it.

## Project layout

- `service/CallRecordingService.kt`: watches the call state, shows the Record bubble (`RecordPromptOverlay.kt`), starts and stops recording
- `recording/`: the Shizuku-side recorder and the live Deepgram transcriber
- `sync/CallLogSyncWorker.kt`: mirrors the call log into Notion, attaches transcripts, takes back pages of excluded contacts (after every call and every 15 minutes)
- `sync/SyncWorker.kt`: transcribes a finished recording (WorkManager, retries until it succeeds)
- `data/CallLogData.kt`: call-log reader, per-call sync state, transcripts, excluded contacts
- `data/AppSettings.kt`: the values entered during onboarding
- `widget/`: home-screen widget

## Legal

Recording calls without the other party's consent is illegal in many places, including Germany (§ 201 StGB). Tell the other person, or get their consent, before you tap Record.
