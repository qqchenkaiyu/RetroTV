# RetroTV 游戏厅

Android TV / 电视盒子上的复古游戏前端：**GBA / GBC / FC(NES) / SFC(SNES) / 街机**，支持手柄即插即用、JSON 资源库在线下载、U 盘/本地文件导入。基于 libretro 预编译核心 + 自研 JNI 桥 + OpenGL ES 渲染。

> 许可：GPLv3（见 `LICENSE`，因链接 GPL 核心）。模拟器核心版权归各自作者所有。
> 本应用**不内置任何商业 ROM**，资源库由使用者自行提供，请只使用你拥有合法授权的游戏文件（自有卡带 dump、自制 homebrew、公有领域游戏）。

## 功能

- **电视端界面**：遥控器方向键导航的海报墙游戏库，显示手柄连接状态
- **模拟器**：5 个系统 / 5 个核心，按扩展名自动选择：

  | 系统 | 核心 | 扩展名 |
  |---|---|---|
  | GBA | mGBA | `.gba` |
  | GBC / GB | Gambatte | `.gbc` / `.gb` |
  | FC (NES) | FCEUmm | `.nes` |
  | SFC (SNES) | Snes9x | `.sfc` / `.smc` |
  | 街机（CPS1/CPS2/NeoGeo…） | FinalBurn Neo | `.zip` romset |

- **手柄**：标准 HID 手柄（Xbox / PS / 8BitDo / Switch Pro 等）按键与摇杆映射；遥控器方向键 + OK 兜底
- **存档**：自动 SRAM 存盘（`.srm`）、暂停菜单内即时存档/读档
- **资源库**：填写 JSON 索引地址（HTTP 或本机路径）拉取列表，点选下载（支持 `size` / `sha1` 校验、封面图，`url`/`cover` 支持相对地址）
- **本地导入**：系统文件选择器选择 U 盘/文件夹批量复制导入；也可 `adb push` 到应用 ROM 目录后点「扫描应用目录」

## 下载 APK

| 架构 | 文件 | 适用设备 |
|---|---|---|
| **64 位** | `RetroTV-0.2.0-mvp-arm64-v8a.apk`（约 26MB） | 绝大多数 Android TV / 电视盒子（arm64-v8a） |
| **32 位** | `RetroTV-0.2.0-mvp-armeabi-v7a.apk`（约 25MB） | 老款 32 位电视盒子 / 投影仪（armeabi-v7a） |
| 通用（含 x86_64） | `RetroTV-0.2.0-mvp-universal.apk`（约 71MB） | 不确定架构时用；也用于 x86_64 模拟器 |

安装方式：

- U 盘：拷 APK 到 U 盘，插电视用文件管理器安装（需允许未知来源）
- ADB（同一局域网）：`adb connect <电视IP>:5555 && adb install -r RetroTV-0.2.0-mvp-arm64-v8a.apk`

## 目录结构

```
RetroTV/
├─ app/src/main/
│  ├─ cpp/retro_bridge.c        # libretro JNI 桥（dlopen 核心、音视频/输入回调、帧转换、存档）
│  ├─ cpp/CMakeLists.txt
│  ├─ java/com/retrotv/gamebox/
│  │  ├─ MainActivity.kt        # 游戏库首页（海报墙）
│  │  ├─ LibraryActivity.kt     # 资源库 / 设置 / 本地导入
│  │  ├─ EmulatorActivity.kt    # 模拟器播放页（GL + 音频 + 输入 + 暂停菜单）
│  │  ├─ emu/RetroCore.kt       # JNI 声明与核心映射
│  │  ├─ emu/InputMapper.kt     # 按键/摇杆 → libretro joypad 位掩码
│  │  ├─ data/GameStore.kt      # 游戏库持久化、ROM 目录扫描
│  │  ├─ data/RepoClient.kt     # JSON 索引拉取与下载器
│  │  └─ ui/GameAdapter.kt      # 海报墙适配器
│  ├─ jniLibs/<abi>/libretro_*.so   # 预编译核心（不入库，用 tools/fetch_cores.py 下载）
│  └─ res/                      # 布局、主题、banner、图标
├─ repo/                        # 示例资源库（index.json + 测试 ROM + 封面）
├─ testroms/test.gba            # 自制 GBA 测试 ROM（按键变色，验证画面与输入）
├─ tools/build_testrom.py       # 测试 ROM 生成脚本（纯 Python）
├─ tools/fetch_cores.py         # 下载 5 个核心 × 3 ABI 到 jniLibs
├─ tools/gen_assets.py          # banner / 图标生成脚本
└─ screenshots/                 # 模拟器实测截图
```

## 构建

环境：JDK 17、Android SDK（platform 35、build-tools 35、NDK、CMake 3.22.1）、Gradle 8.10.2。

```bash
cd RetroTV
python tools/fetch_cores.py   # 首次构建前：下载 mGBA/Gambatte/FBNeo/FCEUmm/Snes9x 核心（3 个 ABI）
gradle assembleDebug          # 产物在 app/build/outputs/apk/debug/
```

`assembleDebug` 会按 ABI 拆分输出：`app-arm64-v8a-debug.apk`、`app-armeabi-v7a-debug.apk`、`app-x86_64-debug.apk`、`app-universal-debug.apk`。

## 资源库 JSON 格式

`repo/index.json`：

```json
{
  "name": "我的资源库",
  "games": [
    {
      "id": "test",
      "title": "测试 ROM",
      "system": "gba",
      "url": "roms/test.gba",
      "size": 32768,
      "sha1": "可省略",
      "cover": "covers/test.png"
    }
  ]
}
```

- `system`：`gba` / `gbc` / `nes`（FC）/ `snes`（SFC）/ `arcade`（街机 `.zip` romset，NeoGeo 另需 `neogeo.zip` BIOS 放到应用 `files/system` 目录）
- `url`、`cover` 支持相对地址（相对 index.json 所在目录）与绝对地址；索引本身也支持本机路径（如 `/sdcard/repo/index.json`）
- 本地起服务示例：`cd repo && python -m http.server 8080`（`repo/index.json` 用相对地址，改 IP 也能直接用）

## ROM 存放位置

- 应用目录：`/sdcard/Android/data/com.retrotv.gamebox/files/roms/`（`adb push xxx.gba /sdcard/Android/data/com.retrotv.gamebox/files/roms/` 后在设置页点「扫描应用目录」）
- 或任意 U 盘/文件夹：设置页点「从 U 盘 / 文件夹导入」

## 操作说明

| 操作 | 手柄 | 遥控器 |
|---|---|---|
| 方向 | 十字键 / 左摇杆 | 方向键 |
| A / B / X / Y | A / B / X / Y 键 | OK = A |
| Start / Select | Start / Select | — |
| L / R / L2 / R2 | 对应肩键 / 扳机 | — |
| 暂停菜单（存读档/退出） | — | 返回键 |

> 暂停菜单：继续游戏 / 保存即时存档 / 读取即时存档 / 保存 SRAM / 退出游戏。

## 验证记录（x86_64 模拟器，Android 15）

已实测通过：

- 主界面空状态 → 资源库设置页 → 输入 `http://10.0.2.2:8080/index.json` 拉取列表 → 点击条目下载（`test.gba` 32768 字节 + 封面）→ 返回主界面出现带封面的卡片
- 点击卡片启动 GBA 游戏：mGBA 加载成功（240x160 @ 59.73fps, 65536Hz），红色画面 + 3:2 比例黑边
- 输入映射：按住 A → 日志 `input mask=256`、画面变绿；按住 B → 蓝色（`screenshots/emu_A_green.png`、`emu_B_blue.png`）
- 暂停菜单：保存即时存档（`states/test.state` 528KB）、读取即时存档、退出游戏（核心正常 unload，回到主界面）
- SRAM 自动存盘：`saves/test.srm` 131072 字节
- 本地文件：`adb push` 到应用 roms 目录 → 「扫描应用目录」→ 新增游戏 → 主界面出现本地卡片
- SAF 文件夹选择器可正常唤起（DocumentsUI `PickActivity`）
- **FC**：FCEUmm 加载 `nestest.nes`（256x240 @ 60.10fps, 48000Hz），文字菜单画面正常（`screenshots/emu_fc.png`）
- **SFC**：Snes9x 加载开源 `HelloWorld.sfc`（256x224 @ 60.10fps, 32040Hz），"Hello, World!" 画面正常（`screenshots/emu_sfc.png`）
- **分包**：`app-arm64-v8a-debug.apk` 只含 arm64-v8a 的 6 个 so；`app-armeabi-v7a-debug.apk` 只含 armeabi-v7a 的 6 个 so

真机验证（32 位，坚果 JmGO 投影仪，Android 9，`ro.product.cpu.abilist=armeabi-v7a,armeabi`）：

- `adb install` 32 位 APK 成功，`primaryCpuAbi=armeabi-v7a`
- 32 位核心从 `/lib/arm/` 加载成功并进入游戏：mGBA（test.gba，240x160 @ 59.73fps）、FCEUmm（nestest.nes，256x240 @ 60.10fps）、Snes9x（hello.sfc，256x224 @ 60.10fps），进程存活无崩溃

尚未在真机/真实素材上验证：

- GBC（Gambatte）与街机（FBNeo）核心已打包并通过符号校验，但还没有用真实 GBC / 街机 ROM 跑过（GBC 需要 .gbc/.gb 文件，街机需要对应 romset zip）
- SAF 选择文件夹后的实际复制导入（选择器已能打开，复制逻辑为标准 DocumentFile 遍历）
- 真实电视/投影仪上的蓝牙手柄按键映射（模拟器用 `adb input keyevent` 模拟了 KEYCODE_BUTTON_A/B）
- 4K / 低端盒子上的性能与音频延迟

## 已知限制 / 后续路线

- 街机核心对低端电视盒子（S905 级）的 NeoGeo 大型游戏可能掉帧，后续加帧跳过与核心参数（`core options`）配置
- 手柄按键重映射 UI、金手指、快进、存档缩略图、多盘游戏换盘 尚未实现
- 模拟器核心为 buildbot 每日构建，个别核心可能随上游更新变化
