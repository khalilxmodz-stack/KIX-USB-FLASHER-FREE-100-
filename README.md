# KIX USB Flasher

**KIX USB Flasher** is an Android application for writing a KIX OS USB-ready image (ISO) directly to a USB mass-storage drive through an OTG adapter.

- Select a local KIX OS ISO with Android's file picker.
- Detect USB Mass Storage devices through Android USB Host.
- Write the image as a raw disk image using the USB Mass Storage Bulk-Only Transport (BOT) protocol and SCSI WRITE(10).
- Read every written chunk back and compare it with the source before reporting success.
- Supports ARMv7 (32-bit) and ARM64 builds.
- No network permission and no root requirement.

## Important boot-image requirement

Raw flashing copies the ISO byte-for-byte to the beginning of the USB drive. It does **not** convert an ordinary optical ISO into a bootable USB layout. The selected KIX OS image must already contain the required disk/USB boot structures and a bootloader compatible with the target PC (for example, a hybrid image with an MBR boot path for Legacy BIOS). The app does not invent or repair boot sectors.

The selected USB drive is overwritten. All existing files and partitions on it can be destroyed. Check the device name and capacity carefully before confirming.

## Build

Open this project in Android Studio with JDK 17 and Android SDK 35 installed. Install NDK 27.0.12077973 and CMake 3.22.1, then build the app debug variant.

GitHub Actions builds a debug APK for armeabi-v7a and arm64-v8a and uploads it as the kix-usb-flasher-debug artifact.

## Current implementation scope

This first development milestone includes ISO selection, OTG device discovery, USB permission handling, BOT/SCSI capacity detection, chunked raw writing, cache synchronization, and read-back verification. USB controllers and flash drives vary; devices that do not expose a standard USB Mass Storage BOT interface are not supported by this version. Keep the phone powered and do not unplug the OTG device while flashing.

Made by **Khalil Xmodz™**.
