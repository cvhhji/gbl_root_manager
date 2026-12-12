# EFI Manager

[中文](README.md) · [Download APK](https://github.com/cvhhji/gbl_root_manager/releases/latest) · [Wiki](https://github.com/cvhhji/gbl_root_manager/wiki)

A root Android app for installing and managing Canoe and Hawi boot components. It works independently and can manage an existing module installation. Maintained by zaomi.

The platform is detected when the app first opens and retained for that session. Exiting the app manually allows a new detection. Installation, maintenance, and image patching share the Manage page; boot entries and settings have their own pages.

## Platforms

| | Canoe | Hawi |
| --- | --- | --- |
| SoC IDs | `SM8845`, `SM8850`, `SM8850P` | `SM8950`, `SM8975` |
| Firmware source | [gbl_root_canoe](https://github.com/cvhhji/gbl_root_canoe) | [gbl_root_hawi](https://github.com/cvhhji/gbl_root_hawi) |
| Loader source | `abl` | `android_esp` |
| Entry point | Check ABL; use a model-matched older ABL when required | Patch the current slot's own UefiSecApp |
| BDS location | Raw **efisp partition** | File in **qmcs** |
| OTA | Check target entry point and retain the working ABL when needed | Patch the target slot's own UefiSecApp |

Both platforms keep `boot.efi`, tools, and settings in `persist/efisp`. Hawi does not downgrade ABL or copy UefiSecApp between slots. Firmware compatibility and device layout are checked in addition to the SoC.

## Use

Install the APK from [Releases](https://github.com/cvhhji/gbl_root_manager/releases/latest) and grant root. Package: `com.gbl.canoe.hawi`. Requires Android 12 or later and arm64.

1. Open Manage and check the platform, current slot, and component status.
2. For first deployment, open Install, read the device loader, and prepare the entry point. Canoe includes older ABL images matched by device product name; an already working entry is kept.
3. Use maintenance to update BDS and boot tools. On the Images page, Boot image patching reads the current or other slot and can write patches back or generate files only. Custom image patching sits below it, accepts saved images, and saves the results automatically to Downloads.
4. After an OTA and before rebooting, review the target under Post-OTA and select any optional patches needed.

Slot A targets B, and B targets A. Confirmations show the actual target and operations. See [Installation](https://github.com/cvhhji/gbl_root_manager/wiki/Installation) and [OTA](https://github.com/cvhhji/gbl_root_manager/wiki/OTA).

## Optional patches

The first-stage patch changes initial mount verification in `init_boot`, allowing modified checked partitions to be mounted. It supports stock and root-patched images and preserves the rest of the ramdisk.

The vendor_boot patch changes how `oplus_secure_guard_new` is loaded. It is **for OnePlus devices only**; other brands are blocked in both the UI and backend.

Generate-only mode and custom image patching save results in separate directories under `Download/GBLManager/{platform}/Patched/`. Custom image patching preserves the selected source files. See [Images and backups](https://github.com/cvhhji/gbl_root_manager/wiki/Images-and-Backups).

## Settings and logs

Manage menu entries on the Boot entries page. Settings includes appearance options and a saved Chinese / English language selection. Switching language changes the text while keeping the current page and options. Existing `settings.fat` is retained. Operation logs can be viewed, copied, and exported.

Back up input images is **off by default**. When enabled, it saves the image as read, including any existing root changes, under `Download/GBLManager/{platform}/Backups/`. Components and temporary files use private app storage. The modules do not keep partition-image backups.

## Source and builds

This repository contains the Android app, management backend, and payload packaging. EFI, module, and native-tool source remains in the Canoe and Hawi repositories. `sources.lock.json` pins both source commits; builds compile and verify those components before packaging them in the APK.

Local builds require Linux, the Android SDK, JDK 21, and both platform payloads:

```sh
make assets \
  CANOE_PAYLOAD=/path/to/canoe-payload.zip \
  HAWI_PAYLOAD=/path/to/hawi-payload.zip \
  CANOE_REVISION=<40-character-commit> \
  HAWI_REVISION=<40-character-commit>
./gradlew assembleRelease
```

See [Building](https://github.com/cvhhji/gbl_root_manager/wiki/Building) for complete dependencies and component generation.

Adapted from the Android manager in [SuperTurtleDev/gbl_root_canoe](https://github.com/SuperTurtleDev/gbl_root_canoe). The application is GPL-3.0; bundled components retain their own licenses and source provenance.

[License](LICENSE) · [Notices](NOTICE) · [Canoe](https://github.com/cvhhji/gbl_root_canoe) · [Hawi](https://github.com/cvhhji/gbl_root_hawi)
