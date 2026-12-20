#!/usr/bin/env bash
# Builds real filesystems with the kernel's own tools, fills them with files,
# then makes the app's readers list them and hash every byte.
#
# This is the substitute for plugging the drive in: it proves the MBR/GPT probe,
# the NTFS / exFAT / FAT readers and the file copy path against filesystems that
# were made by mkntfs, mkfs.exfat and mkfs.vfat, not by our own code.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=${WORK:-/tmp/soulread-images}
CORE=/tmp/soulread-core
MNT=$WORK/mnt

rm -rf "$WORK"
mkdir -p "$WORK" "$MNT"

echo "== compiling the readers and the test harness"
rm -rf "$CORE"
javac -encoding UTF-8 -d "$CORE" --release 11 $(find "$ROOT/app/src/main/java/com/soultechnologies/soulread/core" -name '*.java')
javac -encoding UTF-8 -d "$CORE" -cp "$CORE" --release 11 "$ROOT/tools/SelfTest.java" "$ROOT/tools/RATest.java"

mkfs_for() { # $1 fs, $2 label, $3 image
  case "$1" in
    ntfs)  mkntfs -F -L "$2" "$3" >/dev/null 2>&1 || mkntfs -F -Q -L "$2" "$3" >/dev/null 2>&1 ;;
    exfat) mkfs.exfat -n "$2" "$3" >/dev/null 2>&1 ;;
    fat32) mkfs.vfat -F 32 -n "$2" "$3" >/dev/null 2>&1 ;;
    fat16) mkfs.vfat -F 16 -n "$2" "$3" >/dev/null 2>&1 ;;
    *) echo "unknown fs $1"; exit 1 ;;
  esac
}

make_tree() { # $1 mount point
  local d=$1
  mkdir -p "$d/photos/deep" "$d/many" "$d/مجلد عربي"
  printf 'hello from Soul Read\n' > "$d/hello.txt"
  head -c 200000 /dev/urandom > "$d/photos/img1.bin"
  printf 'x' > "$d/photos/one-byte.bin"
  head -c 5242880 /dev/urandom > "$d/big.iso"
  for i in $(seq 1 200); do printf 'note %s\n' "$i"; done > "$d/photos/deep/notes.md"
  printf 'محتوى عربي\n' > "$d/مجلد عربي/ملف.txt"
  : > "$d/empty.txt"
  printf 'long name\n' > "$d/this-is-a-rather-long-file-name-to-force-long-name-entries.txt"
  for i in $(seq -w 1 200); do printf 'file %s\n' "$i" > "$d/many/file-$i.txt"; done
}

manifest() { # $1 mount point, $2 volume index, $3 output
  local m=$1 vol=$2 out=$3
  ( cd "$m" && find . -mindepth 1 | sed 's|^\./||' | while IFS= read -r rel; do
      if [ -d "$rel" ]; then
        printf 'D|%s|%s\n' "$vol" "$rel"
      else
        printf 'F|%s|%s|%s|%s\n' "$vol" "$(stat -c %s "$rel")" "$(md5sum "$rel" | cut -d' ' -f1)" "$rel"
      fi
    done ) | LC_ALL=C sort > "$out"
}

run_case() { # name scheme fs size_mb label volindex
  local name=$1 scheme=$2 fs=$3 mb=$4 label=$5 vol=$6
  local img=$WORK/$name.img
  local part_mb=$((mb - 2))
  local part_sectors=$((part_mb * 2048))
  truncate -s "${mb}M" "$img"
  if [ "$scheme" = none ]; then
    mkfs_for "$fs" "$label" "$img"
  else
    if [ "$scheme" = mbr ]; then
      printf 'label: dos\nstart=2048, size=%s, type=07\n' "$part_sectors" | sfdisk -q "$img" >/dev/null
    else
      printf 'label: gpt\nstart=2048, size=%s, type=EBD0A0A2-B9E5-4433-87C0-68B6B72699C7, name="%s"\n' \
        "$part_sectors" "$label" | sfdisk -q "$img" >/dev/null
    fi
    truncate -s "${part_mb}M" "$WORK/fs.tmp"
    mkfs_for "$fs" "$label" "$WORK/fs.tmp"
    dd if="$WORK/fs.tmp" of="$img" bs=1M seek=1 conv=notrunc status=none
    rm -f "$WORK/fs.tmp"
  fi

  # vfat and exfat store names in the mount charset; ask for UTF-8 so the names the
  # kernel writes are the names a phone and Windows would show.
  local opts="loop"
  if [ "$scheme" != none ]; then
    opts="loop,offset=1048576"
  fi
  case "$fs" in
    fat32|fat16|exfat) opts="$opts,iocharset=utf8" ;;
  esac
  mount -o "$opts" "$img" "$MNT"
  make_tree "$MNT"
  sync
  manifest "$MNT" "$vol" "$WORK/$name.expected"
  umount "$MNT"

  set +e
  java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CORE" SelfTest "$img" \
    > "$WORK/$name.raw" 2> "$WORK/$name.err"
  local code=$?
  set -e
  vol_line=$(grep '^VOL|' "$WORK/$name.raw" || true)
  echo "$vol_line"
  # the label has to come back the way the volume was made: it is what the app shows
  if ! printf '%s' "$vol_line" | grep -q "|$label|"; then
    echo "FAILED $name: the volume label was not read back (wanted $label)"
    FAILURES=$((FAILURES + 1))
    [ "${KEEP_IMAGES:-0}" = 1 ] || rm -f "$img"
    return 0
  fi
  grep -v '^VOL|' "$WORK/$name.raw" > "$WORK/$name.actual" || true
  if [ $code -ne 0 ]; then
    echo "FAILED $name: the reader errored"
    cat "$WORK/$name.err"
    head -40 "$WORK/$name.actual"
    FAILURES=$((FAILURES + 1))
    [ "${KEEP_IMAGES:-0}" = 1 ] || rm -f "$img"
    return 0
  fi
  if ! diff -u "$WORK/$name.expected" "$WORK/$name.actual" > "$WORK/$name.diff"; then
    echo "FAILED $name: the listing does not match the filesystem"
    head -6 "$WORK/$name.err" || true
    head -40 "$WORK/$name.diff"
    FAILURES=$((FAILURES + 1))
    [ "${KEEP_IMAGES:-0}" = 1 ] || rm -f "$img"
    return 0
  fi
  # the same file through the seekable path the player uses: odd-sized reads and random seeks
  if ! java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CORE" RATest "$img" big.iso \
      > "$WORK/$name.random" 2>&1; then
    echo "FAILED $name: the seekable read path errored"
    tail -5 "$WORK/$name.random"
    FAILURES=$((FAILURES + 1))
    [ "${KEEP_IMAGES:-0}" = 1 ] || rm -f "$img"
    return 0
  fi
  if ! grep -q '^OK' "$WORK/$name.random"; then
    echo "FAILED $name: the seekable read path did not match the file"
    tail -5 "$WORK/$name.random"
    FAILURES=$((FAILURES + 1))
    [ "${KEEP_IMAGES:-0}" = 1 ] || rm -f "$img"
    return 0
  fi
  echo "$(grep '^OK' "$WORK/$name.random")"
  echo "OK $name ($(wc -l < "$WORK/$name.expected") entries match, every file hashed)"
  [ "${KEEP_IMAGES:-0}" = 1 ] || rm -f "$img"
}

FAILURES=0
echo "== NTFS on an MBR disk (what Windows makes of an external drive)"
run_case ntfs-mbr mbr ntfs 300 NTFSVOL 1
echo "== exFAT on an MBR disk"
run_case exfat-mbr mbr exfat 300 EXFATVOL 1
echo "== FAT32 on an MBR disk"
run_case fat32-mbr mbr fat32 300 FAT32VOL 1
echo "== NTFS on a GPT disk"
run_case ntfs-gpt gpt ntfs 300 NTFSGPT 1
echo "== NTFS with no partition table at all"
run_case ntfs-none none ntfs 200 NTFSPLAIN 0
echo "== exFAT with no partition table"
run_case exfat-none none exfat 200 EXFATPLAIN 0
echo "== FAT16 on a small stick"
run_case fat16-none none fat16 64 FAT16VOL 0
echo
if [ "$FAILURES" -ne 0 ]; then
  echo "$FAILURES image test(s) failed"
  exit 1
fi
echo "all image tests passed"
