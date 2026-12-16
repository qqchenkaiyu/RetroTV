# RetroTV 游戏厅

Android TV / 电视盒子上的复古游戏前端：**GBA / GBC / FC(NES) / SFC(SNES) / 街机**。使用 libretro 核心、自研 JNI 桥和 OpenGL ES 渲染，面向遥控器与游戏手柄操作。

> 许可：GPLv3（见 `LICENSE`，因链接 GPL 核心）。模拟器核心版权归各自作者所有。
> 本应用**不内置任何商业 ROM**，资源库由使用者自行提供。请只使用你拥有合法授权的游戏文件（自有卡带 dump、自制 homebrew、公有领域游戏）。

## 当前功能

- **海报墙游戏库**：遥控器方向键导航；按「全部 / GBA / GBC / FC / SFC / 街机」分类；JSON 资源库带 `cover` 时自动下载封面并展示，缺失时回退到彩色系统标签。
- **模拟器**：5 个系统 / 5 个核心，按扩展名自动选择：

  | 系统 | 核心 | 扩展名 |
  |---|---|---|
  | GBA | mGBA | `.gba` |
  | GBC / GB | Gambatte | `.gbc` / `.gb` |
  | FC (NES) | FCEUmm | `.nes` |
  | SFC (SNES) | Snes9x | `.sfc` / `.smc` |
  | 街机（CPS1/CPS2/NeoGeo…） | FinalBurn Neo | `.zip` romset |

- **手柄**：标准 HID 手柄按键与摇杆映射；设置页可把任意受支持的物理按键重映射到 libretro 虚拟按键，并可恢复默认；遥控器方向键 + OK 兜底。
- **存档**：自动 SRAM 存盘（`.srm`）；暂停菜单提供 3 个即时存档槽位，支持保存 / 读取 / 删除并显示存档时间，旧的单存档文件作为槽位 1 兼容。
- **JSON 资源库**：填写索引地址后一键扫描，把游戏名称、系统和封面加入游戏库，**不下载 ROM**。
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

- `system`：`gba` / `gbc` / `nes`（FC）/ `snes`（SFC）/ `arcade`（街机 `.zip` romset，NeoGeo 另需 `neogeo.zip` BIOS 放到应用 `files/system` 目录）。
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

暂停菜单包含：继续游戏、保存即时存档、读取即时存档、删除即时存档、保存 SRAM、退出游戏。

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
│  │  ├─ LibraryActivity.kt       # 资源库扫描、缓存数量设置
│  │  ├─ RemapActivity.kt         # 手柄按键重映射
│  │  ├─ EmulatorActivity.kt      # 模拟器页：GL、音频、输入、暂停菜单、存档
│  │  ├─ emu/RetroCore.kt         # JNI 声明与核心映射
│  │  ├─ emu/InputMapper.kt       # 可配置按键/摇杆映射
│  │  ├─ data/GameStore.kt        # 游戏库持久化、缓存目录、LRU 淘汰
│  │  ├─ data/RepoClient.kt       # JSON 索引拉取、ROM 与封面下载
│  │  └─ ui/GameAdapter.kt        # 海报墙适配器
│  ├─ jniLibs/<abi>/libretro_*.so # 预编译核心（不入库，由 tools/fetch_cores.py 下载）
│  └─ res/                        # 布局、主题、banner、图标
├─ repo/                          # 示例资源库
├─ testroms/test.gba              # 按键变色测试 ROM
├─ tools/build_testrom.py         # 测试 ROM 生成脚本
├─ tools/fetch_cores.py           # 下载 libretro 核心
└─ tools/gen_assets.py            # banner / 图标生成脚本
```
