<p align="center">
  <img src="app/src/main/res/drawable-nodpi/ic_launcher_art.png" width="112" alt="TrashVPN 图标">
</p>

<h1 align="center">TrashVPN</h1>
<p align="center">简体中文 · <a href="README.en.md">English</a> · <a href="README.fa.md">فارسی</a></p>
<p align="center"><a href="https://github.com/FuckGFWall/trashvpn-android/releases">下载</a> · <a href="LICENSE">GPL-3.0</a></p>

**TrashVPN** 是一款第三方 Cloudflare WARP Android 客户端，使用 Mihomo 内核，支持自动注册、节点优选和节点导出。

支持 **Android 8.0+**。

## 功能

- **多种协议**：WireGuard（WG）、AmneziaWG（AWG）、MASQUE（HTTP/3）和 WARP-in-WARP（GOOL）。
- **自动注册与节点优选**：注册 WARP 身份，筛选可用节点，也可以手动选择节点并测试延迟。
- **自动选择稳定节点**：优选不会启动系统 VPN。并发粗筛后，在同一个 Mihomo 内核中做多次 HTTPS 精筛及复测，优先考虑成功率和稳定性，再比较 P90 和平均耗时。真正连接后仍会单独验证，不可用时会尝试下一节点。
- **MASQUE (H3) 优选**：先测试历史成功节点和已知网关，再交错抽样两个 WARP IPv4 网段。暂停后可继续原计划；长按「继续优选」也可选择「重新优选」，从新样本开始。
- **WARP-in-WARP 优选**：在主页选 WARP-in-WARP 后，进入「设置 → 连接协议」选择内外层的 WG 或 AWG（默认 WG → WG，仅 IPv4）。先选外层，再通过该外层串行验证内层。按 Windows 的候选和排序策略，先确认 HTTPS 能走通 WARP，再测 UDP DNS 请求丢失率和 RTT，并在至少 2 秒后复测完整 128 KiB 载荷。低、中、高每层的网络探测预算分别为 22、38、58 秒；优选不启动系统 VPN。缓存和续扫计划按层协议和外层端点隔离。
- **路由分流**：默认使用内置的中国分流规则，无需先下载。首页可切换「全局 / 分流」，也可在「设置 → 路由」切换到俄罗斯或伊朗。切换国家会清理旧国家的下载缓存，并从 [TrashVPN Rules](https://github.com/FuckGFWall/trashvpn-rules) 获取所选国家的规则；也可手动更新，应用会定期后台检查。已连接时使用系统 VPN 下载；未连接时先直连，失败后用可用的缓存节点重试，不启动系统 VPN。所选国家的规则不可用时暂按全局处理。
- **节点导出**：将有效缓存节点导出到兼容的客户端。
- **连接设置**：支持调整优选强度、MTU 和 DNS。
- **IPv4 / IPv6**：在「设置 → 网络 → 地址族」切换，默认 IPv4。AWG、WG 和 MASQUE 的节点与隧道流量均使用所选地址族，节点缓存、续扫进度和自定义 DNS 分开保存。IPv6 模式要求当前网络支持 IPv6，仅支持 IPv4 的网站可能无法访问。WARP-in-WARP 仍只支持 IPv4。
- **多语言**：简体中文、繁體中文、English 和 فارسی。

## 安装与使用

1. 前往 [Releases](https://github.com/FuckGFWall/trashvpn-android/releases) 或 [软件官网](https://itmanager.top/download.html) 下载 APK。
2. 打开应用，等待软件自动完成注册和优选。
3. 选择节点并连接；首次连接时，请在 Android 系统提示中允许 VPN 连接。

## 开发与构建

需要 JDK 17 和 Android SDK Platform 36。可使用 Android Studio 打开项目，或在 Windows 上运行：

```powershell
powershell -ExecutionPolicy Bypass -File .\tools\fetch-mihomo.ps1
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
```

脚本会下载所需的 Mihomo Android 依赖并校验其 SHA-256。调试 APK 输出在 `app/build/outputs/apk/debug/`。

## 鸣谢

- [Oblivion](https://github.com/bepass-org/oblivion) 提供的快速WARP注册思路
- [TrashVPN for iOS](https://github.com/FuckGFWall/trashvpn-ios) 提供的UI参考
- [TrashVPN for Windows](https://github.com/FuckGFWall/trashvpn-windows) 提供的优选思路

## 许可证

本项目采用 [GNU General Public License v3.0](LICENSE) 发布。
