<div align="center">
  <img src="https://count.getloli.com/@xiaoan?theme=random&padding=7&offset=0&align=top&scale=1&pixelated=1&darkmode=auto" alt="访问计数" />
  <h3 align="center">Ciallo～(∠・ω< )⌒★</h3>
# 喵盒

免 Root Android 应用容器。当前源码版本 **1.0.1（93）**，包名 `io.box.nya`；修复广播 PendingIntent 路由与远程 Provider 的单 guest 进程承接。它不创建真实 remote process，也不覆盖 remote Service 或完整推送链。

## 使用

1. 打开“应用”或“模块”页，点击 **导入 APK**。在文件管理器中直接单选一个 APK、APKS、XAPK 或未加密 APKM，无需改名或解压。多 APK 需 Android 16 及以上，也可从已安装应用整组导入或多选同一套原始 APK。不要混选归档与 APK；不支持加密、OBB、额外安装时资源包和隔离分包。
2. 使用模块时，打开模块开关，在“设置作用域”中勾选目标应用。Legacy 声明 `82+` 等同最低等级 82；隔离式功能包暂不支持。
3. 在“应用”页点击 **启动**。修改模块开关或作用域后，需要重新启动目标应用。
4. 顶部搜索按钮可按名称或包名查找已导入条目；月亮按钮切换明暗，“设置 → 主题设置”可调整配色和缩放。
5. 在“设置”中点击“清理历史会话”，确认后删除已结束的会话记录；正在运行的会话保留。
6. 首次打开会提示申请常用权限和悬浮窗权限；悬浮窗由系统设置单独授权，也可在“设置 → 权限管理”中查看和补充。
7. 排查加载卡点时，重新启动后在卡点停留约90秒，再回喵盒导出最近一次诊断；本版采集启动后的前五分钟。

## 构建

环境：Windows / PowerShell、JDK 17、Android SDK Platform 36、Build-Tools 34.0.0、NDK 29.0.14206865。

```powershell
git clone https://github.com/xiaoan200/nya-box.git
cd nya-box
./tools/bootstrap.ps1
./gradlew.bat :app:assembleDebug
```

初始化脚本会下载 CMake 和 Ninja。SDK 不在默认目录时，将初始化命令换为 `./tools/bootstrap.ps1 -AndroidSdk 'D:/Android/Sdk'`。

调试包输出：`app/build/outputs/apk/debug/app-debug.apk`。

构建 Release 包并检查 lint：

```powershell
./gradlew.bat :app:assembleRelease :app:lintRelease
```

输出：`app/build/outputs/apk/release/app-release-unsigned.apk`。使用 SDK 的 `zipalign` 和 `apksigner` 对齐、签名后安装；覆盖升级需保持原签名。仓库不包含签名私钥。
