# Ask Crabban

Tap the chat bubble to type or the microphone to dictate. Both open your account’s conversation. Review the transcript and tap Send. You can switch to typing mid-sentence, draft the next message while the agent works, or tap a reply’s speaker to hear it. The pin icon requests a launcher shortcut. The 2×1 **Ask Crabban** widget also opens the mic.

This version handles active standalone one-off reminders. Try “What’s on tomorrow?” followed by “Move the dentist one to Friday at 10 am.” It supports one change per request. Recurring reminders, board tasks, deletions and bulk changes stay in their existing editors.

## Connect a private Firebase project

Use Node 22 and a signed-in Firebase CLI. Check the project ID in `app/google-services.json` and the CLI target before deploying. This repository targets `crabban`. Cloud Functions deployment requires a [Blaze project](https://firebase.google.com/docs/functions/get-started). A sideloaded APK works with the existing Firebase sign-in configuration.

1. Get your signed-in account’s UID from Firebase Authentication → Users. Create a Gemini API key in [Google AI Studio](https://aistudio.google.com/apikey).
2. Before merging to main, set the [function secret](https://firebase.google.com/docs/functions/config-env#secret-manager). The main branch automatically deploys functions and rules. From the repo root run `firebase functions:secrets:set CRABBAN_AGENT --project crabban`. At the hidden prompt enter a single JSON object using the format below. Keep real values out of source, APKs, chat and shell history.

```json
{"apiKey":"YOUR_GEMINI_KEY","uids":["YOUR_FIREBASE_UID"],"model":"gemini-3.5-flash-lite"}
```

3. To deploy just the callable and the checked-in Firestore rules manually, review the rules changes and run the following from the repo root. Redeploy the function after changing the secret. The model field is optional and can select a compatible [Gemini model](https://ai.google.dev/gemini-api/docs/models) with function calling.

```sh
npm --prefix functions ci
npm --prefix functions test
firebase deploy --only functions:agentStep,firestore:rules --project crabban
```

4. Build and install the debug APK using the [Android instructions](../README.md#android). Use a debug signing key registered for Google sign-in. Grant microphone permission when you first use voice. Check notification and alarm permissions before relying on reminders.

## What runs where

- The phone runs up to six model steps per request. Each authenticated callable invocation makes one Gemini request. The account allowlist and a server-side counter limit each UID to 500 calls per UTC day, including summaries and failed inference attempts. Provider quotas and billing are separate.
- The phone reads active reminders, checks edits against live records and commits a receipt with the reminder in Room. It schedules alarms and uses the existing sync worker. After a partial failure, check the saved card before asking again. A fresh message is a new operation.
- Room v10 stores the conversation, messages and receipts. Firestore orders messages under `users/{uid}/voiceThreads/main`. The app never executes a synced receipt. Concurrent devices can overwrite each other’s changes. Let sync finish before switching devices.
- The model receives the current request, device time and zone, a summary, recent messages, and selected reminder data. Around 36,000 characters of history trigger summarization. Older messages remain readable. Clearing history rotates the generation and removes old messages and receipts when online. Reminders survive.
- Drafts stay local. Android’s speech service may process audio over the network. Crabban sends text to the callable and stores no audio. The configured text-to-speech engine receives replies only when you choose to play them.

## Verify on Android

Run `./gradlew :app:connectedDebugAndroidTest` on a test device or emulator for Room and loop regressions. Review and commit the generated Room schema under `app/schemas/` after an Android build.

1. Deny mic access and send a typed request. Re-enable the mic, try both launcher entry points and edit the transcript before sending.
2. Create a test reminder. Check its alarm, look it up on a second device after sync, move it, then Undo. A manual edit should invalidate Undo. Check that a second matching title triggers clarification or confirmation.
3. Disconnect the device, reopen history and type a draft. Reconnect, send once and verify the other device sees one new reminder. Stop another turn after a save and verify the saved card remains.
4. Clear history on the first device. Reconnect the second device and check that old history disappears and reminders remain. Confirm a different account cannot read the thread or call the agent without approval.
