#!/usr/bin/env bash
# Proves the write path: builds a real filesystem with the kernel's own tools, writes a
# tree into it with the app's own writer, checks the result with fsck, mounts it, and
# compares what the kernel sees against what the writer meant to write. Then runs
# randomised operations on the same filesystem and checks it again.
set -euo pipefail

ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=${WORK:-/tmp/soulread-write}
CORE=/tmp/soulread-core
MNT=$WORK/mnt

rm -rf "$WORK"
mkdir -p "$WORK" "$MNT"

echo "== compiling the readers, the writer and the harnesses"
rm -rf "$CORE"
javac -encoding UTF-8 -d "$CORE" --release 11 $(find "$ROOT/app/src/main/java/com/soultechnologies/soulread/core" -name '*.java')
javac -encoding UTF-8 -d "$CORE" -cp "$CORE" --release 11 "$ROOT/tools/SelfTest.java" "$ROOT/tools/WriteTest.java"

mkfs_for() { # $1 fs, $2 label, $3 image
  case "$1" in
    ntfs) mkntfs -F -Q -L "$2" "$3" >/dev/null 2>&1 ;;
    exfat) mkfs.exfat -n "$2" "$3" >/dev/null 2>&1 ;;
    fat32) mkfs.vfat -F 32 -n "$2" "$3" >/dev/null 2>&1 ;;
    fat16) mkfs.vfat -F 16 -n "$2" "$3" >/dev/null 2>&1 ;;
    *) echo "unknown fs $1"; exit 1 ;;
  esac
}

fsck_for() { # $1 fs, $2 image, $3 log
  case "$1" in
    ntfs) ntfsfix -n "$2" > "$3" 2>&1 ;;
    exfat) fsck.exfat -n "$2" > "$3" 2>&1 ;;
    *) dosfsck -n -v "$2" > "$3" 2>&1 ;;
  esac
}

check_fsck() { # $1 label, $2 log
  if grep -qiE 'error|corrupt|orphan|invalid|mismatch|wrong|not.*clean' "$2"; then
    echo "FAILED $1: fsck complained"
    cat "$2"
    exit 1
  fi
}

# fsck needs the filesystem itself, not the disk around it.
fsck_image() { # $1 fs, $2 image, $3 offset_mb, $4 log
  local src=$2
  if [ "$3" -gt 0 ]; then
    src=$WORK/part.tmp
    dd if="$2" of="$src" bs=1M skip="$3" status=none
  fi
  fsck_for "$1" "$src" "$4"
  if [ "$3" -gt 0 ]; then rm -f "$src"; fi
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
  local offset_mb=0
  truncate -s "${mb}M" "$img"
  if [ "$scheme" = none ]; then
    mkfs_for "$fs" "$label" "$img"
  else
    offset_mb=1
    printf 'label: dos\nstart=2048, size=%s, type=07\n' "$part_sectors" | sfdisk -q "$img" >/dev/null
    truncate -s "${part_mb}M" "$WORK/fs.tmp"
    mkfs_for "$fs" "$label" "$WORK/fs.tmp"
    dd if="$WORK/fs.tmp" of="$img" bs=1M seek=1 conv=notrunc status=none
    rm -f "$WORK/fs.tmp"
  fi

  local opts="loop"
  local mtype=""
  if [ "$offset_mb" -gt 0 ]; then opts="loop,offset=1048576"; fi
  case "$fs" in
    fat32|fat16|exfat) opts="$opts,iocharset=utf8" ;;
    # ntfs-3g is a second, independent implementation of the format: if it mounts the
    # image and sees the same tree, the writer built what the format actually says
    ntfs) mtype="-t ntfs-3g" ;;
  esac

  echo "== $name: writing a tree with the app's writer"
  if ! java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CORE" WriteTest write "$img" "$vol" \
      > "$WORK/$name.expect" 2> "$WORK/$name.err"; then
    echo "FAILED $name: the writer threw"
    tail -30 "$WORK/$name.err"
    exit 1
  fi
  # the writer prints what it meant to write; a file it later deleted is meant to be gone
  # two passes: the delete lines come last, so the first pass collects them
  awk -F'|' '
    FNR == NR { if ($1 == "EXPECT" && $2 == "DELETED") gone[$4] = 1; next }
    $1 == "EXPECT" && $2 == "D" { if (!($4 in gone)) print "D|" $3 "|" $4 }
    $1 == "EXPECT" && $2 == "F" { if (!($6 in gone)) print "F|" $3 "|" $4 "|" $5 "|" $6 }
  ' "$WORK/$name.expect" "$WORK/$name.expect" | LC_ALL=C sort > "$WORK/$name.expected"

  echo "== $name: fsck after writing"
  fsck_image "$fs" "$img" "$offset_mb" "$WORK/$name.fsck"
  check_fsck "$name" "$WORK/$name.fsck"

  echo "== $name: what the kernel sees"
  mount $mtype -o "$opts" "$img" "$MNT"
  manifest "$MNT" "$vol" "$WORK/$name.actual"
  # opening a file by name makes the kernel look it up by the name hash, which a
  # listing does not: this catches a wrong hash that readdir would hide
  for probe in "many/file-043.txt" "hello.txt" "docs/deep/notes.md"; do
    if [ ! -f "$MNT/$probe" ]; then
      echo "FAILED $name: the kernel cannot open $probe by name"
      umount "$MNT"
      exit 1
    fi
    want=$(awk -F'|' -v p="$probe" '$1 == "F" && $5 == p { print $4 }' "$WORK/$name.expected")
    got=$(md5sum "$MNT/$probe" | cut -d' ' -f1)
    if [ -n "$want" ] && [ "$want" != "$got" ]; then
      echo "FAILED $name: $probe opened by name but the bytes differ"
      umount "$MNT"
      exit 1
    fi
  done
  umount "$MNT"

  if ! diff -u "$WORK/$name.expected" "$WORK/$name.actual" > "$WORK/$name.diff"; then
    echo "FAILED $name: the mounted filesystem does not match what was written"
    head -40 "$WORK/$name.diff"
    exit 1
  fi
  echo "OK $name ($(wc -l < "$WORK/$name.expected") entries written, fsck clean, kernel sees the same bytes)"

  echo "== $name: 300 random operations"
  if ! java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CORE" WriteTest fuzz "$img" 300 7 \
      > "$WORK/$name.fuzz" 2> "$WORK/$name.fuzzerr"; then
    echo "FAILED $name: the random operations threw"
    tail -30 "$WORK/$name.fuzzerr"
    exit 1
  fi
  echo "== $name: fsck after the random operations"
  fsck_image "$fs" "$img" "$offset_mb" "$WORK/$name.fsck2"
  check_fsck "$name after fuzz" "$WORK/$name.fsck2"

  mount $mtype -o "$opts" "$img" "$MNT"
  local count
  count=$(find "$MNT" -mindepth 1 | wc -l)
  umount "$MNT"
  if [ "$count" -lt 100 ]; then
    echo "FAILED $name: only $count entries survived the random operations"
    exit 1
  fi
  echo "OK $name after fuzz ($count entries, fsck clean)"
  rm -f "$img"
}

echo "== FAT32 on an MBR disk"
run_case fat32-write mbr fat32 300 WRITEFAT32 1
echo "== FAT16 whole disk"
run_case fat16-write none fat16 64 WRITEFAT16 0
echo "== exFAT on an MBR disk"
run_case exfat-write mbr exfat 300 WRITEEXFAT 1
echo "== NTFS on an MBR disk"
run_case ntfs-write mbr ntfs 300 WRITENTFS 1

# Growing the MFT is the step that has to be right: it rewrites record 0 and the MFT's
# own bitmap, and a mistake there makes the whole volume unreadable. 3000 files in one
# folder crosses that boundary and also grows the folder's index into a tree.
echo "== NTFS growth: 3000 files in one folder"
GROW=$WORK/ntfs-growth.img
truncate -s 400M "$GROW"
mkfs_for ntfs WRITEGROW "$GROW"
java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CORE" WriteTest growth "$GROW" 3000 \
  > "$WORK/ntfs-growth.log" 2>&1 || { echo "FAILED ntfs growth: the writer threw"; tail -20 "$WORK/ntfs-growth.log"; exit 1; }
fsck_image ntfs "$GROW" 0 "$WORK/ntfs-growth.fsck"
check_fsck "ntfs growth" "$WORK/ntfs-growth.fsck"
mount -t ntfs-3g -o loop "$GROW" "$MNT"
grow_count=$(find "$MNT/grow" -maxdepth 1 -type f | wc -l)
grow_bytes=$(cat "$MNT/grow/g03000.txt" 2>/dev/null)
umount "$MNT"
if [ "$grow_count" -ne 3000 ]; then
  echo "FAILED ntfs growth: the kernel sees $grow_count files, not 3000"
  exit 1
fi
if [ "$grow_bytes" != "growth" ]; then
  echo "FAILED ntfs growth: g03000.txt reads back as '$grow_bytes'"
  exit 1
fi
echo "OK ntfs growth (3000 files in one folder, fsck clean, the kernel reads them)"
rm -f "$GROW"
echo "== NTFS whole disk"
run_case ntfs-write-whole none ntfs 128 WRITENTFS2 0
echo
echo "all write tests passed"
