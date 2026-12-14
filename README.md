# GitGraph

GitGraph is an Android home screen widget that shows your GitHub contribution graph, with a companion app to set it up.  
This fork rounds the widget's cells like GitHub's own graph, stops the bottom row from being clipped on short widgets, and adds a Material You theme that follows your wallpaper.

<p align="center">
  <img src="screenshots/widget_on_home_screen.jpeg" alt="Widget on the home screen" width="320">
</p>

## Features

**Widget**

- Your real contribution data, fetched from GitHub's GraphQL API
- Rounded cells, proportioned like the ones on your GitHub profile
- Resizable: a wider widget shows more weeks, a taller one gets bigger cells
- Updated by the auto refresh (see below), and a tap opens the app

**Overview widget**

A second, larger widget for a global view, organized in tabs. Tap a tab to switch
to it: the page slides in from the side of that tab, and its list scrolls:

- **Incoming**: pull requests others opened on your repositories, and review requests
- **PRs**: your open pull requests, with their CI and review state, and whether they conflict
- **Issues**: assigned to you, and open on your repositories
- **Notifs**: your unread notifications, when the token has the `notifications` scope; the ✓ at the end of a row marks it read
- **Repos**: your repositories, most recently pushed first, with stars, open PRs and issues, and whether the CI passed on the default branch (a failing one opens on the check that failed); off by default
- **Graph**: your contribution graph, off by default since the classic widget shows it

Each tab shows its count, and a red dot when a refresh brings new items, or a
repository's CI starts failing, until you open it. Each row opens on GitHub. Pick the tabs in the app's **Overview Widget**
card, and drag them by their handle to set their order. The lists refresh every
30 minutes by default, or with the button next to the tabs. Under them, the widget shows when
they were last updated, or in red why the last refresh failed, keeping the last lists.

**App**

- Current and longest streak
- Tap any cell for its date and contribution count
- Year-over-year comparison and a breakdown of your contribution activity
- Daily reminders, at 7 AM and 11 PM. When the evening one comes, it asks GitHub
  whether you have contributed today, and only shows up if you haven't
- GitHub notifications on your phone, each kind turned on separately. The inbox and the
  CI are checked about every 15 minutes, stars, forks and followers every hour, in a
  single request; what the overview widget just fetched isn't asked again:
  - your GitHub inbox: issues, pull requests, mentions, review requests and CI results
  - new stars and forks on your repositories, which the inbox doesn't report
  - new followers
  - the CI failing on the default branch of one of your repositories, once per commit
- Pull to refresh, with cached data shown while offline
- Auto refresh of the widgets, and of the app while open, every 15 minutes to 6 hours
  or never. Nothing is fetched while the phone sleeps or is locked: a refresh that
  came due waits for the phone to be unlocked. The contribution graph refreshes this
  way too, without opening the app. Battery saver stops background work until the
  phone charges, unless the app is allowed to run unrestricted: the Auto Refresh card
  offers it
- Four color themes, applied to both the app and the widget

> [!NOTE]
> Your token is stored only on your device, encrypted with a key held by the Android
> Keystore, and the app talks to GitHub directly.
> Nothing is sent anywhere else.

---

## Color themes

| Theme | Graph | Current streak | Longest streak |
|---|---|---|---|
| Green | GitHub's default greens | orange | gold |
| Blue | slate blue | dark blue | light blue |
| Yellow | amber | dark amber | bright yellow |
| Material You | your wallpaper's accent colors | medium accent | bright accent |

Material You needs Android 12 or newer, and only shows up in the theme picker on
devices with dynamic colors. On the widget it also tints the background and the
empty cells, and it follows wallpaper changes by itself.

> [!TIP]
> The widget picks up a new theme on its next update. Tap **Update Widget Now** in
> the app to apply it straight away.

---

## Changes from upstream

This is a fork of [aequerion/git-graph](https://github.com/aequerion/git-graph). Each
change lives on its own branch, stacked in this order:

| Branch | Change |
|---|---|
| `fix/duplicate-today-contribution-helpers` | removes two methods a merge left duplicated, which stopped the app from compiling |
| `fix/widget-rounded-cells` | rounded widget cells, which were drawn as plain squares |
| `fix/widget-row-clipping` | the bottom row is no longer cut off on short widgets, plus a compact cell size for them |
| `feature/material-you-theme` | the Material You theme, in the widget and the app |

---

## Requirements

- Android 7.0 or newer, Android 12 or newer for Material You
- A GitHub account
- A personal access token (classic) with the `read:user` scope, plus `notifications` for GitHub notifications

---

## Installation

There are no prebuilt releases of this fork, so [build it](#building) first, then
install the APK over USB:

```bash
adb install build/app/outputs/flutter-apk/app-release.apk
```

Or copy the APK to your phone and open it from a file manager, allowing installs
from that app when asked.

> [!WARNING]
> If the upstream GitGraph is installed, uninstall it first. The two are signed with
> different keys, so Android refuses to install one over the other. You will have
> to enter your username and token again.

---

## Building

| Dependency | Purpose |
|---|---|
| Flutter (stable) | builds the app |
| Android SDK | platform, build tools and `adb` |
| JDK 17 or newer | runs Gradle |

### Arch Linux

```bash
sudo pacman -S --needed jdk17-openjdk android-tools
yay -S flutter-bin
```

Download the [Android command line tools](https://developer.android.com/studio#command-line-tools-only),
unpack them to `~/Android/Sdk/cmdline-tools/latest`, then install the SDK packages
and point Flutter at them:

```bash
~/Android/Sdk/cmdline-tools/latest/bin/android --sdk="$HOME/Android/Sdk" sdk install platform-tools platforms/android-36 build-tools/36.1.0
flutter config --android-sdk ~/Android/Sdk --jdk-dir /usr/lib/jvm/java-17-openjdk
flutter doctor
```

`flutter doctor` lists anything still missing.

### Build

```bash
git clone https://github.com/orrnithogalum/git-graph.git
cd git-graph

flutter pub get
flutter build apk --release --android-skip-build-dependency-validation
```

Or let `build.sh` do it: `./build.sh install` builds the APK and installs it on a
phone connected over adb, `--test` runs the analyzer and the tests first, and
`--help` lists the rest.

> [!NOTE]
> The Android build uses Gradle 9.5, Android Gradle Plugin 9.3.1 and Kotlin 2.4.20,
> the versions Flutter 3.50 is tested with, and needs JDK 17 or newer.

---

## Setup

1. Create a [personal access token (classic)](https://github.com/settings/tokens/new) with the `read:user` scope,
   and `notifications` too if you want your GitHub notifications on the phone
2. Open GitGraph, enter your username and paste the token
3. Tap **Save & Fetch Contributions**
4. Long-press your home screen, open **Widgets**, find **GitGraph** and drag out
   **GitGraph Widget**, **GitGraph Overview**, or both
5. Resize it until it looks right
6. Optionally, pick what you want under **GitHub Notifications** in the app: Inbox, Stars, Forks, Followers

---

## Troubleshooting

<details>
<summary><b>The widget shows an old theme or old data</b></summary>

Widgets update with the auto refresh, set in the app's **Auto Refresh** card, and
only while the phone is unlocked. With battery saver on, Android holds the refresh
back until the phone charges, unless you tapped **Allow** in that card. Tap
**Update Widget Now** in the app to refresh it immediately.
</details>

<details>
<summary><b>GitHub notifications don't arrive</b></summary>

Android runs the check about every 15 minutes, and battery saving can delay it
further. Only what happens after you turn a kind on is notified, not the threads
already unread in your inbox or the stars you already have. Fine-grained tokens
can't read the inbox: use a classic token with the `notifications` scope. Stars and
forks are checked on the 100 repositories you pushed to most recently, and need the
`repo` scope for private ones. To see what the check does:

```bash
adb logcat -s GitHubNotifications
```
</details>

<details>
<summary><b>"App not installed" when installing the APK</b></summary>

A GitGraph signed with a different key is already installed, usually the upstream
release. Uninstall it and install again.
</details>

<details>
<summary><b>There is no Material You circle in the theme picker</b></summary>

The device has no dynamic colors, which need Android 12 or newer. The other three
themes still work.
</details>

<details>
<summary><b>The widget looks wrong at some size</b></summary>

The widget logs the size the launcher reports and the cell size it picked:

```bash
adb logcat -s GitHubWidget
```
</details>

---

## Credits

GitGraph was created by Jerome Wilson as
[aequerion/git-graph](https://github.com/aequerion/git-graph), and this fork builds
on that work under the MIT License, see [LICENSE](LICENSE).

GitGraph is not affiliated with GitHub. GitHub is a trademark of GitHub, Inc.
