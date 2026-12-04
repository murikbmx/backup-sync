# Backup Sync

Keeps a backup folder in sync with a private GitHub repo or a MEGA cloud. Android (no root), Linux and Windows; English and Russian UI.

- The folder `BackupSync` has a subfolder per system: `Android`, `Windows`, `Linux` (all three on every device,
  and the same in the repo). On Android it is `/storage/emulated/0/BackupSync`, on a computer `~/BackupSync`
  (can be changed).
- Put the settings exports of your apps (Morphe-patched YouTube, Gboard, Poweramp Equalizer, ...) or any other files
  into the subfolder of the device's own system.
- **Export** uploads new and changed files of the own subfolder as one commit (files deleted locally stay in the repo
  and in its history).
- **Import** asks which subfolders to download (the own one is checked) and the password if the backup is
  encrypted; it fetches what is missing or differs, other local files are kept.
- **Contacts** (Android): on export they are saved, with full size photos (720px, as LineageOS Contacts does), into
  `BackupSync/Android/contacts.vcf`. "Restore contacts" skips the ones already on the phone and hands the rest
  to the Contacts app.
- **Password** (optional): files are encrypted on the device with AES-256-GCM (key from PBKDF2) and stored as `*.enc`;
  the salt and a password check live in `.backupsync.json`. Import asks for the password. A lost password can't be
  recovered. All devices use the same password.
- **Auto sync** (optional): uploads right after a file of the own subfolder appears or changes (and, on Android,
  a contact), or every 15 min … 24 h. Android: a foreground service, started again after a reboot.
  Desktop: while the app runs; closing the window keeps it in the tray. It can start with the system.
- **Drive letter** (Windows): the backup folder shows up in This PC as a drive (the last free letter, usually Z:) labelled
  "Backup Sync" with the app icon, holding the Android, Windows and Linux folders (`subst`, set again on every start).
- Files of any size with MEGA (sent in pieces); up to 50 MB with GitHub.
- Folders go up too, empty ones as well. A file deleted in the backup folder (as usual, or from the small window
  of a placeholder or folder) goes to the trash of the cloud and from the other devices; one changed elsewhere
  meanwhile stays. The trash (button "Trash" on the computer, the bin on the phone's Cloud screen) keeps files for
  30 days: restore them or delete them for good. A backup folder found empty altogether deletes nothing.
- "Check for updates" beside the version; the computer also looks every hour, the phone whenever the app is opened.

## Storage
- **GitHub**: a private repo; every export is a commit, so the history of every file is kept.
- **MEGA**: the folder `BackupSync` of the Cloud Drive (MEGA encrypts it end to end). Sign in with email, password
  and the 2FA code if it is on; only the session is kept, not the password. A replaced file goes to the rubbish bin
  (kept there for 30 days). The MEGA protocol is implemented in `core/Mega.kt` (no SDK).

## Setup (GitHub)
1. A private repo for the backups with at least one commit (e.g. a README).
2. A fine-grained token: https://github.com/settings/personal-access-tokens/new —
   repository access: only that repo, permission **Contents: Read and write**.
3. In the app: (Android) allow all files access; enter `user/repo` and the token.

## Downloads
[Releases](../../releases/latest): `.apk` (Android), `.deb` / `.rpm` (Linux), `.msi` (Windows).
The desktop installers bring their own Java.

## Build
GitHub Actions builds every push to `main`: the Android apk (signed with the `KEYSTORE_*` secrets, BKS keystore,
same as morphe-module) and the desktop installers (Compose Multiplatform, `:desktop:packageDeb/Rpm/Msi`).
`:core` holds the GitHub API, the encryption and the folder sync shared by both apps.
