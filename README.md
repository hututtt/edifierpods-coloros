# EdifierPods ColorOS（hututtt fork）

漫步者耳机 ColorOS 原生整合模块的二改 fork：增加**双设备控制通道租约**，
耳机双连时「哪边操作、主动权给哪边」，与小米侧
[EdifierPods-HyperOS](https://github.com/hututtt/EdifierPods-HyperOS) 配套。

📦 **下载**：一加/ColorOS 下本仓库 [Releases](https://github.com/hututtt/edifierpods-coloros/releases) 的
`EdifierPods-ColorOS-v*.apk`（别下原项目包，签名不同且无租约）；
小米去 [hututtt/EdifierPods-HyperOS](https://github.com/hututtt/EdifierPods-HyperOS/releases) 下 `EdifierPods-v*.apk`。

## 二改要点（相对原项目）

改动集中在 `EdifierSession.java` 与 `MainActivity.java`，原有弹窗/流体云/控制中心/
音量面板降噪/空间音频联动保持不变。

- **双设备租约**：闲置 180s 让出 SPP 通道；播放/点按接管；被占点按排队（TTL 600s），
  接管后自动执行；官方 App 打开自动让位保留。
- **stale OWNED 修复**：写后 2.5s 无回帧判被占并接管重试；45s 无帧探活；
  播放接管周期重试；排队提示改模块界面显示。
- **手动点按最高优先级**：持有方持有 3s 放开 7s 窗口（周期 10s），点按方约 800ms 持续探针抓窗接管，
  数秒内生效，最后点按者赢，播放优先降为次级。
- **窗口自愈防抢回**：窗口内丢通道视为对方接管，绝不抢回；周期死亡自动重排。
  （反向接管修复已发布，尚待双机复测；一加夺小米已真机验证。）

## 功能

已合并上游 v1.0.2：LDAC/LHDC 18 组编码协议与双设备互斥修复、96/192kHz 采样率协商、流体云两段式点击。原有连接弹窗、控制中心电量、音量面板降噪、设置页、空间音频联动保持不变。
fork 新增：双设备租约、被占排队与接管提示、手动点按最高优先级。

## 双设备租约

与小米侧同参数：3s 持有/7s 窗口、约 800ms 持续探针直到确认/TTL（无稀疏回落）、300s 覆盖/抑制、600s 意图 TTL。窗口内不提前 reclaim；SPP 与 BLE GATT 两种传输都开窗；connect 阻塞有看门狗超时打断，且窗口/监控定时器在独立线程运行，不会被阻塞的 connect 冻住。
哪边播放/点按哪边控制，闲置让出，被占排队。只装一边时另一台原版可能长期占通道。

## 适用

- 手机：一加 13 / ColorOS 实测；ColorOS 16/17、Root + LSPosed（LibXposed API 102）
- 耳机：Lolli Pro 5 双连小米 MIX Flip 2 实测；租约不挑型号，仅此型号验证过

## 安装

1. **先卸载原版**（fork 签名不同，包名相同不能覆盖）。
2. 下载 fork APK 安装（fork 版本间同签名可覆盖）。
3. LSPosed 启用，勾选作用域：`com.android.bluetooth`、`com.heytap.mydevices`、
   `com.oplus.wirelesssettings`、`com.android.settings`、`com.android.systemui`、
   `com.heytap.accessory`、`com.edifier.edifierconnect`、`com.oplus.melody`。
4. 重启手机，连接耳机核对弹窗/流体云/降噪。

## 已知限制

- 关于页已删上游致谢列表，致谢见仓库 LICENSE/README 上游链接。
- 无意图的非持有方不后台重探；对方断开后需点按/播放/刷新夺回。
- 接管延迟数秒、最长约 10s；与原版不能共存覆盖。

## 构建

无 Gradle，用 `build-fork.sh`（aapt2/javac/D8/zipalign/apksigner），签名走环境变量：

```sh
KS_PATH=/path/to/keystore KS_PASS=... KS_ALIAS=... ./build-fork.sh
```

## 版本

与 [Releases](https://github.com/hututtt/edifierpods-coloros/releases) 说明、应用内更新说明同步：

- **v1.2.0**：双机接管修复——窗口改 3s 持有/7s 放开，窗口与监控定时器迁独立线程（不再被阻塞 connect 冻住），排队意图执行后显式重排窗口周期，窗口开/关/reclaim 每次必打日志，监控每 30s 打租约状态摘要。
- **v1.1.2**：整合页删除与主页右上角快捷菜单重复的条目（两种界面都删，只留恢复默认）；更新说明换成本 fork 的版本历史，删上游硬编码。
- **v1.1.1**：双机接管深修（释放窗口加密加宽）；关于页删致谢列表。
- **v1.1.0**：合并上游 v1.0.2（LDAC/LHDC、采样率协商、流体云两段式点击），保留双设备租约。
- **v1.0.6**：关于页链接与检查更新改指向本仓库，点击跳转。
- **v1.0.5**：修复接管后被抢回；释放窗口自愈。
- **v1.0.4**：手动点按最高优先级，哪边点哪边接管。
- **v1.0.3**：修复点按/播放不接管；排队提示改界面显示。
- **v1.0.2**：双设备控制通道租约。签名与原版不同，需卸载原版重勾作用域。

上游：[Panda35064/edifierpods-coloros](https://github.com/Panda35064/edifierpods-coloros)（GPL-3.0），本 fork 同协议发布。
