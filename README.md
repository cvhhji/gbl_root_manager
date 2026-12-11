# EFI Manager

独立 Android root 应用，自动识别 Canoe（SM8845 / SM8850）与 Hawi（SM8950 / SM8975），用于部署和管理启动组件、启动项、OTA 保留、first-stage 与 vendor_boot 修补。无需预先安装模块。

应用仓库独立于 [Canoe](https://github.com/cvhhji/gbl_root_canoe) 和 [Hawi](https://github.com/cvhhji/gbl_root_hawi)。两平台分别导出自己的组件包，应用合并两份经过来源与 SHA256 核验的组件。

Canoe 保留 raw efisp 与 persist/efisp；Hawi 读取 android_esp，更新 uefisecapp 和 qmcs 中的文件。配置位于 persist/efisp/settings.fat，已有文件不会自动格式化。

在各固件仓库提交经审核的源码后，执行 make target_android_app_payload，分别取得 canoe-payload.zip 和 hawi-payload.zip。应用仓库使用 CANOE_PAYLOAD、HAWI_PAYLOAD、CANOE_REVISION、HAWI_REVISION 执行 make assets；revision 必须是完整 40 位提交号。应用打包时从本仓库加入应用后端并记录应用提交号。然后配置正式签名环境并执行 make build。源码不包含发布私钥或上游 APK 中的预编译组件。

参考 [SuperTurtleDev/gbl_root_canoe](https://github.com/SuperTurtleDev/gbl_root_canoe) 的 Android 管理器，按两平台现有布局适配。来源固定在 71e6898e7e548ee86aa3a0c587e24798e19035ee；详见 NOTICE 与 LICENSE。
