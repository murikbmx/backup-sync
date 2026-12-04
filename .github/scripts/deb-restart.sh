#!/bin/bash
# Adds to the .deb: close the running Backup Sync before an update replaces its files (preinst),
# start it again afterwards for the same user, on the same screen (postinst).
set -euo pipefail
deb="$1"
work=$(mktemp -d)
dpkg-deb -R "$deb" "$work"

pre='
# --- Backup Sync: close the running app, remember who ran it (started again by postinst) ---
R=/run/backup-sync-restart
rm -rf "$R"; mkdir -p "$R"
n=0
for pid in $(pgrep -f "^/opt/backup-sync/bin/BackupSync" || true); do
  if ! tr "\0" " " < /proc/$pid/cmdline | grep -q -- "--cloud"; then
    n=$((n+1))
    stat -c %U /proc/$pid > "$R/$n.user"
    tr "\0" "\n" < /proc/$pid/environ | grep -E "^(DISPLAY|WAYLAND_DISPLAY|XAUTHORITY|DBUS_SESSION_BUS_ADDRESS|XDG_RUNTIME_DIR|XDG_CURRENT_DESKTOP|XDG_SESSION_TYPE|HOME|USER|LANG|LANGUAGE|PATH)=" | tr "\n" "\0" > "$R/$n.env" || true
  fi
  kill "$pid" 2>/dev/null || true
done
for i in 1 2 3 4 5 6 7 8 9 10; do pgrep -f "^/opt/backup-sync/bin/BackupSync" >/dev/null || break; sleep 0.5; done
pkill -9 -f "^/opt/backup-sync/bin/BackupSync" 2>/dev/null || true
# --- end Backup Sync ---
'

post='
# --- Backup Sync: start the app again for whoever ran it before the update ---
R=/run/backup-sync-restart
if [ -d "$R" ]; then
  for u in "$R"/*.user; do
    [ -f "$u" ] || continue
    user=$(cat "$u"); envf="${u%.user}.env"
    xargs -0 -a "$envf" sh -c '"'"'exec runuser -u "$0" -- env -i "$@" setsid /opt/backup-sync/bin/BackupSync --minimized'"'"' "$user" >/dev/null 2>&1 </dev/null &
  done
  sleep 2 # the starts above read their files first
  rm -rf "$R"
fi
# --- end Backup Sync ---
'

add() { # inserts the block after the first line (the shebang), or makes the script
  local f="$work/DEBIAN/$1" block="$2"
  if [ -f "$f" ]; then
    { head -n 1 "$f"; printf '%s\n' "$block"; tail -n +2 "$f"; } > "$f.new"
    mv "$f.new" "$f"
  else
    printf '#!/bin/sh\n%s\nexit 0\n' "$block" > "$f"
  fi
  chmod 0755 "$f"
}
add preinst "$pre"
# postinst: at the end, after the package is set up (before its final "exit 0")
f="$work/DEBIAN/postinst"
if [ -f "$f" ]; then
  awk -v block="$post" '
    { lines[NR] = $0 }
    END {
      last = 0
      for (i = NR; i > 0; i--) if (lines[i] ~ /^[ \t]*exit 0[ \t]*$/) { last = i; break }
      for (i = 1; i <= NR; i++) { if (i == last) print block; print lines[i] }
      if (last == 0) print block
    }' "$f" > "$f.new"
  mv "$f.new" "$f"
  chmod 0755 "$f"
else
  add postinst "$post"
fi

dpkg-deb --root-owner-group -b "$work" "$deb"
rm -rf "$work"
echo "--- preinst"; dpkg-deb -I "$deb" preinst | head -5
