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
javac -encoding UTF-8 -d "$CORE" -cp "$CORE" --release 11 "$ROOT/tools/SelfTest.java" "$ROOT/tools/WriteTest.java" \
  "$ROOT/tools/JournalTest.java"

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
    ntfs) ntfsfix -n "$2" > "$3" 2>&1 || echo "fsck failed: ntfsfix exited $?" >> "$3" ;;
    exfat) fsck.exfat -n "$2" > "$3" 2>&1 || true ;;
    *) dosfsck -n -v "$2" > "$3" 2>&1 || true ;;
  esac
}

check_fsck() { # $1 label, $2 log
  if grep -qiE 'error|corrupt|orphan|invalid|mismatch|wrong|failed|bad|not.*clean' "$2"; then
    echo "FAILED $1: fsck complained"
    cat "$2"
    exit 1
  fi
}

# fsck needs the filesystem itself, not the disk around it, and it needs the whole
# filesystem: the backup boot sector lives in the last sector of the partition, so a copy
# that runs on to the end of the disk makes fsck report a bad alternate boot sector.
extract_fs() { # $1 image, $2 offset_mb, $3 sectors, $4 out
  if [ "$2" -gt 0 ]; then
    dd if="$1" of="$4" bs=512 skip=$(( $2 * 2048 )) count="$3" status=none
    if [ "$(stat -c %s "$4")" -ne "$(( $3 * 512 ))" ]; then
      echo "FAILED setup: the partition copy is not the partition"
      exit 1
    fi
  else
    cp "$1" "$4"
  fi
}

fsck_image() { # $1 fs, $2 image, $3 offset_mb, $4 sectors (0 = whole image), $5 log
  local src=$WORK/fsck.tmp
  extract_fs "$2" "$3" "$4" "$src"
  fsck_for "$1" "$src" "$5"
  rm -f "$src"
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

# The kernel mount is the strongest witness, but it needs privileges this test may not
# have. When it cannot mount, ntfs-3g's own tools read the volume instead: they parse the
# format independently of this writer, so they still catch a structure the writer got wrong.
MANIFEST_TOOLS=0

tools_manifest() { # $1 image, $2 vol, $3 out
  local img=$1 vol=$2 out=$3
  : > "$out"
  local queue=("")
  local tmp=$WORK/one.tmp
  local name isdir path
  while [ ${#queue[@]} -gt 0 ]; do
    local rel=${queue[0]}
    queue=("${queue[@]:1}")
    local list
    if [ -z "$rel" ]; then
      list=$(ntfsls -f -F -p / "$img" 2>/dev/null || true)
    else
      list=$(ntfsls -f -F -p "/$rel" "$img" 2>/dev/null || true)
    fi
    while IFS= read -r name; do
      case "$name" in
        ""|./|../) continue ;;
      esac
      isdir=0
      case "$name" in
        */) name=${name%/}; isdir=1 ;;
      esac
      path=$name
      if [ -n "$rel" ]; then path=$rel/$name; fi
      if [ "$isdir" -eq 1 ]; then
        printf 'D|%s|%s\n' "$vol" "$path" >> "$out"
        queue+=("$path")
      else
        if ! ntfscat -f "$img" "/$path" > "$tmp" 2>/dev/null; then
          echo "FAILED: ntfs-3g cannot read $path"
          exit 1
        fi
        printf 'F|%s|%s|%s|%s\n' "$vol" "$(stat -c %s "$tmp")" "$(md5sum "$tmp" | cut -d' ' -f1)" "$path" >> "$out"
      fi
    done <<< "$list"
  done
  rm -f "$tmp"
  LC_ALL=C sort -o "$out" "$out"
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
  fsck_image "$fs" "$img" "$offset_mb" "$part_sectors" "$WORK/$name.fsck"
  check_fsck "$name" "$WORK/$name.fsck"

  local mounted=0
  if [ "$fs" != ntfs ] || [ "$MANIFEST_TOOLS" -eq 0 ]; then
    echo "== $name: what the kernel sees"
    mount $mtype -o "$opts" "$img" "$MNT"
    mounted=1
    manifest "$MNT" "$vol" "$WORK/$name.actual"
  else
    echo "== $name: what ntfs-3g's own tools see (this machine cannot mount)"
    extract_fs "$img" "$offset_mb" "$part_sectors" "$WORK/view.tmp"
    tools_manifest "$WORK/view.tmp" "$vol" "$WORK/$name.actual"
    rm -f "$WORK/view.tmp"
  fi
  # opening a file by name makes the kernel look it up by the name hash, which a
  # listing does not: this catches a wrong hash that readdir would hide.
  # grown.bin is the empty-then-filled case, which only the NTFS writer produces.
  local probes="many/file-043.txt hello.txt docs/deep/notes.md"
  if [ "$fs" = ntfs ]; then
    probes="$probes grown.bin"
  fi
  for probe in $probes; do
    want=$(awk -F'|' -v p="$probe" '$1 == "F" && $5 == p { print $4 }' "$WORK/$name.expected")
    if [ "$mounted" -eq 1 ]; then
      if [ ! -f "$MNT/$probe" ]; then
        echo "FAILED $name: the kernel cannot open $probe by name"
        umount "$MNT"
        exit 1
      fi
      got=$(md5sum "$MNT/$probe" | cut -d' ' -f1)
    else
      extract_fs "$img" "$offset_mb" "$part_sectors" "$WORK/view.tmp"
      ntfscat -f "$WORK/view.tmp" "/$probe" > "$WORK/probe.tmp" 2>/dev/null || {
        echo "FAILED $name: ntfs-3g cannot open $probe by name"
        rm -f "$WORK/view.tmp"
        exit 1
      }
      got=$(md5sum "$WORK/probe.tmp" | cut -d' ' -f1)
      rm -f "$WORK/view.tmp" "$WORK/probe.tmp"
    fi
    if [ -n "$want" ] && [ "$want" != "$got" ]; then
      echo "FAILED $name: $probe opened by name but the bytes differ"
      if [ "$mounted" -eq 1 ]; then umount "$MNT"; fi
      exit 1
    fi
  done
  if [ "$mounted" -eq 1 ]; then umount "$MNT"; fi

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
  fsck_image "$fs" "$img" "$offset_mb" "$part_sectors" "$WORK/$name.fsck2"
  check_fsck "$name after fuzz" "$WORK/$name.fsck2"

  local count
  if [ "$fs" != ntfs ] || [ "$MANIFEST_TOOLS" -eq 0 ]; then
    mount $mtype -o "$opts" "$img" "$MNT"
    count=$(find "$MNT" -mindepth 1 | wc -l)
    umount "$MNT"
  else
    extract_fs "$img" "$offset_mb" "$part_sectors" "$WORK/view.tmp"
    count=$(tools_manifest "$WORK/view.tmp" "$vol" "$WORK/fuzzcount.tmp"; wc -l < "$WORK/fuzzcount.tmp")
    rm -f "$WORK/view.tmp" "$WORK/fuzzcount.tmp"
  fi
  if [ "$count" -lt 100 ]; then
    echo "FAILED $name: only $count entries survived the random operations"
    exit 1
  fi
  echo "OK $name after fuzz ($count entries, fsck clean)"
  rm -f "$img"
}

# The undo record: an operation that fails while it is being applied has to leave the
# volume as it was, a drive that stops taking writes has to be put back from the record
# kept on the phone, and the restore action has to take a change back out.
echo "== NTFS undo record"
UNDO=$WORK/undo.img
truncate -s 128M "$UNDO"
mkfs_for ntfs UNDOTEST "$UNDO"
if ! java -Dfile.encoding=UTF-8 -Dstdout.encoding=UTF-8 -cp "$CORE" JournalTest "$UNDO" "$WORK/journal" \
    > "$WORK/undo.log" 2>&1; then
  echo "FAILED undo record:"
  tail -20 "$WORK/undo.log"
  exit 1
fi
cat "$WORK/undo.log"
fsck_image ntfs "$UNDO" 0 0 "$WORK/undo.fsck"
check_fsck "undo record" "$WORK/undo.fsck"
echo "OK undo record (failed operation and restore leave a sound volume)"
rm -f "$UNDO"

# Can this machine mount a loop image at all? The FAT and exFAT checks need the kernel;
# for NTFS there is a second implementation to fall back on.
PROBE=$WORK/probe.img
truncate -s 32M "$PROBE"
mkfs_for ntfs PROBE "$PROBE"
if mount -t ntfs-3g -o loop "$PROBE" "$MNT" > /dev/null 2>&1; then
  umount "$MNT"
else
  MANIFEST_TOOLS=1
  echo "note: this machine cannot mount a loop image, so the NTFS cases are checked"
  echo "      with ntfs-3g's own tools instead of the kernel"
fi
rm -f "$PROBE"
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
fsck_image ntfs "$GROW" 0 0 "$WORK/ntfs-growth.fsck"
check_fsck "ntfs growth" "$WORK/ntfs-growth.fsck"
if [ "$MANIFEST_TOOLS" -eq 0 ]; then
  mount -t ntfs-3g -o loop "$GROW" "$MNT"
  grow_count=$(find "$MNT/grow" -maxdepth 1 -type f | wc -l)
  grow_bytes=$(cat "$MNT/grow/g03000.txt" 2>/dev/null)
  umount "$MNT"
else
  grow_count=$(ntfsls -f -p /grow "$GROW" 2>/dev/null | grep -v '^\.\.\?$' | grep -c .)
  grow_bytes=$(ntfscat -f "$GROW" /grow/g03000.txt 2>/dev/null)
fi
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
