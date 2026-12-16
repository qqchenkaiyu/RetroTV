# RetroTV 游戏厅

Android TV / 电视盒子上的复古游戏前端：**GBA / GBC / FC(NES) / SFC(SNES) / MD(Mega Drive) / 街机**。使用 libretro 核心、自研 JNI 桥和 OpenGL ES 渲染，面向遥控器与游戏手柄操作。

> **交接文档：见 [HANDOFF.md](HANDOFF.md)**（设备与网络、静态服务器端口 8000、构建、推送到电视、安装到坚果投影、GitHub 推送方法、代码导航、待办）。
>
> 许可：GPLv3（见 `LICENSE`，因链接 GPL 核心）。模拟器核心版权归各自作者所有。
> 本应用**不内置任何商业 ROM**，资源库由使用者自行提供。请只使用你拥有合法授权的游戏文件（自有卡带 dump、自制 homebrew、公有领域游戏）。

## 当前功能

- **海报墙游戏库**：遥控器方向键导航；按「全部 / GBA / GBC / FC / SFC / MD / 街机」分类；JSON 资源库带 `cover` 时自动下载封面并展示，缺失时回退到彩色系统标签。
- **首字母搜索**：标题栏搜索框输入中文拼音首字母即可过滤游戏（例如 `KD` → 口袋妖怪），**每多打一个字母结果就更少**（实测 1893 个游戏里 `K` 命中 765 → `KD` 命中 123 → `KDYG` 命中 67）。三种匹配按优先级：连续首字母 → 首字母子序列 → 中文关键字直接包含。
  - 输入方式：遥控器数字键按手机 T9 映射（`2=ABC` … `9=WXYZ`）、外接实体键盘直接打 A-Z、外接中文输入法直接打中文。
  - 键位：返回键 = 退格（字母用完才退出对话框）、长按返回 = 清空、菜单键 = 打开资源库。
  - 词表：`app/src/main/assets/pinyin_initials.txt`（GB2312 一级汉字 + 824 个多音字读音），由 `tools/gen_pinyin_initials.py` 用 pypinyin 生成。
- **模拟器**：6 个系统 / 6 个核心，按扩展名自动选择：

  | 系统 | 核心 | 扩展名 |
  |---|---|---|
  | GBA | mGBA | `.gba` |
  | GBC / GB | Gambatte | `.gbc` / `.gb` |
  | FC (NES) | FCEUmm | `.nes` |
  | SFC (SNES) | Snes9x | `.sfc` / `.smc` |
  | MD (Mega Drive / Genesis) | Genesis Plus GX | `.md` / `.gen` |
  | 街机（CPS1/CPS2/NeoGeo…） | FinalBurn Neo | `.zip` romset |

- **手柄**：标准 HID 手柄按键与摇杆映射；设置页可把任意受支持的物理按键重映射到 libretro 虚拟按键，并可恢复默认；遥控器方向键 + OK 兜底。
- **存档**：自动 SRAM 存盘（`.srm`）；暂停菜单提供 3 个即时存档槽位，支持保存 / 读取 / 删除并显示存档时间，旧的单存档文件作为槽位 1 兼容。
- **加速（快进）**：按倍率推进模拟核心，可选 1x / 1.5x / 2x / 3x / 4x；音频播放速率同步调整以避免堆积（音调会升高）；设置页配置，游戏内暂停菜单可临时开关和切换倍率。
- **FPS 显示**：可开关，开启后在游戏画面右上角显示实时帧率。
- **独立设置页**：资源库页只负责 JSON 扫描；缓存数量、手柄重映射、加速与 FPS 均在设置页；游戏中通过暂停菜单也能进入设置页，返回后立即生效。
- **JSON 资源库**：填写索引地址后一键扫描，把游戏名称、系统和封面加入游戏库，**不下载 ROM**；扫描在应用级后台执行，封面并行下载，带进度显示，返回游戏厅后继续扫描且游戏总数实时更新。扫描结束会显示新增/更新/失败数量与封面下载数量，并逐条列出未加入游戏库的项目及原因。
- **扫描线程数可配置**：设置页可调 1-16 个封面下载线程（默认 3）。线程数越高扫描越快，但电视 CPU 占用也越高；低配电视建议 1-2。写库阶段已改为批量落盘，扫描期间界面不再频繁刷新、焦点不会被抢走。
- **按需加载**：点击游戏时才下载该 ROM；本地缓存数量可在设置页调整（1-200，默认 20），超过后按最近使用时间淘汰最早下载的游戏。
- **仅 JSON 形式**：U 盘文件选择器、本地目录扫描和 ADB 导入入口已移除；升级时会自动备份并清理旧本地游戏。

## 资源库 JSON

示例：

```json
{
  "name": "我的资源库",
  "games": [
    {
      "id": "gba_0001",
      "title": "游戏名",
      "system": "gba",
      "url": "roms/gba/游戏.gba",
      "size": 8388608,
      "sha1": "可选",
      "cover": "covers/gba_0001.png"
    }
  ]
}
```

- `system`：`gba` / `gbc` / `nes`（FC）/ `snes`（SFC）/ `md`（Mega Drive，`.md` / `.gen`）/ `arcade`（街机 `.zip` romset，NeoGeo 另需 `neogeo.zip` BIOS 放到应用 `files/system` 目录）。
- `url`、`cover` 支持相对地址（相对 index.json 所在目录）与绝对地址。
- 索引本身支持 HTTP/HTTPS 地址或本机文件路径（如 `/sdcard/repo/index.json`）。
- 静态服务器示例：`python -m http.server 8000 --bind 0.0.0.0`。

## 操作

| 操作 | 手柄 | 遥控器 |
|---|---|---|
| 方向 | 十字键 / 左摇杆 | 方向键 |
| A / B / X / Y | 按当前映射 | OK = A |
| Start / Select | 按当前映射 | — |
| L / R / L2 / R2 | 按当前映射 | — |
| 暂停菜单 | — | 返回键 |
| 搜索输入 | A-Z 直接输入 | 数字键 T9（2=ABC…9=WXYZ） |

暂停菜单包含：继续游戏、加速开关、加速倍率、FPS 显示开关、设置、保存即时存档、读取即时存档、删除即时存档、保存 SRAM、退出游戏。

首页「设置」按钮进入独立设置页；游戏中按返回键打开暂停菜单选择「设置」也可进入。所有配置持久保存并对全部游戏生效。连发由部分手柄硬件直接提供，应用内不再实现。

## 构建

环境：JDK 17、Android SDK（platform 35、build-tools 35、NDK、CMake 3.22.1）、Gradle 8.10.2。

```bash
cd RetroTV
python tools/fetch_cores.py   # 首次构建前下载 libretro 核心（3 个 ABI）
gradle assembleDebug          # 或 gradle assembleRelease
```

`assembleDebug` / `assembleRelease` 会按 ABI 拆分输出：`arm64-v8a`、`armeabi-v7a`、`x86_64`、`universal`。当前 release 构建使用 debug 签名，便于本地覆盖安装。

## 项目结构

```text
RetroTV/
├─ app/src/main/
│  ├─ cpp/retro_bridge.c          # libretro JNI 桥：核心加载、音视频/输入回调、帧转换、存档
│  ├─ cpp/CMakeLists.txt
│  ├─ java/com/retrotv/gamebox/
│  │  ├─ MainActivity.kt          # 海报墙首页、分类、按需下载、缓存淘汰
│  │  ├─ LibraryActivity.kt       # JSON 资源库扫描与进度
│  │  ├─ SettingsActivity.kt      # 独立设置页：加速、FPS、缓存、手柄
│  │  ├─ RemapActivity.kt         # 手柄按键重映射
│  │  ├─ EmulatorSettings.kt      # 加速/FPS 配置持久化
│  │  ├─ EmulatorActivity.kt      # 模拟器页：GL、音频、输入、加速、FPS、暂停菜单、存档
│  │  ├─ emu/RetroCore.kt         # JNI 声明与核心映射
│  │  ├─ emu/InputMapper.kt       # 可配置按键/摇杆映射
│  │  ├─ data/GameStore.kt        # 游戏库持久化、缓存目录、LRU 淘汰、批量写入
│  │  ├─ data/Pinyin.kt           # 中文拼音首字母表查询与匹配（首字母 / 子序列 / 中文关键字）
│  │  ├─ data/RepoClient.kt       # JSON 索引拉取、ROM 与封面下载
│  │  ├─ data/RepoScanManager.kt  # 应用级后台扫描、多线程封面下载、进度广播
│  │  └─ ui/GameAdapter.kt        # 海报墙适配器
│  ├─ assets/pinyin_initials.txt # 拼音首字母词表（不入库，由 tools/gen_pinyin_initials.py 生成）
│  ├─ jniLibs/<abi>/libretro_*.so # 预编译核心（不入库，由 tools/fetch_cores.py 下载）
│  └─ res/                        # 布局、主题、banner、图标
├─ repo/                          # 示例资源库
├─ testroms/test.gba              # 按键变色测试 ROM
├─ tools/build_testrom.py         # 测试 ROM 生成脚本
├─ tools/fetch_cores.py           # 下载 libretro 核心（含 MD）
├─ tools/import_chinese_packs.py  # 中文合集导入、FC 标题+SHA-1 去重、重建索引与封面
├─ tools/fetch_covers.py         # 从 libretro 缩略图库下载真实盒绘
├─ tools/gen_title_covers.py     # 无盒绘的游戏生成中文标题封面兜底
├─ tools/gen_pinyin_initials.py  # 生成 assets/pinyin_initials.txt 拼音首字母词表
└─ tools/gen_assets.py            # banner / 图标生成脚本
```
