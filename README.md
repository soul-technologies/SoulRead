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
