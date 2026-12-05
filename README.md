# RayNeo iO 眼镜桥接模块

在高德地图开始步行或骑行导航后，手机上的 LSPosed 模块可以唤起雷鸟 App 的导航，让路线显示在眼镜上。模块还支持把飞书日程和待办分别同步到眼镜原生的日历和待办列表。驾车导航已停用。

## 实测版本

模块依赖这些 App 的内部接口，升级其中一个就可能需要重新适配。以下是开发设备使用的组合，其他版本尚未验证。

| 组件 | 版本 | 用途 |
| --- | --- | --- |
| 雷鸟 iO 眼镜 | Strix OS **1.0.7.22** | 眼镜端显示 |
| 雷鸟 Android App | **1.0.36**（554），com.rayneo.venus.pub | 连接眼镜并发送导航、日历和待办 |
| 高德地图 | **17.00.0.2009** | 从手机开始步行或骑行导航 |
| 飞书 | **7.75.17**（7751750），com.ss.android.lark | 读取当前账号的日程和待办，飞书适配器检查此版本号 |
| 手机环境 | **Android 14 或更高版本**，已配置 LSPosed | 导航进程间通信 |
| 桥接模块 | **0.2.56**（60） | 安装在手机上 |

## 下载与使用

1. 在手机安装兼容版雷鸟 App，登录、连接眼镜，先确认官方功能可用。[下载雷鸟 1.0.36 原签名 APK](https://github.com/fuckshell/rayneo-io-bridge/releases/download/v0.2.56/RayNeo-1.0.36-554.apk)
2. 安装桥接模块，在 LSPosed 启用它，勾选雷鸟 App 和高德地图。使用飞书同步时再勾选飞书。重启所选 App，使模块生效。公开版使用独立签名，已有同包名开发版的手机无法直接覆盖安装。[下载桥接模块 0.2.56](https://github.com/fuckshell/rayneo-io-bridge/releases/download/v0.2.56/rayneo-io-bridge-0.2.56.apk)
3. 在高德地图选择目的地，点步行或骑行并开始导航。应能在眼镜看到路线，退出高德导航后眼镜应随之退出。

**飞书首次部署还需要设备配置。** 雷鸟和飞书各自的私有目录都需要一份与本机应用 UID 对应的 feishu-peer-v1。待办还依赖 feishu-task-scope-v1，用本机登录用户、租户及该账号任务列表的核对结果来限定读取范围。单装 APK 无法完成这一步，发布包不含个人账号配置或一键部署工具。

天气适配可以使用手机定位，天气查询会将经纬度发送给 Open-Meteo。全天智记的电脑同步和微信端查询由独立项目提供，需要另行部署。[rayneo-phone-agent](https://github.com/fuckshell/rayneo-phone-agent)

## 校验与构建

两个 APK 均发布在 Release 附件中。雷鸟 APK 保留厂商签名及原包内的地图、推送 SDK 配置。其签名证书 SHA-256 为 a5bd909475e5c7441e0ef48ff7ee69efbc594808a60b470a4feb6d30b0340883。

| 文件 | 文件 SHA-256 |
| --- | --- |
| RayNeo-1.0.36-554.apk | 57152458e4f8de32625c0ffaca351315238c6e09460c3729683a47425fc7793e |
| rayneo-io-bridge-0.2.56.apk | 51424049b82c1c5537adc39c1f15337bdcf9a45cf3c24521578327f67ea50cbb |

源码项目配置为 Android SDK 34、Android Gradle Plugin 8.7.3 和 Xposed API 82。使用 JDK 17、Gradle 8.9 可从项目根目录运行 gradle assembleDebug。发布 APK 已用 Android SDK 工具从公开源码编译并通过签名校验，导航测试通过 29 项断言；本次未单独验证 Gradle 构建或在新手机上复测公开签名版。
