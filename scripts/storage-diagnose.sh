#!/system/bin/sh
# Storage forensics after "everything in /sdcard disappeared".
# Read-only: nothing here creates, deletes or writes a single file.
# Run as root:  adb shell su -c "sh /data/local/tmp/storage-diagnose.sh"

echo "=== 1. mounts touching shared storage (a leftover mask hides files!)"
mount | grep -Ei ' /storage| /mnt/media_rw| /data/media|emulated|sdcardfs|fuse' || echo "(no matching mounts)"

echo
echo "=== 2. what the system view shows: /storage/emulated/0"
echo "count: $(ls -A /storage/emulated/0 2>/dev/null | wc -l)"
ls -la /storage/emulated/0 2>/dev/null | head -30

echo
echo "=== 3. what the raw storage shows: /data/media/0 (the truth)"
echo "count: $(ls -A /data/media/0 2>/dev/null | wc -l)"
ls -la /data/media/0 2>/dev/null | head -40

echo
echo "=== 4. sizes"
df -h /data/media/0 2>/dev/null | tail -2
echo "du of /data/media/0 top level (may take a moment):"
du -sh /data/media/0/* 2>/dev/null | sort -h | tail -25

echo
echo "=== 5. trash bins (Android 11+ keeps deleted media for 30 days)"
for d in /data/media/0/.trash /data/media/0/.Trash /sdcard/.trash /data/media/0/DCIM/.trash; do
  [ -e "$d" ] && { echo "-- $d"; ls -la "$d" 2>/dev/null | head -10; }
done

echo
echo "=== 6. media provider state"
dumpsys media_provider 2>/dev/null | head -15

echo
echo "=== 7. our app's own data (did it do anything to storage?)"
APP=/data/user/0/dev.mshq.harness
[ -d "$APP/files" ] && du -sh "$APP/files"/* 2>/dev/null | sort -h | tail -10
[ -f "$APP/files/logs/root-mount.sh" ] && {
  echo "-- last generated mount script: read-only mounts, mask targets, binds into /storage"
  grep -nE 'storage|emulated|mask|tmpfs|remount|/dev/null' "$APP/files/logs/root-mount.sh" | head -40
}
[ -f "$APP/files/logs/harness.log" ] && {
  echo "-- harness log lines mentioning delete/rm/storage"
  grep -iE 'rm -rf|deleted|удал|storage|emulated' "$APP/files/logs/harness.log" | tail -20
}
echo "(done)"