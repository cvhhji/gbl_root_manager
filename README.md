# EFI Manager

[English](README_en.md) · [下载 APK](https://github.com/cvhhji/gbl_root_manager/releases/latest) · [使用文档](https://github.com/cvhhji/gbl_root_manager/wiki)

在手机上安装和管理 Canoe、Hawi 启动组件的 root 应用。可独立使用，也可管理模块已经部署的启动环境。作者：zaomi。

应用按芯片选择平台，第一次进入时识别，后续沿用本次结果；手动退出后重新识别。安装、日常管理和镜像修补都在“管理”页面，启动项和设置另有入口。

## 两个平台的区别

| | Canoe | Hawi |
| --- | --- | --- |
| SoC 标识 | `SM8845`、`SM8850`、`SM8850P` | `SM8950`、`SM8975` |
| 固件源码 | [gbl_root_canoe](https://github.com/cvhhji/gbl_root_canoe) | [gbl_root_hawi](https://github.com/cvhhji/gbl_root_hawi) |
| Android 加载器来源 | `abl` | `android_esp` |
| 入口处理 | 检查 ABL，必要时使用匹配机型的旧版 ABL | 修补本槽自身的 UefiSecApp |
| BDS 位置 | 刷入 **efisp 分区** | 写入 **qmcs 目录** |
| OTA 处理 | 检查目标入口，需要时保留当前可用 ABL | 处理目标槽自己的 UefiSecApp |

两平台的 `boot.efi`、工具和菜单设置都在 `persist/efisp`。Hawi 不执行 ABL 降级，也不跨槽复制 UefiSecApp。支持的芯片不等于所有固件均兼容，实际操作前还会检查镜像和设备布局。

## 使用

从 [Release](https://github.com/cvhhji/gbl_root_manager/releases/latest) 下载 APK，安装后授予 root。包名为 `com.gbl.canoe.hawi`，最低 Android 12，仅支持 arm64。

1. 打开“管理”，确认平台、当前槽位和组件状态。
2. 首次部署进入“安装”，读取本机加载器，按提示准备入口并安装。Canoe 内置匹配机型的旧 ABL；已有入口可用时跳过替换。
3. 已有环境在“管理”中更新 BDS 和启动工具。“镜像修补”页上方是“启动镜像修补”，读取当前槽或另一槽，可写回对应分区，也可只生成文件；下方的“自选镜像修补”导入保存的镜像，修补后自动保存到下载目录。
4. OTA 完成、重启前，在“OTA 后操作”中检查目标槽位，再选择所需附加修补。

当前为 A 时另一槽显示 B，当前为 B 时显示 A。执行前的确认框会列出目标与处理内容。完整步骤见 [安装与管理](https://github.com/cvhhji/gbl_root_manager/wiki/Installation) 和 [OTA 更新](https://github.com/cvhhji/gbl_root_manager/wiki/OTA)。

## 可选修补

first-stage 修补 Android 首次挂载阶段的校验，使修改过、受校验的分区也能挂载。兼容官方和 root 修补后的 `init_boot`，保留其他 ramdisk 内容。

vendor_boot 修补用于处理 `oplus_secure_guard_new` 的加载，**仅限一加设备使用**。其他品牌不会显示可执行的修补入口，后端也会拒绝该操作。

“启动镜像修补”的“只生成镜像”和“自选镜像修补”都会将结果保存到 `Download/GBLManager/{平台}/Patched/` 下的独立目录。自选镜像只处理导入文件，保留原文件。具体说明见 [镜像修补与备份](https://github.com/cvhhji/gbl_root_manager/wiki/Images-and-Backups)。

## 启动项、设置和日志

启动项页面用于管理菜单条目；设置中可以调整主题，并在中文和 English 之间切换。语言选择会保存，只改变文字，保留当前页面和功能选项。已有 `settings.fat` 会保留。应用日志可查看、复制和导出，反馈问题时请附上操作对应的日志。

“备份修补前镜像”在设置中，**默认关闭**。开启后保存读取时的原镜像到 `Download/GBLManager/{平台}/Backups/`，包括已有 root 的镜像。运行组件和临时文件使用应用私有目录。模块没有分区镜像备份开关。

## 源码与构建

本仓库维护 Android 应用、管理后端和组件封装。EFI、模块和原生修补工具仍在 Canoe、Hawi 两个源码仓库。`sources.lock.json` 固定两份源码提交，构建时分别编译、核对组件后封装进 APK。

本地构建需要 Linux、Android SDK、JDK 21，以及两平台导出的组件包：

```sh
make assets \
  CANOE_PAYLOAD=/path/to/canoe-payload.zip \
  HAWI_PAYLOAD=/path/to/hawi-payload.zip \
  CANOE_REVISION=<40位提交号> \
  HAWI_REVISION=<40位提交号>
./gradlew assembleRelease
```

完整依赖和组件生成见 [构建指南](https://github.com/cvhhji/gbl_root_manager/wiki/Building)。

参考 [SuperTurtleDev/gbl_root_canoe](https://github.com/SuperTurtleDev/gbl_root_canoe) 的 Android 管理器，按本项目两平台布局适配。应用使用 GPL-3.0，组件保留各自许可和来源记录。

[许可证](LICENSE) · [来源说明](NOTICE) · [Canoe](https://github.com/cvhhji/gbl_root_canoe) · [Hawi](https://github.com/cvhhji/gbl_root_hawi)
