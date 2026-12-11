# 真机验证清单

代码是新的，第一次上机基本一定会碰到一两个环境问题。按顺序过一遍，出现异常时先看 `adb logcat` 和 `files/runtime/log/smartdns.log`。

## 0. 准备

```bash
adb install -r app-debug.apk
adb shell run-as io.smartdns.android ls -l files/runtime
```

`runtime/bin/smartdns` 应该存在。若为空，说明既没内置 `runtime.zip` 也没有通过更新源安装。

## 1. 内核能不能跑

先把内核放进应用目录（模拟器可直接推）：

```bash
adb push runtime-arm64-v8a/ /sdcard/Download/rt/
# 应用内用「设置 → 检查并更新内核」更省事
```

点「启动」，观察：

```bash
adb logcat -s SmartDNS:V | tail -50
adb shell run-as io.smartdns.android cat files/runtime/log/smartdns.log | tail -30
```

要看的三件事：
- 进程起来了（首页状态点变绿、通知栏出现 SmartDNS）
- 日志里有 `bind` / `server` 加载记录，没有 `error while loading shared libraries`
- `adb shell run-as io.smartdns.android ps -A | grep smartdns` 能看到进程

典型报错 → 处理：
- `library "libcrypto.so.3" not found`：`lib/` 里缺库，或 `LD_LIBRARY_PATH` 没生效。
- `Permission denied`：`bin/smartdns` 没有 0755，`RuntimeInstaller.makeExecutable` 里改。
- `bind: Address already in use`：Android 的 5353 被系统 mDNS（mdnsd）占用，内核请用 6053；改端口时要同步 `DnsVpnService.UPSTREAM_PORT`。

## 2. Dashboard 通不通

应用内点「打开 WebUI 控制台」，或在同一台设备浏览器打开 `http://127.0.0.1:6080/`。

- 页面空白 / 404：`www/` 没打包进去，或 `smartdns-ui.www-root` 路径不对。
- 提示插件加载失败：`plugin smartdns_ui.so` 找不到。改成绝对路径试：
  `plugin /data/user/0/io.smartdns.android/files/runtime/lib/smartdns_ui.so`
- 登录后菜单只有一半：正常，取决于上游版本，Dashboard 一直在迭代。

## 3. 接管是否生效

开「DNS 接管」，然后：

```bash
adb shell dumpsys connectivity | grep -A5 "VPN"
adb shell ping -c 1 example.com        # 解析应成功且不走运营商 DNS
```

在 Dashboard 的 Query Log 里应能看到刚产生的查询、客户端是 `127.0.0.1`。
用独立 DNS 检查（浏览器访问任一 DNS 泄漏检测页）确认出口 IP 已不是运营商 DNS。

验证硬编码 DNS 也被抓：把某台设备的 Wi-Fi DNS 手动设成 `8.8.8.8`，重启接管，Dashboard 仍应收到查询。

## 4. 边界确认

- 关掉 VPN 后网络立刻恢复（`DnsVpnService.stop` → `onRevoke` 路径）。
- 切换 Wi-Fi/移动数据后接管仍然有效（路由按当前网络 DNS 重建，需要重开一次接管——目前不会自动重建，见 README 限制）。
- 系统「私人 DNS」设为「自动」时不报错；设为指定主机名时会绕过，属预期。
- 息屏 30 分钟后回来，内核仍在（前台服务 + 通知）。
- 杀进程后 `START_STICKY` 拉起，崩溃 5 次后自动停（看日志确认不是死循环）。

## 5. 升级链路

1. `build-runtime` 跑成功，release 里有 `manifest.json` + 三个 zip；
2. 应用内填 manifest 地址 → 「检查并更新内核」→ 进度条走到 100%；
3. `files/runtime/VERSION` 变成新 tag，`conf/smartdns.conf` **内容不变**（这是关键，别把用户配置冲掉）；
4. 更新后服务自动回到原来的运行状态。

## 6. 已知需要调的地方

| 现象 | 大概原因 |
| --- | --- |
| 首次冷启动白屏几秒 | `runtime.zip` 解包在主线程之外，但首次配置读写仍可能卡一下 |
| 更新后 Dashboard 打不开 | 新版插件监听地址/端口变了，检查 `smartdns-ui.ip` 默认值 |
| x86_64 模拟器起不来 | NDK 产物与模拟器 API 不匹配，调 `ANDROID_API` 重编 |
| 国产 ROM 杀后台 | 手动加白名单：自启动、后台运行、电池不优化 |