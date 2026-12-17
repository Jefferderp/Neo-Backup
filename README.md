## Clone to another Android profile (this fork)

Open **Settings → Personal → Clone profiles**. The default is **Owner (0) → user 10**. Check the profile names and IDs in the dropdowns: Private Space may have a different ID. Use **Swap profiles** to reverse the direction, then **Save**. Each Neo Backup installation remembers its own choices. Neither endpoint depends on which profile is running Neo Backup.

On the first tab, select one app and use **Clone to profile** in its context menu or full-page view. Select several apps and open the **selection menu** (the numbered button) to clone them as a batch. If the source is another profile, **Clone apps from profile …** on the first tab also lets you search by package name, including apps not installed locally. The source list stays separate from regular backups and restores. Check both profiles in the confirmation before proceeding.

- Requires root and two running, unlocked profiles on the same device. The read-only check shows **Install and clone** if the destination lacks the app, or **Replace data** if it is already installed. If any selected app already exists in the destination, Neo Backup asks **"Are you sure you want to replace this data?"** before anything runs. If the installation status changes before confirmation, start again. Both copies are force-stopped during transfer, and the clone waits until the destination app has no running process. **The destination's app data is replaced**, not merged.
- **Storage check:** before cloning, Neo Backup measures each app's live data and APK and requires twice the data (the staged copy plus the final copy) plus the APK for apps not yet installed at the destination. A batch is refused as a whole if the sum does not fit; no app is partially cloned. The same check also runs inside the transfer script.
- Only one clone can run at a time across profiles. Batch clones run one app after another. If the clone lock is busy, wait for the other transfer to finish and retry. The root shell needs Toybox `flock`.
- Android shares the installed base APK and splits between profiles. Neo Backup uses `pm install-existing` when needed, verifies the APK paths, then stages internal and device-protected data, external data, OBB files and media. This uses live data, including caches, not a saved backup or the backup filters.
- Requires standard `/data/user`, `/data/user_de` and `/data/media` storage and free space for a staged copy. Don't launch either copy or stop a profile during transfer. Staging protects against ordinary copy failures, not a power loss. A newly installed app may remain installed after a failure.
- Android Keystore keys, runtime permission grants, system accounts and profile policy are outside these six components. Apps with device- or profile-bound data may need sign-in or setup again.

For a smoke test, use a disposable app with different data in each profile. Check that the target opens with the source state and no stale target files, that the source is unchanged, and that a locked target is rejected. Run `python3 src/test/clone_profile.py` for host-side transfer tests and `./gradlew testDebugUnitTest` for JVM tests.

---
<h1 align="center">
  <img src="fastlane/metadata/android/en-US/images/icon.png" alt="Neo Backup's icon" width="128" height="128"/>
  <br>
  Neo Backup
</h1>

<p align="center"><strong>Android's modern backup solution for everyone!</strong></p>

<div align="center">

[![Latest stable release version](https://img.shields.io/github/v/release/NeoApplications/Neo-Backup?style=flat&labelColor=FFCCCC&color=FF4444)](https://github.com/NeoApplications/Neo-Backup/releases/latest)
[![Github downloads](https://img.shields.io/github/downloads/NeoApplications/Neo-Backup/total.svg?style=flat&labelColor=FFCCCC&color=FF4444)](https://github.com/NeoApplications/Neo-Backup/releases/)
[![GitHub repo stars](https://img.shields.io/github/stars/NeoApplications/Neo-Backup?style=flat&labelColor=FFCCCC&color=FF4444)](https://github.com/NeoApplications/Neo-Backup/stargazers)
[![Small translation badge](https://img.shields.io/weblate/progress/neo-backup?style=flat&labelColor=FFCCCC&color=FF4444)](https://hosted.weblate.org/engage/neo-backup)
[![Project's License](https://img.shields.io/github/license/NeoApplications/Neo-Backup?style=flat&labelColor=FFCCCC&color=FF4444)](./COPYING)

</div>

<div align="center">

[<img src="get_iod.svg" alt="Get it on IzzyOnDroid" width="24%" align="center">](https://apt.izzysoft.de/fdroid/index/apk/com.machiav3lli.backup)
[<img src="get_fdroid.svg" alt="Get it on F-Droid" width="24%" align="center">](https://f-droid.org/packages/com.machiav3lli.backup)
[<img src="get_codeberg.svg" alt="Get it on Codeberg" width="24%" align="center">](https://codeberg.org/NeoApplications/Neo-Backup/releases)
[<img src="get_github.svg" alt="Get it on GitHub" width="24%" align="center">](https://github.com/NeoApplications/Neo-Backup/releases)

</div>

[![Neo Applications Banner](neo_banner.png)](https://github.com/NeoApplications)

Neo Backup (formerly OAndBackupX) is a fork of the famous OAndBackup with the aim to bring OAndBackup to 202X and part of Neo Applications suite. For now the app is already fully rewritten, coming up would be making it robust and adding some lengthily planned features which could ease the backup/restore workflow with any device. Therefore all types of contribution are always welcome.

## Features :abacus:

* It requires root and allows you to backup individual apps and their data.
* Both backup and restore of individual programs one at a time and batch backup and restore of multiple programs are supported.
* Restoring system apps should be possible without requiring a reboot afterwards.
* Backups can be scheduled with no limit on the number of individual schedules and there is the possibility of creating custom lists from the list of installed apps.
* To find more info just visit the project's [FAQ](FAQ.md).

### Upcoming plans :eyes: [<img align="right" src="check_codeberg.svg" alt="Follow our project on Codeberg" width="20%" />](https://codeberg.org/NeoApplications/Neo-Backup/projects/29324)

We now have a roadmap board on Codeberg, where you can see our future plans, comment them and see if you'd like to contribute to any of them.

## Screenshots :framed_picture:

| <img title="" src="fastlane/metadata/android/en-US/images/phoneScreenshots/main.png" alt="" width="330" align="center"> | <img title="" src="fastlane/metadata/android/en-US/images/phoneScreenshots/details.png" alt="" width="330" align="center"> | <img title="" src="fastlane/metadata/android/en-US/images/phoneScreenshots/schedule.png" alt="" width="330" align="center"> |
|:-------------------------------------------------------------------------------------------------------:|:------------------------------------------------------------------------------------------------------:|:--------------------------------------------------------------------------------------------------------:|

| <img title="" src="fastlane/metadata/android/en-US/images/phoneScreenshots/batch.png" alt="" width="330" align="center"> | <img title="" src="fastlane/metadata/android/en-US/images/phoneScreenshots/filters.png" alt="" width="330" align="center"> | <img title="" src="fastlane/metadata/android/en-US/images/phoneScreenshots/settings.png" alt="" width="330" align="center"> |
|:-------------------------------------------------------------------------------------------------------:|:------------------------------------------------------------------------------------------------------:|:--------------------------------------------------------------------------------------------------------:|


## Recommendation

A combination with your favourite sync solution (e.g. Syncthing, Nextcloud...)  keeping an encrypted copy of your apps and their data on your server or "stable" device could bring a lot of benefits and save you a lot of work while changing ROMs or just cleaning your mobile device.

## Encryption

If enabled the data backup will be encrypted with AES256 based on a password you can set in the settings, which you'll have to use when you want to restore the data. This way you can store your backups more securely, worrying less about their readability.

## Compatibility

Version 5.0.0 uses new encryption, new databases, fixes most of reported bugs in 4.0.0 and boost the performance to something near the 3.2.0's. With that said, it's incompatible with the older versions.

Version 4.0.0 marks a full overhaul of the app structure and thus breaks compatibility with previous versions.

Till the version 0.9.3 there's been no structural change in how the app handles backup/restore. So you could use that version to restore the old backups, then move to the newest version and renew your backups so that they'll stay compatible as long as the logic of the app doesn't radically change.

## Community :speech_balloon:

You can join either our [Telegram](https://t.me/neo_backup) or [Matrix](https://matrix.to/#/#neo-backup:matrix.org) groups to make suggestions, ask questions, receive news, install test builds, or just chat.

Our **[Code of Conduct](COC.md)** applies to the communication in the community same as for all contributors.

<p align="center">
<a href="https://t.me/neo_backup"><img src="https://upload.wikimedia.org/wikipedia/commons/8/82/Telegram_logo.svg" alt="Join Telegram Channel" width="11%" align="center"></a>
<a href="https://matrix.to/#/#neo-backup:matrix.org"><img src="https://docs.cloudron.io/img/element-logo.png" alt="Join Matrix Channel" width="11%" align="center" /></a>
</p>

## Translation :left_speech_bubble: [<img align="right" src="https://hosted.weblate.org/widgets/neo-backup/-/287x66-white.png" alt="Translation stats" />](https://hosted.weblate.org/engage/neo-backup/?utm_source=widget)

Contribute your translations to Neo Backup on [Hosted Weblate](https://hosted.weblate.org/engage/neo-backup/). <br> Adding new languages is always accepted and supported.

[![Translation stats](https://hosted.weblate.org/widget/neo-backup/matrix-auto.svg)](https://hosted.weblate.org/engage/neo-backup/)

Before being hosted at Weblate, translations were done manually by those great people:

[Kostas Giapis](https://github.com/tsiflimagas), [Urnyx05](https://github.com/Urnyx05), [Atrate](https://github.com/Atrate), [Tuchit](https://github.com/tuchit), [Linsui](https://github.com/linsui), [scrubjay55](https://github.com/scrubjay55), [Antyradek](https://github.com/Antyradek), [Ninja1998](https://github.com/NiNjA1998), [elea11](https://github.com/elea11).

## Donations

I, myself acknowledge the role of the donations to motivate the work on FOSS projects, but in the state of how dynamic everything around my FOSS-contributions is, I would prefer to not take donations for now (the same answer as the last years). Nevertheless this project wouldn't have the accessibility it has without translations, which you the community drive and for which Weblate provides a platform. That's why I would suggest you to consider [donating to Weblate](https://weblate.org/donate).

## Special Thanks :heart:

[Jens Stein](https://github.com/jensstein) for his unbelievably valuable work on OAndBackup.

[Harald Gutsche](https://github.com/hg42), [Nils](https://github.com/Tiefkuehlpizze), [Martin](https://github.com/Smojo) and [DL](https://github.com/dl200010) for their long and active contribution to the project.

[Oliver Pepperell](https://github.com/opepp) for his contribution to the new anniversary design.

[Helena Zheng](https://helenazhang.com/) & [Tobias Fried](https://tobiasfried.com/) for the great [Phosphor Icons](https://phosphoricons.com/), we gladly use.

Thanks to [Tuta](https://tuta.com) for the premium account.

[![Tutanota](tuta_logo.png)](https://tuta.com)

## Contributors :handshake:

<a href="https://github.com/NeoApplications/Neo-Backup/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=NeoApplications/Neo-Backup" />
</a>

## Licenses <img align="right" src="agplv3.png" width="64" />

Licensed under the [GNU's Affero GPL v3](LICENSE.md).

App's icon is based on an Icon made by [Catalin Fertu](https://www.flaticon.com/authors/catalin-fertu) from [www.flaticon.com](https://www.flaticon.com)

All new icons in 7.0.0 based on CC0 icons found on [SVG Repo](https://www.svgrepo.com). A huge thanks for the project's maintainers.

All new icons in 8.0.0 based on [Phosphor Icons](https://phosphoricons.com/). A huge thanks for the project's maintainers.

Copyright © 2025 [Antonios Hazim](https://github.com/machiav3lli) and [contributors](https://github.com/NeoApplications/Neo-Backup/graphs/contributors).

<a href="https://www.star-history.com/#NeoApplications/Neo-Backup&Date">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/svg?repos=NeoApplications/Neo-Backup&type=Date&theme=dark" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/svg?repos=NeoApplications/Neo-Backup&type=Date" />
   <img alt="Star History Chart" src="https://api.star-history.com/svg?repos=NeoApplications/Neo-Backup&type=Date" />
 </picture>
</a>
