<h1 align="center">S Picture</h1>

<p align="center"><b>简体中文</b> · <a href="readme/README.en.md">English</a></p>

<p align="center">
  <b>把手机与家中的照片，装进同一个清爽的瀑布流相册</b><br>
  浏览本机影像 · 直连家庭 NAS · 无感自动备份 · 隐私加密保护
</p>

<p align="center">
  <a href="https://github.com/LinnBenson/S-Picture/releases/latest"><img src="https://img.shields.io/github/v/release/LinnBenson/S-Picture?label=%E6%9C%80%E6%96%B0%E7%89%88%E6%9C%AC&color=23527c" alt="最新版本" /></a>
  <a href="https://github.com/LinnBenson/S-Picture/releases/latest"><img src="https://img.shields.io/badge/Android-11%2B%20(arm64)-3ddc84?logo=android&logoColor=white" alt="Android 11+" /></a>
  <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache%202.0-blue.svg" alt="Apache 2.0" /></a>
</p>

<p align="center">
  <img src="readme/01-waterfall-light.png" width="23%" alt="原比例瀑布流" />&nbsp;
  <img src="readme/02-albums-nas.png" width="23%" alt="本机与网络相册" />&nbsp;
  <img src="readme/03-timeline-dark.png" width="23%" alt="深色模式与时间线" />&nbsp;
  <img src="readme/04-backup-settings.png" width="23%" alt="相册自动备份" />
</p>

---

**S Picture** 是一款干净、顺手的 Android 相册应用。它不投广告，不追踪你的使用习惯，也不需要你在服务器上额外部署任何套件——打开就能舒服地翻看手机里的日常照片，或是直接连上家里的 NAS 回顾多年珍藏。

## 为什么你会喜欢它

### 🖼️ 让每张照片按原本的比例舒展
- **瀑布流与时间线随心切换**：竖拍的人像、横拍的山海、宽画幅的旅途瞬间，在瀑布流中错落排开，不再被硬裁成千篇一律的方格；想按日子回顾时，一键即可切回按年、月、日排列的时间线。
- **把屏幕留给画面**：在瀑布流中双指一捏就能自由增减列数；拖动右侧时间滑轨可快速穿梭到任意年月。开启「瀑布流全屏浏览」后，上滑自动收起顶栏与底栏，沉浸感拉满。

### ☁️ 手机与家中 NAS，在一个相册里团聚
- **零服务端负担**：支持通过 **SMB**、**WebDAV**、**SFTP** 直接连接你的 NAS 或个人服务器，按原有文件夹浏览照片与视频。
- **在家出门无缝衔接**：同一个网络相册可以保存多个连接地址（如家里局域网地址与外网地址），每次打开时自动挑选最快能连上的线路。
- **扫码即享**：长按网络相册即可生成分享二维码，新手机或家人的设备扫一下就能直接连上相册。

### 🔄 静默自动备份，安心给手机腾空间
- **后台省心同步**：选定一个网络相册作为备份位置，勾选需要保护的本机相册，照片与视频就会在后台自动备份（默认仅使用 Wi-Fi），换新机时也能一键双向同步找回。
- **安全释放本机空间**：手机存储告急时，使用「释放已备份空间」，应用会先逐一核对服务器上的副本完好无损，确认后再清理本机原件；日后需要时可随时恢复回手机。

### 🔒 恰到好处的隐私分寸
- **相册隐藏与加锁**：长按任意相册即可隐藏或加上指纹/面容锁。
- **跨设备加密相册**：重要私密影像可移入独立加密相册，并支持设置专属密码加密备份到服务器，多台设备之间也能安全同步。
- **临时开放 1 分钟**：想把某张加密照片发给朋友，又怕还原回普通相册后忘了删？选择「开放读取 1 分钟」，分享完应用会自动清理临时明文副本。

### 🎞️ 随手修图，也不挑格式
- **轻量好用的编辑工具**：查看照片时随时裁剪、旋转、梯形校正，或用画笔涂抹局部区域打上自然模糊。
- **广泛的格式兼容**：除常见格式外，直接支持实况/动态照片、HDR 照片、TIFF、JPEG XL、动态 AVIF、APNG，可预览相机 RAW（CR3）与 PSD 文件；遇到早期保存的 RMVB、WMV、ASF 等老视频也能流畅解码，还支持**悬浮小窗**边看视频边翻相册。

<details>
<summary>预览照片编辑界面</summary>
<br>
<p>
  <img src="readme/05-photo-editor.png" width="260" alt="照片编辑界面" />
</p>
</details>

---

## 下载与安装

前往 **[GitHub Releases](https://github.com/LinnBenson/S-Picture/releases/latest)** 下载文件名以 `arm64-v8a.apk` 结尾的最新安装包（适用于 Android 11 及以上系统）。

首次打开时授予照片和视频访问权限即可开始使用；需要校验安装包完整性时，可核对同版本附带的 `SHA256SUMS.txt`。

---

## 三步连接网络相册

打开底部的 **「相册」** 页，点击右上角 **＋**，选择你的服务器协议即可：

| 连接方式 | 填写说明 |
| :--- | :--- |
| **SMB** | 适合家庭局域网共享。填写服务器地址与账号密码，直接勾选共享文件夹。 |
| **WebDAV** | 适合远程访问。填写完整的 `https://` 目录地址（如 `https://nas.example.com/dav/photos/`）与登录信息。 |
| **SFTP** | 填写主机、端口与用户名，支持密码或导入私钥登录（首次连接请核对服务器指纹）。 |

> **小贴士**：照片数量很多时，连上后可长按网络相册选择 **「生成缩略图」**。当你正在翻看照片或看视频时，缩略图任务和后台备份都会自动让出网速，不会卡住当前浏览。

<details>
<summary><b>📖 更多实用技巧与使用须知（点击展开）</b></summary>

- **快捷手势**：双击页面标题或底部当前选中的导航图标可立即回到顶部；长按相册名称区域可自由拖动排序；隐藏的相册可在「相册 → 更多」中找回。
- **二维码安全提醒**：网络相册的分享二维码中包含连接地址与已保存的登录密码（不含 SFTP 私钥），**能看到二维码的人即可读取密码**，请仅当面展示给可信的人或自己的设备。
- **网络文件删除提醒**：直接删除网络相册中的文件**不会**经过手机回收站，请确认后再执行删除或移动。
- **多地址与同名相册**：网络相册的「地址管理」支持添加并拖动排序多个指向**同一份目录**的地址；备份相册在服务器上按相册名称建立子目录，若本机有同名相册建议先改名区分。
- **加密备份升级提示**：`2.2.2` 版本起加密备份使用独立的保留目录 `ns_EncryptedPhotoAlbum`（请勿手动修改其中的 `vault.info` 和 `deleted/`），共用同一加密备份的多台设备请统一保持在最新版本后再开启同步。

</details>

<details>
<summary><b>🛠️ 从源码构建（开发者参考）</b></summary>

项目使用 Java 17，需安装 Android SDK 36、NDK `27.1.12297006` 与 CMake `3.22.1`。在仓库根目录执行：

```sh
./gradlew :app:assembleRelease
```

首次构建会自动下载并校验 `libtiff` 与 `IJG JPEG` 源码（如需离线构建，可将 `tiff-4.7.1.tar.gz` 与 `jpegsrc.v9f.tar.gz` 放入 `.gradle/third-party/`）。构建产物位于 `app/build/outputs/apk/release/`，签名后即可安装（不同签名的安装包无法直接覆盖安装官方发布版）。

</details>

---

## 语言、隐私与开源许可

- **多语言界面**：内置简体中文、繁體中文、English、日本語、한국어 五种界面语言，可在设置中自由切换。
- **纯净隐私承诺**：无账号体系、无广告、无第三方行为统计。你随时可在应用内「设置 → 关于 S Picture」离线查阅完整的[隐私政策](app/src/main/assets/about/privacy.txt)、[用户协议](app/src/main/assets/about/terms.txt)与[第三方开源许可](app/src/main/assets/licenses/)。
- **反馈与联系**：如有使用建议或疑问，欢迎发邮件至 [service@todu.io](mailto:service@todu.io)（发送截图前请留意遮挡个人隐私信息，切勿发送密码、私钥或相册分享二维码）。
- **开源协议**：本项目基于 [Apache License 2.0](LICENSE) 开源。
