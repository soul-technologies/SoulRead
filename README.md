# Soul Read

Read an external USB hard drive on an Android phone, without root.

Windows formats an external drive as NTFS, and Android has no NTFS driver. Most phones
also refuse to mount a bus-powered drive over OTG, and MIUI turns USB OTG off by default.
Soul Read does the reading itself:

1. Takes the drive through Android's USB Host API.
2. Speaks USB Mass Storage (Bulk-Only Transport) and SCSI in userspace: INQUIRY,
   TEST UNIT READY, READ CAPACITY, READ(10)/READ(16).
3. Probes the partition table: MBR, GPT, or no table at all ("superfloppy").
4. Reads the filesystem on each partition: **NTFS**, **exFAT**, **FAT32/FAT16/FAT12**.
5. Shows the files, copies files or whole folders to the phone's Download/SoulRead, and
   writes to the drive: copy in, new folder, rename, move, delete.

**It writes NTFS, exFAT and FAT too.** Copying files to the drive, new folders, rename,
move and delete all work without root, on all three filesystems. The NTFS writer allocates
clusters through `$Bitmap`, allocates MFT records through the MFT's own bitmap, grows the
MFT (and that bitmap) in a single rewrite of record 0 when it runs out of records, keeps
`$MFTMirr` in step, and inserts and removes directory index entries the way Windows does,
splitting and freeing index blocks as folders grow and shrink. The volume is marked dirty
while a write is in progress and clean when it finishes, so Windows runs `chkdsk` if a
write is ever cut off.

## Undo: the record kept on the phone

Every NTFS change is one undoable operation. Before a single metadata byte reaches the
drive, the original bytes of everything that operation can touch - the MFT records, the
index blocks, the parts of `$Bitmap` and the MFT's bitmap, the volume record - are written
to a file in the app's own storage and flushed. Only then are the new bytes applied, read
back, and checked: every record has to parse and end properly, every index block has to
walk to its end marker, and every byte has to be what was meant to be written. The volume
is marked dirty for the whole operation and clean only after that check passes.

If anything throws, or the check disagrees, the originals are written back, so the volume
is where it was before the operation started. If the drive stops taking writes altogether
(the cable, the power), the record on the phone is still there: the drive info screen has
**استعادة آخر تغيير**, which replays it. Replaying is idempotent, so pressing it twice is
safe, and it reports what it did in Arabic.

What the undo record cannot do, and the app does not pretend otherwise:

- It covers one change at a time. A copied file is one change (the app groups creating it
  and writing its bytes); a folder of files is one change per file.
- It cannot put back a region the operation was never supposed to write. A bug that wrote
  to the wrong place would be caught only if the wrong place happened to be inside the
  recorded ranges; the byte check and the structure check both work on those ranges.
- File data is written into clusters that were free, so it is not part of the record. A
  restore marks those clusters free again; the bytes may still be sitting in them, which
  NTFS does not look at. Data larger than 16 MB streams to the drive instead of being held
  back, so a failed copy of a large file can leave those clusters touched.
- If the power dies while the record itself is being written to the phone, the record is
  incomplete and is ignored - but nothing had been written to the drive yet, so the volume
  is untouched. If it dies while the operation is being applied, the record is complete and
  the restore action can finish the job; a PC running `chkdsk` can also repair the volume,
  because it is left marked dirty.
- It is not a journal in the NTFS sense and does not replay `$LogFile` transactions.
- A record that does not fit (48 MB) is refused before anything is written.
- A file that is created small and then grows moves its bytes out of its own record into
  clusters when the record fills up, the way NTFS does it. A rename to a longer name is
  refused when the record has no room left for it: real NTFS moves part of the record into
  a second record (an attribute list), and this writer does not build those.

What the NTFS writer refuses, rather than guessing: compressed, encrypted or sparse files,
attribute lists on ordinary files, volumes whose index blocks are smaller than a cluster,
and anything that would need a `$LogFile` transaction. Refusing is a message; a wrong write
would be somebody's only copy of their data.

## What it reads

- NTFS: boot sector, MFT records with update-sequence fixups, `$STANDARD_INFORMATION`,
  `$FILE_NAME`, `$DATA` (resident, non-resident, sparse runs, attribute lists),
  `$INDEX_ROOT` and `$INDEX_ALLOCATION` with the B-tree subnode walk, `$ATTRIBUTE_LIST`
  extents. Compressed NTFS files are reported as unsupported instead of being read wrong.
- exFAT: boot sector, FAT, directory entry sets (0x85/0xC0/0xC1), contiguous
  (NoFatChain) and FAT-chained files, valid-data-length.
- FAT32/FAT16/FAT12: BPB, FAT chains, long file names with checksum validation,
  fixed root directory on FAT12/16.

Everything above is written from the published format documentation, in plain Java, with
no native code and no third-party runtime library.

## Phone

- Android 10 and newer (`minSdk 29`), `targetSdk 34`.
- Needs a phone with USB host (Redmi Note 7 and up do).
- On MIUI, turn on **Settings -> Additional settings -> USB OTG**, or the phone will not
  see the drive at all.

## Build

```
gradle :app:assembleRelease
```

The release build signs with `signing/soulread.jks` when the keystore exists and
`SIGNING_STORE_PASS` is set (that is how CI does it), and falls back to the debug key
otherwise so a plain checkout still produces an installable APK.

## Tests

`scripts/image-tests.sh` builds real filesystems with `mkntfs`, `mkfs.exfat` and
`mkfs.vfat` on MBR and GPT images, mounts them, fills them with files (Arabic names, long
names, a 200-file directory, a 5 MB file, empty files), then makes the app's readers list
everything and hash every byte. The listing and the hashes are diffed against the mounted
filesystem. CI runs it before every build.

What those tests cannot prove: whether a particular enclosure enumerates, whether MIUI
hands over the USB permission dialog, and the real transfer speed. Those need the drive.

## Credits

- AHMED ADEL / Soul Technologies.
- `libaums` (Apache-2.0): prior art for a userspace USB mass storage layer. No code from
  it is used here.
- `OTGMaster` (GPL-3.0): prior art for reading a drive without root. No code from it is
  used here, and nothing in this app is derived from it.
- Microsoft's published NTFS, exFAT and FAT specifications.
