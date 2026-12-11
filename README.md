# SmartDNS for Android

把 [pymumu/smartdns](https://github.com/pymumu/smartdns) 原样当内核跑起来，用 `VpnService` **只接管 53 端口**，界面直接复用上游 Dashboard（和 OpenWrt / 桌面端同一套），内核由 CI 从上游 tag 交叉编译后**热更新**——不 fork、不打补丁、不做长期维护。

## 一句话架构

```
                     ┌──────────────────────────── App 进程 ────────────────────────────┐
   应用查询 DNS       │  DnsVpnService (tun, 只加 DNS 路由)                              │
  ──────────────────▶│        │  TunProxy：解 IPv4/IPv6 + UDP，改写成 127.0.0.1:5353     │
                     │        ▼                                                         │
                     │  smartdns 子进程（私有目录里的真实二进制）                       │
                     │        ├─ 上游：UDP / DoT / DoH                                  │
                     │        └─ 插件 smartdns_ui.so → http://127.0.0.1:6080            │
                     │                                   ▲                              │
                     │  WebView / 外部浏览器 ────────────┘  （与 OpenWrt 同一套 UI）     │
                     └──────────────────────────────────────────────────────────────────┘
```

## 参考仓库各取什么

| 仓库 | 在本项目中的角色 |
| --- | --- |
| `pymumu/smartdns` | **唯一内核**。CI 用 NDK 交叉编译成 `runtime-<abi>.zip`，App 下载替换 |
| `pymumu/smartdns-webui` | Dashboard 前端，随内核一起从上游源码打包进 `www/`，**零二次开发** |
| `pymumu/openwrt-smartdns` | 参考其 init 行为：前台运行、pidfile、`data-dir`、日志轮转，映射到 `SmartDnsService` |
| `pymumu/luci-app-smartdns` | 参考信息架构（状态 / 上游 / 客户端 / 日志 / 设置）；这些页面由上游客服端 + 少量原生壳承担 |
| `mokeyish/smartdns-rs` | 可选内核：`cargo-ndk` 一次编译成 `libsmartdns.so` 即可；没有 Dashboard，适合只要解析能力 |
| `haoze-evolluling/DITING` | 架构参考：DNS-only 接管（它的「简洁模式」）、VpnService 分流、内核与 UI 解耦。本项目不引入 Rust 数据面，也不做全隧道 |

## 三个关键设计决策

**1. 内核外挂，不进 APK**

smartdns 的官方 release 是 glibc 产物，Android 是 bionic，直接拿来跑不了，所以必须自己编。但只要把「编译」放在 CI，「安装」放到运行时，APK 就永远不用重发：内核目录与 APK 完全解耦。

```
files/runtime/
├── bin/smartdns        内核可执行（chmod 0755）
├── lib/                libssl.so / libcrypto.so / smartdns_ui.so
├── www/                Dashboard 静态文件
├── conf/smartdns.conf  用户配置（升级不覆盖）
├── data/               cache、dashboard 数据
├── log/smartdns.log
└── VERSION             当前内核对应的上游 tag
```

**2. 界面复用上游 Dashboard**

自己用 Compose 重画一套 LuCI，等于把 upstream 的每个配置项都再维护一遍，正好违反「不必长期维护」。所以：WebUI 页面直接加载 `http://127.0.0.1:6080`（smartdns 内置插件提供），原生壳只做内核启停、DNS 接管开关、原始配置编辑、日志、升级。上游 UI 改了，这里自动就是新的。

**3. 只接管 DNS，不做全隧道**

全隧道要在用户态写 TCP/IP 栈（tun2socks 那套），代价大、还要处理 IPv6/QUIC/分片。而 smartdns 的价值本来就在解析层，所以 tun 里只放三类路由：

- 虚拟 DNS 地址 `10.111.222.2`（系统 DNS 指向它）
- 当前物理网络的 DNS 服务器 IP（连 `192.168.1.1`、`8.8.8.8` 这类硬编码也一起抓）
- 对应 IPv6 地址

其余流量继续走物理网卡直连——不影响速度，不需要 `allowBypass` 也不会断网。`addDisallowedApplication(自己)` 把本应用（含 smartdns 子进程）排除在 VPN 之外，避免上游查询绕回 tun 形成环。

## 快速开始

**1. 打开工程**

```bash
# 需要 JDK 17、Android SDK 35、NDK 27（仅编内核时需要）
gradle wrapper --gradle-version 8.9   # 仓库未附 wrapper jar
```

用 Android Studio 打开根目录即可，`assembleDebug` 能直接出包（此时还没有内核）。

**2. 拿到内核包**（二选一）

- CI：把仓库推上 GitHub，手动跑一次 `build-runtime`（或等每天 03:17 的定时任务），会发布 `runtime-<tag>` release 和 `manifest.json`。
- 本地：

```bash
export ANDROID_NDK_ROOT=$HOME/Android/Sdk/ndk/27.2.12479018
bash scripts/build-runtime.sh arm64-v8a latest dist
```

**3. 让 App 装上内核**

- 走网络：设置页填 manifest 地址，点「检查并更新内核」。固定地址形如
  `https://github.com/<owner>/<repo>/releases/latest/download/manifest.json`
- 走内置：把 `runtime-arm64-v8a.zip` 放到 `app/src/main/assets/runtime.zip` 再打包（`build-apk` workflow 就是这么干的）。

然后首页「启动」→「开启 DNS 接管」→「打开 WebUI 控制台」。Dashboard 首次登录 `admin / password`，**进去第一件事改密码**。

## 上游跟随机制

`build-runtime.yml` 每天 03:17 做四件事：

1. 查 `pymumu/smartdns` 的最新 release tag；若 `runtime-<tag>` 已存在就直接跳过（幂等，不会重复编译）；
2. 矩阵编译 `arm64-v8a` / `armeabi-v7a` / `x86_64`：先编 OpenSSL（`android-arm64` 等 target），再用 NDK toolchain 编 smartdns；
3. 产物按 `bin/lib/www/conf/VERSION` 规整成 `runtime-<abi>.zip`；
4. 生成 `manifest.json` 并发布 release，标记 latest。

`manifest.json` 长这样（App 只认这个结构）：

```json
{
  "version": "release46.1",
  "upstream": "pymumu/smartdns",
  "generatedAt": "2026-12-11T03:20:00Z",
  "assets": {
    "arm64-v8a": { "url": "https://.../runtime-arm64-v8a.zip", "sha256": "...", "size": 4123456 }
  }
}
```

App 侧的逻辑在 `update/Updater.kt`：读清单 → 比对 `runtime/VERSION` → 下载 → 校验 SHA-256 → 解到 `runtime.staging` → 改名换入 → 还原 `conf/smartdns.conf` → 按原状态重启服务。

**为什么不直接下载上游 release 包**：上游只发 deb / tar.gz / OpenWrt ipk，全是 glibc 或 musl 的，Android 上跑不起来，也没有可复用的 ABI 产物。所以「编译在 CI，安装在内核目录」是唯一能长期免维护的形态。

## 工程结构

```
app/src/main/java/io/smartdns/android/
├── App.kt                     启动时建通道、补默认配置、后台解内置内核
├── core/
│   ├── SmartDnsService.kt     前台服务：拉起 + 守护 smartdns 子进程，崩溃自动重启
│   ├── RuntimeInstaller.kt    runtime 目录布局、原子安装、保留用户配置
│   ├── AppState.kt            跨组件状态（运行态 / 版本 / 日志）
│   ├── Prefs.kt               自启、allowBypass、更新源
│   └── Notifications.kt
├── vpn/
│   ├── DnsVpnService.kt       只加 DNS 路由的 VpnService
│   └── TunProxy.kt            IPv4/IPv6 + UDP 53 解包/改包/校验和
├── update/Updater.kt          manifest 解析、下载校验、热更新
├── ui/                        Compose 壳：状态 / 配置编辑器 / 日志 / 设置 / WebView
└── system/                    开机自启、快捷开关磁贴
scripts/build-runtime.sh       单 ABI 交叉编译 + 打包（CI 与本地共用）
.github/workflows/             build-runtime（每日跟上游）、build-apk（内置内核出包装）
```

## 已知限制（请先读这段）

- **未在真机验证**。代码按 Android 平台行为写成，但交叉编译产物、插件加载路径、各 ROM 的后台限制都需要实机跑一遍，清单见 `docs/VERIFY.md`。
- **插件路径**：配置里是 `plugin smartdns_ui.so`，靠 `LD_LIBRARY_PATH=runtime/lib` 让 `dlopen` 找到。若某些版本改为从固定目录找插件，改成绝对路径即可（`plugin /data/.../lib/smartdns_ui.so`）。
- **TCP 53 不转发**：只处理 UDP。响应被截断时客户端会退到 TCP，此时会失败——smartdns 默认返回完整答复，实际很少触发，`TunProxy` 里已做一次性告警。
- **私人 DNS**：系统设置里指定了 DoT 主机名时，DoT 走 853 端口，不经过本接管，需要在系统设置里改为「自动/关闭」。
- **应用自带 DoH**：浏览器、部分 App 内置 DoH 会绕过系统 DNS，这是 DNS 层方案的共性限制（DITING 的简洁模式同理），要彻底接管只能做全隧道。
- **能耗与后台**：两个前台服务常驻，国产 ROM 需要手动允许自启动/后台运行，否则会被杀。
- **Play 政策**：`VpnService` 与 `FOREGROUND_SERVICE_SPECIAL_USE` 都要在商店声明用途；仅自用/内部分发不受影响。

## 许可

内核与 Dashboard 来自 `pymumu/smartdns`，**GPLv3**；`smartdns-webui` 前端为 MIT，但随内核一起分发时整体仍按 GPLv3 处理。因此本工程若对外分发二进制，需一并提供对应源码（内核部分指向上游 tag 即可）。`smartdns-rs` 为主 GPL-3.0，若要换成它，许可结论不变。