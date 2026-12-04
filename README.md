# Backup Sync

Android app (no root, English and Russian UI) that keeps a backup folder in sync with a private GitHub repo.

- Creates the folder `BackupSync` in the root of the phone storage (`/storage/emulated/0/BackupSync`).
  Put any files there: settings exports of Morphe-patched apps (YouTube, Gboard, Poweramp Equalizer, ...), anything else.
- **Export** uploads new and changed files to the repo as one commit (files deleted on the phone stay in the repo and in its history).
- **Import** downloads files that are missing or differ on the phone; other local files are kept.
- **Contacts**: on export they are saved, with full size photos (720px, as LineageOS Contacts does), into `BackupSync/contacts.vcf`; "Restore contacts" hands that file to the Contacts app.
- **Password** (optional): files are encrypted on the phone with AES-256-GCM (key from PBKDF2) and stored as `*.enc`;
  the salt and a password check live in `.backupsync.json`. Import asks for the password. A lost password can't be recovered.
- **Auto sync** (optional): a foreground service uploads right after a file appears or changes (15 s later, plus a full
  check every hour; new or edited contacts too), or every 15 min … 24 h. It starts again after a reboot.
- Files up to 50 MB.

## Setup
1. A private repo for the backups with at least one commit (e.g. a README).
2. A fine-grained token: https://github.com/settings/personal-access-tokens/new —
   repository access: only that repo, permission **Contents: Read and write**.
3. In the app: allow all files access, enter `user/repo` and the token.

## Build
GitHub Actions builds every push to `main` and publishes the signed apk as a release.
Signing uses the `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEYSTORE_ALIAS` secrets (BKS keystore, same as morphe-module).
