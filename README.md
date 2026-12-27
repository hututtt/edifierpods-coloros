# EdifierPods ColorOS（hututtt fork）

漫步者耳机在 ColorOS 上的原生整合 LSPosed 模块的**二改 fork**：
在原项目基础上增加**双设备控制通道租约**，让耳机双连两台手机时
「哪边操作、主动权给哪边」，与小米侧
[EdifierPods-HyperOS](https://github.com/hututtt/EdifierPods-HyperOS) 配套使用。

📦 **下载哪个包**：一加/ColorOS 下本仓库 [Releases](https://github.com/hututtt/edifierpods-coloros/releases)
里的 `EdifierPods-ColorOS-fork-v*.apk`（最新版 v1.0.5-fork4，不要下原项目 Panda35064 的包，
签名不同且没有双设备租约）；小米手机不要下这个，去配套仓库
[hututtt/EdifierPods-HyperOS](https://github.com/hututtt/EdifierPods-HyperOS/releases) 下 `EdifierPods-v*.apk`。

> **Fork 说明**：本仓库 fork 自
> [Panda35064/edifierpods-coloros](https://github.com/Panda35064/edifierpods-coloros)
> （GPL-3.0，署名与协议保留）。本页只讲 fork 二改了什么，原项目见文末「上游项目」。fork 版签名与原版不同，
> 安装前需先卸载原版、装本版后重新勾选 LSPosed 作用域。

## 为什么二改

漫步者耳机的 SPP 控制通道同一时间只认一个主人。耳机双连一加 + 小米时，
先占通道的一台能调降噪，另一台点按命令被耳机沉默忽略、界面无任何提示，
看起来像模块坏了。原项目没有双设备协调逻辑，本 fork 补上租约机制，
并与小米侧 fork 遵守同一套规则。

## 二改内容（相对原项目）

改动集中在 `EdifierSession.java`（会话/租约逻辑）与 `MainActivity.java`（提示反馈），
原项目的弹窗、流体云、控制中心、音量面板、空间音频联动等功能保持不变。

### 1. 双设备控制通道租约（fork1）

- **闲置让出**：无本机播放满 180 秒且 300 秒内无手动操作，主动释放 SPP 通道。
- **播放/点按接管**：本机开始播放或点按控件时立即尝试接管；
  被占时点按先排队（意图 TTL 600 秒），接管成功后自动执行。
- **被占判定**：SPP 连上但 3.5 秒无任何回帧判定为被另一台占用，
  关闭 socket 按 15/30/60 秒克制重探，不与对方互抢。
- 官方 Edifier Connect 打开时自动让位的原有逻辑保留且优先。

### 2. stale OWNED 修复（fork2，真机发现）

真机现象：一加曾经拥有通道（电量读得到），小米接管后一加点按/播放都无反应、无提示。
根因是会话状态停留在 OWNED、握着沉默 socket，排队/接管路径（前提为非 OWNED）永不触发。修复：

- **写后确认看门狗**：写帧+读回 2.5 秒无回帧 → 判定被占、排队意图、关 socket 接管重试。
- **存活探测**：OWNED 但 45 秒无帧 → 发 ANC 查询探活，沉默即转被占。
- **播放接管重试**：播放中未拥有则周期重试接管（覆盖会话建立时已在播放的情况）。
- **排队提示改 UI 显示**：蓝牙进程发的 toast 在 ColorOS 不可靠，
  改经状态事件由模块界面进程弹出「另一台设备控制中，已排队」等提示。

### 3. 手动点按最高优先级（fork3）

规则升级为「哪边点哪边赢」，哪怕对方正在播放（播放优先降为次级）：

- **让出窗口（yield-window）**：持有方每持有 12 秒主动释放通道约 3 秒
  （周期 15 秒），无人接管立即收回；播放中、手动覆盖期照常开窗。
- **force-takeover**：点按方排队意图并每 1 秒重试握手抓住窗口，
  接管成功立即执行并播报，提示「正在接管控制…/已接管控制」。
  典型数秒、最长约 15 秒生效。
- **最后点按者赢**：手动接管后 300 秒覆盖期内对方播放不抢回；
  对方再点按则由对方赢。

### 4. 窗口自愈与防抢回（fork4，真机发现）

真机现象：一加夺小米成功后，小米点按夺不回。修复：

- 窗口内丢通道一律视为对方手动接管：进被占状态、抑制本机播放接管 300 秒、
  清除残留意图，**绝不抢回**；只有本机新点按能夺回。
- yield-window 周期自愈：socket 暂时缺失时重试排窗、窗口内在途帧不翻回 OWNED、
  取消路径清理标记、监控发现周期死亡自动重排；点按推迟开窗设 5 秒硬上限，
  被切断的未确认写重新排队。

> 注：fork4 的反向接管修复已发布，尚待双机真机复测确认；
> 一加夺小米（fork3）已真机验证可播报生效。

## 支持功能

原项目的 ColorOS 原生整合保持不变：连接弹窗、流体云胶囊、控制中心电量、
音量面板降噪、设置页、空间音频联动等（细节见上游项目）。
fork 新增：双设备租约共存、被占排队与接管提示、手动点按最高优先级。

## 适用与实测

- 手机：一加 13 / ColorOS，真机实测；原项目要求 ColorOS 16/17、
  Root + LibXposed API 102 的 LSPosed。
- 耳机：漫步者 Lolli Pro 5 双连小米 MIX Flip 2 场景实测；
  原项目机型目录见上游仓库，fork 租约逻辑不挑型号，
  但仅 Lolli Pro 5 验证过双设备行为。

## 安装（fork 版）

1. **先卸载原版** EdifierPods-ColorOS（fork 签名不同，不能覆盖；包名相同
   `io.github.panda35064.edifierpods`）。
2. 从 [Releases](https://github.com/hututtt/edifierpods-coloros/releases) 下载 fork APK 安装
   （fork 各版本之间同签名，可覆盖升级）。
3. LSPosed 启用模块，重新勾选作用域：
   `com.android.bluetooth`、`com.heytap.mydevices`、`com.oplus.wirelesssettings`、
   `com.android.settings`、`com.android.systemui`、`com.heytap.accessory`、
   `com.edifier.edifierconnect`、`com.oplus.melody`。
4. 重启手机（或重启相关作用域进程），连接耳机核对弹窗/流体云/降噪控制。

## 与小米 EdifierPods 配合双连

小米侧装配套 fork：
[hututtt/EdifierPods-HyperOS](https://github.com/hututtt/EdifierPods-HyperOS)。
两边租约参数一致（12 秒持有/3 秒窗口、1 秒 force 重试、300 秒覆盖/抑制、
600 秒意图 TTL）：哪边播放/点按哪边控制，闲置自动让出，被占点按排队接管。
只装一边时，另一台的原版模块可能长期占通道不让出。

## 已知限制

- BLE GATT 回退路径没有占用判定（租约只覆盖 SPP 通道）；走 GATT 的机型双连行为未验证。
- 无意图的非持有方不再后台重探（避免无意偷对方窗口）；对方整机断开后，
  需点按/播放/刷新才夺回控制。
- 接管延迟典型数秒、最长约 15 秒（等对方让出窗口），非瞬时。
- fork 签名与原版不同，与原版不能共存覆盖，切换需卸载重装并重勾作用域。

## 构建（fork）

无 Gradle，用仓库内 `build-fork.sh`（复刻原项目 `build.ps1` 的
aapt2/javac/D8/zipalign/apksigner 流程）。签名从环境变量读取，
请勿把 keystore 与密码提交进仓库：

```sh
KS_PATH=/path/to/keystore KS_PASS=... KS_ALIAS=... ./build-fork.sh
```

## 版本历史（fork）

| 版本 | 内容 |
| --- | --- |
| v1.0.2-fork1 | 双设备租约：闲置让出、播放/点按接管、被占排队 |
| v1.0.3-fork2 | stale OWNED 修复：写后确认看门狗、存活探测、排队提示改 UI 显示 |
| v1.0.4-fork3 | 手动点按最高优先级：yield-window + force-takeover、最后点按者赢 |
| v1.0.5-fork4 | 窗口自愈、防抢回（窗口丢失进抑制）、点按推迟上限 |

## 上游项目

- 原项目：[Panda35064/edifierpods-coloros](https://github.com/Panda35064/edifierpods-coloros)（GPL-3.0），
  其上游架构 [nicochanyo/sonypods-coloros](https://github.com/nicochanyo/sonypods-coloros)。
- 本 fork 以 GPL-3.0 发布；与漫步者、Edifier 商标无关。
