# Backup Sync

Android app (no root) that keeps a backup folder in sync with a private GitHub repo.

- Creates the folder `Backups` in the root of the phone storage (`/storage/emulated/0/Backups`).
  Put any files there: settings exports of Morphe-patched apps (YouTube, Gboard, Poweramp Equalizer, ...), anything else.
- **Export** uploads new and changed files to the repo as one commit (files deleted on the phone stay in the repo and in its history).
- **Import** downloads files that are missing or differ on the phone; other local files are kept.
- **Contacts**: on export they are saved into `Backups/contacts.vcf`; "Restore contacts" hands that file to the Contacts app.
- Files up to 50 MB.

## Setup
1. A private repo for the backups with at least one commit (e.g. a README).
2. A fine-grained token: https://github.com/settings/personal-access-tokens/new —
   repository access: only that repo, permission **Contents: Read and write**.
3. In the app: allow all files access, enter `user/repo` and the token.

## Build
GitHub Actions builds every push to `main` and publishes the signed apk as a release.
Signing uses the `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEYSTORE_ALIAS` secrets (BKS keystore, same as morphe-module).
