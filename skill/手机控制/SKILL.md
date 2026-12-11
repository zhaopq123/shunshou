---
name: 顺手
aliases:
  - 手机
  - 手机控制
  - 手机操作
  - 手机截图
  - 手机截屏
  - 手机拍照
  - 手机录屏
  - 手机看屏
  - 手机上
  - 安卓手机
  - android
  - ADB
  - uiautomator
  - 无障碍服务
  - phone agent
  - phone
  - ph
  - shunshou
description: 在手机上做事的 skill——打开 App、点按钮、写字、发消息、截图、拍照、录屏、装卸载、改设置、连 WiFi 蓝牙、搜东西、跑流程、看屏幕上有什么。用「顺手」App（Android 无障碍服务 + 局域网 HTTP）零截图零坐标，读屏幕地图按序号精准操作。手机品牌：红米/小米/华为/Huawei/OPPO/vivo/三星/Samsung/一加/realme/真我/iQOO/荣耀/Redmi。场景触发：在手机上/用手机/手机里/手机上有什么/手机上打开/手机上截图/手机上拍照/手机上发微信发朋友圈发短信/手机上装卸载/手机上改设置/手机上搜东西/手机上连 WiFi/手机上打开微信支付宝/手机上点这里那里。技术触发：ADB/uiautomator/UI 树/ui tree/accessibility service/屏幕地图/agent_view/手机自动化测试/安卓自动化。任何提到「手机」+ 动词的组合都触发；单独「自动化」「操控」不触发（歧义）。
agent_created: true
---

# 顺手（手机零截图操控）

不截图、不看图、不估坐标——直接读屏幕地图（无障碍服务常驻），按序号精准操作。

## 核心优势（对比"截图 + 看图点坐标"）

| | 截图派 | 这套 |
|---|---|---|
| 看屏 token | 1500~2000 / 张 | 10~20 行文字 ≈ 200 token |
| 定位 | 人/模型从缩放图里估坐标，必偏 | 元素 bounds 直接算中心点 |
| 验证 | 再截一张图确认 | 命令自带 `--expect-pkg` / `--expect-text` |
| 多步 | 每步一次往返 | `batch` 一次跑完 N 步 |

## 三条铁律

1. **能读文字就不看图**。屏幕地图打不出来（Canvas/游戏/Flutter）时才截图兜底。
2. **不按坐标点，按序号/文字点**。`/act {"index":N}` 最准，`/tap {"x":X,"y":Y}` 兜底。
3. **一次调用带验证**。动作和结果同一条命令，不要「点了 → 再看 → 再决定」。

## 首次接入（三步，零截图操控的手机）

```bash
# 1. 手机上装「顺手」App，开无障碍（开发者模式 → 无障碍 → 顺手）
#    App 里点「生成 token」，记住那个 4 位数字

# 2. 电脑端自动发现手机（扫局域网 8712 端口）
ph agent-find --save            # 会写入 ~/.phone/config.json 的 agent_host

# 3. 把 4 位 token 写进来
echo "1234" > ~/.phone/agent_token

# 4. 验证
ph version                      # build/versionCode/token 状态
ph view --interactive           # 屏幕地图（可交互元素列表）
```

**之后默认所有命令都走端侧 HTTP，不再需要 ADB。**

手机侧只要满足：
- 手机和电脑同一 WiFi
- 顺手 App 跑着（前台通知栏能看到）
- token 已生成

## 命令表

```
# === 端侧优先（默认走，不需要 ADB）===
ph agent-find --save            # 扫局域网 8712 → 自动找到手机 → 写 config.json
ph version                      # build/versionCode/alias/token 状态
ph view [--interactive]         # 屏幕地图（比 ui 省 token）
ph ui [--summary] [--clickable] # 完整元素表（需 App 前台可见）
ph tap 设置 [--nth 1]           # 按文字/序号点，自动选通道
ph type "中文" | "abc"          # 写字（端侧 /text，走输入法兜底）
ph key back | home | recents    # 返回 / 主屏 / 最近任务
ph scroll down [次数]           # 按屏幕高度比例滑
ph fp [--wait 8]                # 页面指纹（廉价轮询页面变化）
ph self-update <apk-url>        # 手机自己下 APK 静默覆盖装
ph install app.apk              # 装 APK（人点最后一下「继续安装」）
ph open URL                     # 用默认 App 开链接

# === ADB 兜底（手机没装顺手时自动回退）===
ph setup --save                 # 探 adb / 设备，写配置
ph connect ip:5555              # 连 Android 11+ 无线设备
ph shot a.png --scale 0.6       # 截图（顺手 takeScreenshot 优先，没装则 screencap）
ph ui --limit 20                # 元素树（u2 快路 dump 0.3~0.6s，没装则原路）
ph ocr [--filter 词]            # OCR 看屏（兜底纯图标界面）

# === 多步流程 ===
ph batch steps.txt              # 一次跑完；支持变量/if/repeat/retry

# === 多机 ===
ph devices                      # 列出所有登记的手机
ph -d 别名 ui --summary         # 指定一台
ph batch steps.txt --devices 别名A,别名B   # 多机并发
```

## 三条通道 & 自动选择

| 通道 | 用途 | 触发条件 |
|---|---|---|
| **端侧 agent（8712 HTTP）** | 主通道，所有命令默认优先走 | config.json 配了 `agent_host` 且 `/caps` 通 |
| uiautomator2 快路 | 备用，dump 0.3~0.6s | 装了 `uiautomator2` + adb 在线 |
| ADB 原路 | 兜底，dump 2.4~21s | 没配 agent_host、没装 u2 |

`--transport auto`（默认）先试 agent，不通再往下回退。想强制指定加 `--transport agent|adb`。

## 零截图操控流程（已实测验证）

```
1. ph view --interactive          → 拿到屏幕地图
   例如：
   前台: 顺手  epoch: 251
   总节点: 86  可交互: 10
   [2] Button  "生成 token"  bounds=(50,200)-(670,260)  clickable=true
   [5] TextView "取消"      bounds=(200,400)-(520,440)  clickable=false

2. ph act "tap-text:生成 token"   → 按文字点（端侧 /act）
3. ph type "new1234"              → 写文字
4. ph key back                    → 返回
```

**全程不需要截图像素、不需要坐标估计。**

## 省 token 三招

1. `ph view --interactive`：只返回可交互元素，比 `ph ui` 省 80%
2. `ph fp`：32 字节页面指纹，比拉整棵树便宜一个数量级
3. `ph batch steps.txt`：多步一次跑完，别拆多次调用

## 打不出屏幕地图的情况

- `NO_ROOT`：**无障碍半绑定了**，不是 App 没前台。跑 `ph restart` 自愈（等价设置里关→开一次），1.5 秒后重试
- `/caps` 通但 `/agent_view` 报空窗口：手机在安全全屏（小米支付等），顺手读不到
- 真·游戏/Unity/Flutter 自绘界面：屏幕地图里没有文字节点 → 自动降级 OCR 再不行才 `ph shot` 人眼看

## 排错索引

| 症状 | 处置 |
|---|---|
| `AGENT_OFFLINE` | 手机和电脑同 WiFi？顺手在前台？`ph agent-find --save` 重扫 |
| `TRANSPORT_UNSUPPORTED` | 这个命令需要 adb（sh/ime/stop），自动回退，加 `--transport adb` 强制 |
| `BAD_TOKEN / 401` | 手机顺手 App 里点「生成 token」→ 4 位数字 → 覆盖 `~/.phone/agent_token` |
| `/self-update` 被拒 | token 还没设（App 里没点"生成"） |
| `/agent_view` 报 NO_ROOT | **无障碍半绑定**（覆盖安装后 settings 显示已启用但 info 是空壳）→ `ph restart` 自愈；不是"App 没前台" |
| `/frame` 也 400 | 同上，先 `ph restart` |
| 装完新 APK 读不了屏 | `ph restart`（v24 起 App 启动会自动自愈一次） |
| 点了没反应 | 该节点不可交互，或在 WebView/自绘界面里被忽略。`ph view` 重新拿屏 |

## 安全红线

- token **不进命令行、不打印**，只从 `~/.phone/agent_token` 或环境变量读
- 所有 HTTP 调用都带 token header（连续错 5 次锁 60s）
- `/self-update` 静默覆盖安装，只从你给的 URL 下 APK
- 手机无网时自动回退 adb（不报错不假装成功）
