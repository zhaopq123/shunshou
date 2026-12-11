# 顺手 · ShunShou

让电脑通过局域网操控安卓手机：**读屏、点击、输入、滑动、截图**。
不用插数据线，不用开开发者模式，不用装 Appium。

```
电脑  ──HTTP──▶  手机上的「顺手」App（无障碍服务 + 内置 HTTP 服务端）
```

---

## 为什么不用 adb / uiautomator

实测（Redmi 2409BRN2CC / Android 16）：

| 路径 | 抖音信息流页面 | 说明 |
|---|---|---|
| 一次性 `uiautomator dump` | **0/5 成功**，每次白等 144 秒 | 页面永远不"空闲"，等不到 dump 时机 |
| uiautomator2 常驻服务 | 5/5 成功，344 节点 | 需要 adb 推服务，稳态仍依赖开发者选项 |
| **本项目常驻无障碍服务** | **5/5 成功，同屏节点数与 u2 逐节点一致** | 不需要 adb |

不是"更快"，是**另一条路根本读得到**。

---

## 组成

| 目录 | 是什么 | 技术栈 |
|---|---|---|
| `app/` | 手机端「顺手」：无障碍服务 + 前台保活 + 局域网 HTTP | Kotlin，零第三方依赖，minSdk 24 |
| `skill/手机控制/` | 电脑端命令行 `ph`：读屏、点击、批量、截图、OCR | Python 3.9+，可选 uiautomator2 |
| `docs/` | 协议契约、接入指引、机型能力阶梯 | — |

两端靠 `docs/PROTOCOL.md` 里的 HTTP 契约耦合，**必须同版本使用**。

---

## 快速开始

**1. 装 App**

```bash
adb install -r 顺手.apk          # 或把 APK 传到手机点开安装
```

**2. 打开「顺手」，记下屏幕上显示的地址**（形如 `192.168.3.48:8712`），点「生成 token」（4 位数字）存到电脑：

```bash
mkdir -p ~/.phone && printf '%s' '1234' > ~/.phone/agent_token
```

**3. 开启权限**：打开「顺手」→「权限」页 → **一键开启全部**。
它会把无障碍、插电常亮、息屏超时、电池白名单、通知、自启动逐项处理掉；
每一项旁边都有「去开启」可单独跳转，细节见下方「权限中心」一节。
HyperOS/MIUI 若提示"受限设置/未知来源"，见 [`docs/INSTALL.md`](docs/INSTALL.md) 第 4 步。

**4. 电脑端找手机**

```bash
cd skill/手机控制
pip install uiautomator2          # 可选：装了会更快；不装也能用
python scripts/phone.py agent-find --save
```

**5. 用起来**

```bash
python scripts/phone.py ui --summary
python scripts/phone.py tap 设置
python scripts/phone.py type 你好
python scripts/phone.py shot a.png --scale 0.6
```

---

## 常用命令

```
ph version                                       看端侧 build / versionCode / 别名 / token 状态
ph view [--interactive]                          **零截图屏幕地图**（Agent 首选，比 ui 省 80% token）
ph act <序号>                                     按屏幕地图里的 [N] 精准点
ph ui [--summary] [--filter 词] [--clickable]    看屏幕上有什么（完整元素树）
ph tap <文字> [--nth N] [--list]                 按文字/描述/id 点
ph type <文字>                                    输入（中文也行，不用切输入法）
ph scroll down|up [次数]                          滑动
ph key back|home|recents                          按键
ph shot a.png [--scale 0.6] [--crop x1,y1,x2,y2] 截图
ph fp [--wait 8]                                  页面指纹；--wait 等页面变化
ph batch steps.txt                                多步一次跑完，失败即停
ph restart                                        自愈：覆盖安装后无障碍半绑定，等价设置里关→开
ph self-update <apk-url>                          让手机自己下载 APK 静默覆盖安装
ph agent-find [--save]                            扫描局域网找手机（同时写 config.agent_host）
ph agents                                         列出已登记的手机

ph push 本地文件 [--as 手机名]                     推到手机「下载/顺手」
ph pull 手机文件名 [--out 本地名]                   从手机取回
ph files                                          列手机上已推的文件
ph install app.apk                                推到手机并拉起系统安装器
ph apps [关键词]                                   列应用（label + 包名）
ph app <包名>                                      直接启动应用
ph open <url|包名|动作>                            开链接 / 开应用 / 跳系统页
ph get  secure accessibility_enabled              读系统设置
ph set  system screen_brightness 128              写系统设置
ph clip [文字]                                     读/写剪贴板
ph volume [up|down|0~100] [--stream music]        调音量
```

### 零截图 Agent 通道（v23+）

Agent 不需要截图，只要两条请求就能完成一次操作：

```bash
# 1. 拿屏幕地图：返回节点序号 + 文本 + bounds + 可点击标记
curl -H "x-agent-token: 1234" 'http://192.168.3.61:8712/agent_view?interactive_only=1'
# 前台: com.tencent.mm  分辨率: 720x1640  epoch: 251
# 总节点: 86  可见: 86  可交互: 10
# [3] Button "发送"       bbox=(600,1500)-(700,1560) click=true
# [7] TextView "返回"     bbox=(0,60)-(60,120)       click=true

# 2. 按序号点（不是按坐标）
curl -X POST -H "x-agent-token: 1234" -d '{"index":3}' http://192.168.3.61:8712/act

# 写字 / 返回 / 滑动
curl -X POST -H "x-agent-token: 1234" -d '{"text":"你好"}' http://192.168.3.61:8712/text
curl -X POST -H "x-agent-token: 1234" -d '{"key":"back"}'  http://192.168.3.61:8712/key
```

| 端点 | 用途 |
|---|---|
| `GET /agent_view` | 屏幕地图（节点树 + 可交互元素） |
| `GET /fingerprint` | 32 字节页面指纹，廉价判断页面变没变 |
| `GET /version` | build / versionCode / 别名 / token 状态 |
| `GET /selftest` | 9 项自检（无障碍/窗口/根节点/HTTP/分辨率…） |
| `POST /act` | 按序号精准点（走 dispatchGesture） |
| `POST /tap` | 按坐标点（自绘界面兜底） |
| `POST /text` | 写文字（ACTION_SET_TEXT，回读确认） |
| `POST /swipe` | 滑动 |
| `POST /key` | back / home / recents / notifications |
| `POST /restart` | **自愈**：无障碍半绑定时重绑（v24） |
| `POST /self-update` | 手机自己下 APK 静默覆盖（v23） |

完整命令与选择器规则见 [`skill/手机控制/SKILL.md`](skill/手机控制/SKILL.md)。

---

## 权限中心

主界面分「概览 / 权限 / 设置」三页，权限页负责把「电脑要能操控手机」所需的系统设置一次配好。

| 项 | 为什么需要 |
|---|---|
| 无障碍服务 | 读屏、点按、输入全靠它；关着＝电脑只能看不能动 |
| 电池白名单 | 熄屏后不被系统冻结，HTTP 端口才不会失联 |
| 通知权限 | 前台常驻通知；进程被杀时能第一时间看到 |
| 插电常亮 | 插着线时屏幕不灭，无线调试不会断线 |
| 息屏超时 ≥10 分钟 | 黑屏前留够时间，别刚连上就断 |
| 自启动 / 后台 | 重启后自己爬起来（系统页里才能确认，标「需手动」） |

**一键开启全部**：按「无障碍 → 常亮 → 超时 → 电池 → 通知 → 自启动」顺序推进，
能直写的直接写，需要人确认的弹系统页，从设置页返回后自动进入下一步。
**一键关闭全部**：反序执行，并把开启时改过的 `stay_on_while_plugged_in`、`screen_off_timeout`
还原成备份值。

`adb` 一次性执行 `pm grant com.zpq.phoneagent android.permission.WRITE_SECURE_SETTINGS` 后，
无障碍、常亮、超时三项由 App 直接写 `Settings`，**绕过 MIUI「未知来源应用拒绝敏感权限」的 UI 层拦截**——
这正是 sideload 的 App 在「无障碍」开关上被系统拒绝时的解法。没这条授权时，
权限页会把「未知来源敏感权限」标成 `需手动` 并给跳转。

---

## 多台手机

每台手机可以在 App 里起别名（如「客厅机」）。电脑端：

```bash
ph agent-find --save          # 扫一遍，全部登记到 ~/.phone/agents.json
ph agents                     # 看已登记的有哪些
ph -d 客厅机 ui --summary      # 点名用哪台
ph -d 0a11ec36 ui --summary   # 也可以用机器 ID 前缀
```

`-d` 点名但没找到时直接报 `NO_DEVICE`，**绝不会自己改用另一台手机**。

---

## 能力与边界

**能做到**
- 读界面节点树，schema 与 uiautomator 一致（`bounds`、`visible-to-user`、`NAF` 等字段对齐）
- 控件级动作 `performAction`，未确认时降级为坐标手势，仍不确认就明确报 `TAP_UNCONFIRMED`
- 写文本走 `ACTION_SET_TEXT`，写完回读比对，不一致报 `TYPE_UNCONFIRMED`
- 截图走 `AccessibilityService.takeScreenshot()`（API 30+），不需要 MediaProjection 的"共享屏幕"同意框
- 页面指纹（32 字节），用来廉价判断"页面变没变"

**做不到（写在这里，不临场解释）**
- `FLAG_SECURE` 页面（支付、密码）截不到图，这是系统限制
- 纯血鸿蒙 HarmonyOS NEXT 与 iOS 不支持
- Android 7.0 以下没有手势注入，只能控件级点击
- **装别的 App 要人点最后一下**：无障碍没有 `INSTALL_PACKAGES`，只能拉起安装页
  （但**更新自己**可以静默：`/self-update` 走 PackageInstaller 会话，v23+）
- **WiFi / 蓝牙开关**：Android 10+ 普通 App 不能直接改，只能跳设置面板；音量可以（AudioManager 免权限）
- 电源键、硬件键的"长按"仍需要 adb

### v24 已修复的坑：覆盖安装后"无障碍半绑定"

覆盖安装后系统不会重新 bind 已有服务，服务实例拿到的 `AccessibilityServiceInfo` 是空壳
（`eventTypes=0`、`flags=0`），表现为：设置里开关显示"已启用"，但读屏、截图全报 `NO_ROOT`。

v24 的修法：
1. HTTP 服务提前到 `onCreate` 启动（否则 `onServiceConnected` 不跑，HTTP 也起不来，连自愈都调不到）
2. 新增 `POST /restart`：把本服务从 enabled 列表摘掉再写回，等价于用户去设置里关→开一次
3. App 启动时自检 `eventTypes == 0` 自动 rebind，用户无感
4. XML 补齐 `flagIncludeNotImportantViews`（Android 14+ 起 `setServiceInfo` 只能降不能升，flag 必须以 XML 为准）

---

## 安全与隐私

- token 只存在手机本地和 `~/.phone/agent_token`，**不进命令行、不打印、不入库**
- 设计用途是**同一个可信局域网内、操控自己的设备**；不要把端口映射到公网
- 无障碍服务的存在对已安装应用可见（`getEnabledAccessibilityServiceList()` 能枚举到），
  这是产品边界，本项目不承诺"不被识别"，也不做任何检测规避

---

## 目录结构

```
app/                  Android 工程（Gradle）
  app/src/main/java/com/zpq/phoneagent/
    AgentService.kt   无障碍服务 + HTTP 服务端 + 动作执行 + /restart 自愈
    SelfUpdateReceiver.kt  APK 自更新安装完成回调
    UiTree.kt         节点树 → 与 uiautomator 同 schema 的 XML
    MainActivity.kt   界面（概览 / 权限 / 设置 三页）+ 无障碍半绑定自检
    GrantCenter.kt    权限中心：一键开/关，逐项状态与跳转
    Caps.kt           文件互传、装 APK、开任意入口、应用清单、设置读写、剪贴板、音量
skill/手机控制/       电脑端技能包
  scripts/phone.py    全部 CLI
  SKILL.md            命令表与踩坑记录
docs/
  PROTOCOL.md         两端共同的 HTTP 契约
  INSTALL.md          8 步接入一台新手机
  COMPATIBILITY.md    机型能力阶梯
```

---

## 文档

- [协议契约](docs/PROTOCOL.md)
- [接入新手机](docs/INSTALL.md)
- [机型兼容性](docs/COMPATIBILITY.md)
- [命令表与踩坑](skill/手机控制/SKILL.md)

---

## License

MIT
