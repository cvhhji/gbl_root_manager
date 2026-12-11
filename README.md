# EFI Manager

独立 Android root 应用，自动识别 Canoe（SM8845 / SM8850）与 Hawi（SM8950 / SM8975），用于部署和管理启动组件、启动项、OTA 保留、first-stage 与 vendor_boot 修补。无需预先安装模块。

包名为 com.gbl.canoe.hawi，沿用固定正式版签名。首次识别的平台会保留到手动退出；部署和后续更新都在管理页面操作。日志可在应用内查看和导出。

管理页可切换安装、管理和镜像修补。安装按平台逐项显示加载器、BDS 和启动入口；Hawi 自动处理当前槽自身的 UefiSecApp。独立镜像修补的选项与完整安装和 OTA 处理分开，可写回所选分区或只生成文件。生成文件通过系统下载服务保存到 Download/GBLManager，按平台、时间和槽位分目录，写入后校验摘要，不覆盖此前结果。

设置中的“备份修补前镜像”默认关闭，开启后才将本次修改前的镜像保留在下载目录下对应平台的 Backups 文件夹。备份按读取时原样保存，支持保留 root 镜像。运行组件、配置挂载点和临时事务文件保存在应用私有目录，操作成功或恢复成功后清理事务文件；恢复失败时保留临时数据以便处理。应用与模块共用内存中的操作锁，Canoe 的另一槽处理状态保存在 persist/efisp，Hawi 的应用处理状态保存在应用私有目录。

组件状态位于管理入口下方；OTA 后处理与其附加修补选择在同一分组中。界面槽位统一显示 A、B，另一槽和 OTA 目标自动取当前槽的相反槽位。关于应用显示作者 zaomi，并可打开当前平台对应的源码仓库。

first-stage 修补 init_boot 中 Android 首次挂载阶段的校验，兼容官方和 root 修补后的镜像。vendor_boot 修补仅限一加设备，会移除恢复模块列表中的 oplus_secure_guard_new 并加入启动黑名单；其他品牌在界面和执行后端均禁止此项。应用和两平台启动菜单均不包含可选的 EFI 文件签名校验功能。

Android 启动项直接加载 boot.efi。应用和固件均已移除电脑配对限制及启动包装器；Hawi 同时移除旧驻留驱动入口。OTA 重复处理判断仅保存在应用自己的运行目录，模块不再生成 .ota-hawi_a 或 .ota-hawi_b。更新组件时会清理这些旧文件。

应用仓库独立于 [Canoe](https://github.com/cvhhji/gbl_root_canoe) 和 [Hawi](https://github.com/cvhhji/gbl_root_hawi)。两平台分别导出自己的组件包，应用合并两份经过来源与 SHA256 核验的组件。

Canoe 保留 raw efisp 与 persist/efisp；Hawi 读取 android_esp，更新 uefisecapp 和 qmcs 中的文件。配置位于 persist/efisp/settings.fat，已有文件不会自动格式化。

Canoe 组件内置原仓库的旧版 ABL，应用与模块共用按 ro.product.name 精确匹配、内置优先和 SHA256 校验的获取逻辑。当前 ABL 不能加载 efisp 时自动查找内置镜像，缺失时可从同一仓库获取或手动选择；复查加载能力后沿用部署流程降级当前槽位。boot.efi 使用当前系统的加载器生成，旧版 ABL 仅用于恢复入口。Hawi 不执行 ABL 降级。

在各固件仓库提交经审核的源码后，执行 make target_android_app_payload，分别取得 canoe-payload.zip 和 hawi-payload.zip。应用仓库使用 CANOE_PAYLOAD、HAWI_PAYLOAD、CANOE_REVISION、HAWI_REVISION 执行 make assets；revision 必须是完整 40 位提交号。应用打包时从本仓库加入应用后端并记录应用提交号。然后配置正式签名环境并执行 make build。源码不包含发布私钥或上游 APK 中的预编译组件。

参考 [SuperTurtleDev/gbl_root_canoe](https://github.com/SuperTurtleDev/gbl_root_canoe) 的 Android 管理器，按两平台现有布局适配。来源固定在 71e6898e7e548ee86aa3a0c587e24798e19035ee；详见 NOTICE 与 LICENSE。
