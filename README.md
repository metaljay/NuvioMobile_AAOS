<div align="center">

<strong>🚗 Android Automotive OS (AAOS) Fork</strong>

<br><br>

<img src="composeApp/src/commonMain/composeResources/drawable/app_icon_original.png" alt="Nuvio logo" width="112">

# Nuvio for AAOS

### Nuvio, the film and TV app, adapted for the Polestar 3's built-in Android Automotive screen

<br>

[![Android Automotive OS](https://img.shields.io/badge/Platform-Android_Automotive_OS-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com/training/cars)
[![Forked from Nuvio](https://img.shields.io/badge/Forked_from-Nuvio-4285F4?style=for-the-badge&logo=github&logoColor=white)](https://github.com/NuvioMedia/NuvioMobile)
[![License: GPL v3](https://img.shields.io/badge/License-GPLv3-orange?style=for-the-badge&logo=gnu&logoColor=white)](LICENSE)

[Original Nuvio project](https://github.com/NuvioMedia/NuvioMobile) · [Car customisations](AAOS_FORK.md#part-2-customisation-details) · [License](LICENSE)

<a href="https://buymeacoffee.com/metaljay"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="40"></a>

</div>

---

## 🚘 What this is

Nuvio is a film and TV streaming app. This is a personal copy of it (a "fork"), changed to work well on the screen of a Polestar 3, which runs **Android Automotive OS** (AAOS): Android built into the car itself. It is not an Android Auto app (Android Auto mirrors a phone onto the car screen).

Changes from the original Nuvio project (the "parent") are brought into this copy from time to time, and the car changes are redone on top each time, so the app stays up to date without losing them.

## ✨ What's different in the car

| | Change | Details |
| --- | --- | --- |
| 👀 | **Everything one and a half times bigger** on the car (text, buttons, menus, player controls), with posters kept at a comfortable five a row, so it is easy to read and tap at a glance. Phones and tablets keep the normal sizes. | [More](AAOS_FORK.md#c5-aaos-readability-automotive-only) |
| 🖐️ | **Nothing hides at the screen's edges**: buttons stay clear of the screen's rounded corners, and pages stop above the car's dock, so a tap never lands on the dock by mistake. | [More](AAOS_FORK.md#c6-display-safe-area) |
| 🔐 | **Sign in without a browser**: the car shows a code and you finish signing in on your phone at nuvio.tv/link. | [More](AAOS_FORK.md#c3-device-link-sign-in) |
| 🛟 | **A backup way to sign in** ("Connect to another server", then `api.nuvio.tv`) if the normal one fails. | [More](AAOS_FORK.md#c4-custom-server-fallback) |
| ▶️ | **Starts playing quickly**: new profiles reuse the last link and auto-play the first stream. | [More](AAOS_FORK.md#c7-playback-defaults) |
| ⏸️ | **Pauses when you leave the app**, so sound doesn't carry on behind other screens. | [More](AAOS_FORK.md#c8-playback-lifecycle) |
| 🎵 | **The car's home screen media card** shows what Nuvio last played, even after you close it, and (being tried) after a full restart of the car. | [More](AAOS_FORK.md#c9-car-media-card) |
| 🚗 | **Works as a car app**: it appears in the car's app list and runs well in the car's window. | [More](AAOS_FORK.md#c2-aaos-manifest-and-runtime) |
| 📦 | **Updates come through your own Play Store listing**, so they reach the car. | [More](AAOS_FORK.md#c1-play-identity) |

**Being tried:** keeping the home screen media card filled after a full restart of the car, while the app icon still opens the app. It works on the emulator; until it is confirmed in the car, the card may stay blank after a restart. A fix for the card staying blank after a force-stop or update is also built in but untested on the car. See the [car notes](AAOS_CAR_NOTES.md).

## 📲 Getting it on the car

There are no public downloads. The app reaches the car only through **Google Play Internal testing** (a private test track on your own Play listing):

1. Accept the internal test invitation for Nuvio with the Google account used in the car.
2. Open the Play Store in the car and install or update Nuvio.

The car's Play Store may show a temporary name ending in "(unreviewed)" and a placeholder icon. That is normal for an internal test, and installs and updates still work.

## 🛠️ What do you want to do?

There are only two jobs, and both end with the new version on your car. Each is done by an AI assistant (Claude Code, GitHub Copilot, Codex or Gemini). Open it in the **NuvioMobile** folder (this app's folder), paste the prompt, and follow what it tells you. It explains everything in plain English, runs the commands itself, and only asks you to do what only you can do: approve, sign in Android Studio, upload to Play, and test in the car. Each prompt only affects this app; do the other app separately in its own folder.

In Claude Code or GitHub Copilot you can type the short command shown instead of pasting the prompt.

### 1. Update from the original app (`/aaos-sync`)

```
Follow the instructions in .github/skills/aaos-sync/SKILL.md exactly.
```

The assistant brings in the parent's changes on a temporary copy, redoes every car change in the new code, builds a test version, and sends you a report with four parts: **what's new for you**, **how each of your car changes was kept or adapted** (or if any is at risk), **risks with a recommendation**, and **what to test**. Nothing reaches the real app until you reply with one of these:

- `approve sync`: it goes ahead and releases it to the car (below).
- `cancel sync`: everything is thrown away and nothing changes.
- `problem: ` followed by what you saw: it fixes that and reports again.

### 2. Improve or fix the app for the car (`/aaos-tweak`)

```
Follow the instructions in .github/skills/aaos-tweak/SKILL.md exactly. The tweak: [describe what you want changed, or what is wrong on the car, in plain English].
```

The assistant makes the change, checks the app still builds, records what it did, and releases it to the car (below). If you mention something you noticed about the car itself, it adds it to the car notes in both apps.

### Both jobs end with a release to the car

1. The assistant raises the version number (Play needs a higher one for every upload) and checks the build.
2. One command (`aaos/release.sh`) tests, builds, signs the file with the key details you stored once in the Mac's Keychain, and releases it to Play **Internal testing** only. The file is also saved, clearly named, in the app's folder inside **Play Console**. If that command can't be used, the assistant gives you click-by-click steps to sign in Android Studio (reply `Bundle built`) and upload in Play Console (reply `Uploaded`).
3. The assistant records the upload.
4. Install or update the app from the Play Store in the car.

### If something goes wrong

- **A chat ended halfway through a job:** open a new chat in the same folder and paste:
  ```
  Read AGENTS.md and handover/HANDOVER.md, then check git status and any sync/ branch, and tell me in plain English where the last job got to and what's next. Do not change anything yet.
  ```
- **Play says the version code was already used:** tell the assistant `Play says the version code was already used.` It raises the number and you sign and upload again.
- **The assistant stops with an error:** it gives you one message to paste back to it, or to another AI assistant. You never need to fix code yourself.

## 🗂️ Behind the scenes

You don't need to read these files. They are the instructions that keep any AI assistant on track between chats.

| File | What it holds |
| --- | --- |
| `README.md` | This page |
| [`AAOS_FORK.md`](AAOS_FORK.md) | Rules for AI assistants, and the full list of car customisations with technical detail |
| [`AAOS_UPSTREAM_SYNC.md`](AAOS_UPSTREAM_SYNC.md) | How parent updates are done, and the report you get before approving |
| [`aaos/`](aaos/) | A list of every file the car changes touch, and a tool that shows all of them grouped by customisation |
| [`AAOS_RELEASE.md`](AAOS_RELEASE.md) | Release steps, the version number rule, and the last version uploaded |
| [`AAOS_CAR_NOTES.md`](AAOS_CAR_NOTES.md) | Things learned on the real Polestar 3 (the same in both apps) |
| `handover/` (on your Mac only, not on GitHub) | Where things stand, what's next, and a diary of every chat. See `handover/HOW-TO.md` for starting and finishing a Claude chat |
| `AGENTS.md`, `CLAUDE.md`, `GEMINI.md` | Where AI assistants start reading |
| `.github/skills/` | The step-by-step recipes that the prompts above run |

## ☕ Support

If the car version is useful to you, you can [buy me a coffee](https://buymeacoffee.com/metaljay). Thank you! Nuvio itself is made by the [original Nuvio project](https://github.com/NuvioMedia/NuvioMobile), so please support them too.

<a href="https://buymeacoffee.com/metaljay"><img src="https://cdn.buymeacoffee.com/buttons/v2/default-yellow.png" alt="Buy Me a Coffee" height="40"></a>

## 📄 License

Nuvio is distributed under the [GNU General Public License v3.0](LICENSE). The license applies to this fork and to the original project.
