# KIX USB Flasher 1.2.2V

**KIX USB Flasher** is an Android USB-OTG utility for writing a prepared disk image to a USB Mass Storage drive, or preparing a FAT32 USB volume. Version **1.2.2V** applies optional SCSI cache-synchronization compatibility handling to both FAT32 formatting and RAW ISO flashing, and keeps progress below 100% until finalization is complete.

## Features

- Select local ISO images through Android's Storage Access Framework.
- Detect supported USB Mass Storage BOT interfaces and show product name, VID, and PID.
- Support common BOT block-storage subclasses: SCSI transparent, RBC, UFI, and SFF-8070i.
- Read standard and extended SCSI capacity information.
- Write ISO images in bounded 16 KiB chunks and read each chunk back for verification.
- Create MBR or GPT partition tables and a FAT32 volume in Format USB mode.
- Select a profile: Data only, Legacy BIOS, or UEFI.
- Choose automatic or explicit 4/8/16/32 KiB FAT32 allocation units.
- Set a volume label and choose quick or full zero formatting.
- Write and read back key FAT32, MBR, and GPT metadata.
- Use SCSI REQUEST SENSE to identify unsupported cache synchronization; only confirmed unsupported-command/unsupported-field responses are tolerated.
- Keep format and RAW ISO flash progress below 100% until verification and finalization complete.
- Detect USB disconnects and stop safely without automatically replaying uncertain writes.
- Reuse fixed transfer buffers to keep working memory bounded.
- Build for ARMv7 (32-bit) and ARM64; no root or network permission is required.

## Operation modes

### Raw ISO image (default)

Writes the selected ISO byte-for-byte from LBA 0 and verifies the written data. The ISO itself determines its partition table, filesystem, and supported boot paths. The application does not rewrite the ISO's internal MBR/GPT or filesystem settings in this mode.

Use this mode when the image already contains the bootloader and disk structures needed by the target computer. A firmware selection in Format USB mode cannot add Legacy BIOS or UEFI support to an ISO that does not already contain it.

### Format USB

Creates a regular FAT32 volume. Choose one firmware-layout profile:

| Profile | Partition layout created | Limitation |
|---|---|---|
| Data only | MBR or GPT, as selected | General-purpose FAT32 data volume; no bootloader |
| Legacy BIOS | MBR + FAT32 partition marked active | No MBR bootstrap code or OS bootloader is installed |
| UEFI | GPT + EFI System Partition type + FAT32 | No `\\EFI\\BOOT\\BOOTX64.EFI` or KIX EFI boot files are copied |

**Legacy BIOS** automatically selects MBR and sets the partition's active flag. That flag is only a partition-table hint; it is not executable boot code.

**UEFI** automatically selects GPT, writes the protective MBR, primary and backup GPT headers and partition-entry arrays, and marks the FAT32 partition with the standard EFI System Partition type GUID. It does **not** install an EFI application or create the removable-media boot file path. The formatted drive therefore still needs compatible EFI bootloader files before it can boot.

Data only mode leaves MBR/GPT selectable. Legacy BIOS and UEFI lock the partition-table selector to their matching layout.

FAT32 has a per-file size limit of 4 GiB. NTFS and exFAT are not offered because they are not implemented in this version.

### Quick and full format

Quick format rebuilds the partition table, FAT metadata, and root directory but does not overwrite every old data sector. Full format writes zeroes through the complete data partition and can take a long time. Both formats erase existing partition information and can destroy files.

## Boot-image requirement

Raw ISO flashing is the recommended mode for a bootable operating-system image. It writes only what is already in the image. Check that the ISO contains a bootloader compatible with the target firmware:

- Legacy BIOS needs suitable BIOS boot code and bootable operating-system structures.
- UEFI needs a compatible EFI boot application; removable x86-64 media commonly uses `\\EFI\\BOOT\\BOOTX64.EFI`.

The application does not synthesize, repair, or install KIX OS bootloader code.

## Data-loss warning

**The selected USB drive can be completely erased.** Confirm the device name and capacity before starting. Use a drive that contains no important files, keep the phone powered, and do not unplug the OTG adapter during writing or formatting. If USB disconnects or metadata verification fails, treat the target as incomplete and restart the operation from the beginning after reconnecting it.

## USB compatibility and known limits

This version uses USB Mass Storage **Bulk-Only Transport (BOT)**. Devices that expose only UAS (protocol 0x62), CBI, proprietary vendor protocols, unsupported multi-LUN layouts, or non-standard SCSI behavior may not work. OTG adapters, hubs, cables, and phone USB-host power limits can affect compatibility.

FAT32 formatting supports 512, 1024, 2048, and 4096-byte logical sectors. Other sector sizes are rejected before the new layout is written. FAT32 cluster counts are validated before formatting. MBR formatting is limited by its 32-bit partition fields; use GPT for larger-capacity drives.

Some USB controllers reject the optional `SYNCHRONIZE CACHE (10)` command. The app now requests SCSI sense data and treats only an explicit unsupported-command or unsupported-field response as a compatibility limitation; other cache-flush errors remain failures. Format completion is shown only after metadata read-back verification and this finalization step.

Compatibility is not guaranteed for every flash drive, external HDD/SSD, card reader, hub, or Android phone. Real-device testing is still required for each hardware combination.

## Tests and build

Unit tests cover transfer sizing, image-capacity checks, MBR/GPT layout calculations, FAT32 allocation-unit constraints, and firmware-profile mapping. These tests do not replace tests on actual USB hardware.

Requirements: JDK 17, Android SDK 35, NDK 27.0.12077973, CMake 3.22.1, and Gradle 8.9.

Run:

```bash
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

GitHub Actions runs unit tests, builds the debug APK, and uploads artifact `kix-usb-flasher-v1.2V`. The APK includes `armeabi-v7a` and `arm64-v8a` native libraries.

## Project credit

Made by **Khalil Xmodz™**.
