# KIX USB Flasher 1.0V

**KIX USB Flasher** is an Android utility for writing a prepared KIX OS disk image to a USB Mass Storage drive through USB OTG. Version **1.0V** focuses on safer USB handling, bounded memory use, and read-back verification.

## Features

- Pick a local `.iso` file with Android's Storage Access Framework.
- Detect supported USB Mass Storage interfaces and show the USB product name, VID, and PID.
- Support common USB Mass Storage Bulk-Only Transport (BOT) block command sets: SCSI transparent, RBC, UFI, and SFF-8070i.
- Read device capacity with READ CAPACITY(10), with READ CAPACITY(16) support for large devices when the drive exposes the standard SCSI command set.
- Use READ(10)/WRITE(10), or READ(16)/WRITE(16) for capacities that require 64-bit logical block addresses.
- Write in fixed 16 KiB chunks, then read every chunk back and compare it with the source.
- Reuse fixed-size transfer buffers to keep working memory bounded while flashing large ISO files.
- Detect USB attach/detach events and stop with a clear error when the selected drive disconnects.
- Perform BOT reset and endpoint-halt recovery after USB transport failures. A failed write is never automatically replayed because its completion state may be unknown.
- Build for ARMv7 (32-bit) and ARM64.
- No network permission and no root requirement.

## Operation modes

### Raw ISO image (default)

Writes the selected ISO byte-for-byte from LBA 0 and verifies every written chunk. The partition table and file systems inside the ISO are preserved. MBR/GPT/FAT32 selections do not apply in this mode because replacing the image's own structures could make it unbootable.

### Format USB

Creates one partition using either **MBR** or **GPT**, then formats it as **FAT32**. You can select an automatic or explicit 4/8/16/32 KiB allocation unit, set a volume label, and choose quick or full zero formatting. GPT includes primary and backup headers and partition-entry arrays; MBR uses a single FAT32 LBA partition.

Format-only mode does not copy the ISO, extract its files, or install a bootloader. It creates a regular FAT32 data drive and must not be treated as a bootable KIX OS installer. FAT32 has a per-file size limit of 4 GiB. NTFS and exFAT are not offered because they are not implemented in this version.

Quick format rebuilds the partition and FAT metadata but does not overwrite every old data sector. Full format writes zeroes through the whole new data partition and can take a long time. Both modes erase existing partition information and can destroy all existing files.

## Important boot-image requirement

Raw flashing copies the ISO byte-for-byte to the beginning of the USB drive. It does **not** convert an ordinary optical ISO into a bootable USB layout. The selected KIX OS image must already contain the required disk/USB boot structures and a bootloader compatible with the target PC (for example, an image with an MBR boot path for Legacy BIOS). The app does not create or repair boot sectors.

## Data-loss warning

**The selected USB drive is overwritten. Existing files and partitions can be destroyed.** Confirm the device name and capacity before starting. Use a drive that you can erase, keep the phone powered, and do not unplug the OTG adapter during flashing. If USB disconnects or verification fails, treat the target drive as incomplete and restart the flash from the beginning after reconnecting it.

## USB compatibility

This version uses the standard USB Mass Storage **Bulk-Only Transport (BOT)** protocol. It recognizes common block-storage subclasses using BOT. Devices that expose only UAS (protocol 0x62), CBI, proprietary vendor protocols, unsupported multi-LUN layouts, or non-standard command behavior may not work. A USB-C/OTG adapter, cable, or hub must also provide stable power and data connectivity. Android device manufacturers can impose additional USB-host limitations.

Compatibility is not guaranteed for every flash drive, external HDD/SSD, card reader, hub, or phone. Real-device testing is still required for each hardware combination.

## Stability and memory checks

The writer keeps its two main transfer buffers at 16 KiB each and limits UI progress updates to percentage changes instead of posting an update for every block. Local unit tests cover sector-size limits, chunk sizing, final partial sectors, capacity checks, large-file arithmetic, and progress calculations.

These tests validate transfer planning; they are **not** a substitute for testing a real USB drive, OTG adapter, and Android phone. No claim of universal hardware compatibility is made.

## Build

Requirements: JDK 17, Android SDK 35, NDK 27.0.12077973, CMake 3.22.1, and Gradle 8.9.

Run:

```bash
gradle --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

GitHub Actions runs the unit tests, builds the debug APK, and uploads the artifact `kix-usb-flasher-v1.0V`. The APK includes `armeabi-v7a` and `arm64-v8a` native libraries.

## Project credit

Made by **Khalil Xmodz™**.
