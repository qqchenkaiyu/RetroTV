# RetroTV 交接文档（HANDOFF）

> 面向接手开发的人或 AI。读完这份文档即可继续开发新功能、编译、部署到真机。
> 项目仓库：https://github.com/qqchenkaiyu/RetroTV （GPLv3，公开）
> 最后更新：2026-12-17，对应版本 `0.5.6-mvp`（versionCode 30）。

---

## 1. 项目一句话

Android TV / 投影仪上的复古游戏前端（Kotlin + 自研 JNI 桥 + OpenGL ES），支持 **GBA / GBC(GB) / FC(NES) / SFC(SNES) / MD(Mega Drive) / 街机** 共 6 个 libretro 核心。
游戏来自本机 JSON 资源库（`index.json` + ROM + 封面），**扫描只拿元数据和封面，点游戏才按需下载 ROM**，本地 LRU 缓存默认 20 个。

## 2. 环境与设备（重要，先看）

| 项 | 值 |
|---|---|
| 项目目录（本机） | `C:\Users\Administrator\WorkBuddy AI\2026-12-16-22-50-56\RetroTV` |
| 游戏资源库目录（本机） | `D:\RetroTV-Library`（`index.json`、`roms\{gba,gbc,fc,sfc,md}`、`covers\`、`start_server.bat`） |
| 本机有线 IP | `192.168.1.3`（以太网） |
| 电视 | TCL 85Q10K，`192.168.1.24:5555`，Android 11 / SDK 30，**armeabi-v7a**，无 root，release 包 `run-as` 不可用 |
| 投影仪（坚果 N1S Pro） | `192.168.1.16:5555`，Android 9，**armeabi-v7a**，可自由安装（用户已授权直接安装） |
| 手柄 | GameSir 超新星（Nova Pro），蓝牙名 `GameSir-Nova Pro`；蓝牙模式：背部拨到蓝牙档 + 同时长按 A+HOME 到通道灯 3/4 快闪 |

**设备规则（必须遵守）：**
- **电视（192.168.1.24）**：APK **只传输文件，不代为安装**。推到 `/sdcard/Download/` 和 `/sdcard/RetroTV/`，用户自己在电视上点安装。
- **坚果投影（192.168.1.16）**：用户已明确授权 **直接 `adb install -r` 安装**。
- 电视无 root、无 `su`，release 包 `run-as` 报 `package not debuggable`；排查应用状态只能靠 `adb logcat`（应用日志 tag 为 `RetroTV` / `RetroCore`）。
- 电视缺 `DocumentsUI` 组件，系统文件选择器不可用，所以应用只保留 JSON 资源库形式，没有本地/U 盘导入。

ADB 连接（adb 在 PATH 里，Android SDK platform-tools）：
```bash
adb connect 192.168.1.24:5555    # 电视
adb connect 192.168.1.16:5555    # 坚果投影
adb devices                      # 两台都在列表里
```
> Windows Git Bash 下 adb 的 `/sdcard/...` 路径会被 MSYS 转义，命令前加 `MSYS_NO_PATHCONV=1`（例：`MSYS_NO_PATHCONV=1 adb -s 192.168.1.24:5555 shell "ls /sdcard/Download"`）。
> 投影仪经常处于休眠：`adb -s 192.168.1.16:5555 shell input keyevent KEYCODE_WAKEUP`，再 `am start -n com.retrotv.gamebox/.MainActivity` 才看得到画面。

## 3. 静态资源服务器（端口 8000）

- 端口：**8000**，绑定 `0.0.0.0`，目录 `D:\RetroTV-Library`。
- 启动（用 `tools/serve_library.py`，支持 HTTP/1.1 keep-alive、gzip 和错图上报接口）：
  ```bash
  python tools/serve_library.py --dir D:\RetroTV-Library --port 8000 --bind 0.0.0.0
  ```
- 错图上报：App 长按海报磁贴 → 游戏菜单 →「上报封面有误」，POST `/report_cover`，服务端把 JSON 行追加到 `D:\RetroTV-Library\reports\cover_reports.jsonl`（字段 time/ip/id/title/system/cover/reason/note）。
- 立即选图（0.5.4 新增）：
  - `POST /cover_candidates`，请求 `{id,title,system,cover}`，服务端复用 `tools/fetch_covers2.py` 的 `ZH_ALIAS` 中文→盒绘词典和 `tools/_boxlist/*.json` 盒绘文件名清单（**均随仓库入库**），按「最长中文关键词的别名 + 标题英文片段」打分排序（精确 > 包含 > 反向包含；同分优先 USA/World > Europe > Japan），返回最多 **6 张**候选：`{ok, id, candidates:[{name, url}], note}`；`url` 是相对路径 `candidates/<id>/<n>_<hash>.png`。
  - 候选图经 `gh api` 从 `libretro/libretro-thumbnails` 的 `Named_Boxarts` 下载，PIL 缩到 **200x120 PNG** 缓存到 `D:\RetroTV-Library\candidates\<id>\`（含 `meta.json`），同一 id+title+system 再请求直接秒回缓存。无匹配返回 `candidates: []` + note。
  - `POST /choose_cover`，请求 `{id,title,system,cover,candidate,name}`：校验 `candidate` 必须在 `candidates/` 下；按 `index.json` 定位该游戏 cover 路径（其次用请求里的 cover URL path，且必须落在 `covers/` 下）；用 `.part` + `os.replace` 覆盖封面文件，并追加一行 `reason: "picked_cover"` 的 `reports/cover_reports.jsonl`（含 `chosen`/`chosen_name`/`target`）。非法 candidate 返回 HTTP 400。
  - 服务端运行依赖：`gh` 已登录（候选下载走 `gh api`）；`python` 需有 Pillow。
- 重启服务端：`Stop-Process -Id <旧PID>` 后 `Start-Process python tools\serve_library.py --dir D:\RetroTV-Library --port 8000 --bind 0.0.0.0`；接口自测可参考脚本化 POST 到 `http://127.0.0.1:8000`（候选 → 拉图校验 PNG → choose 校验封面字节与报告行，测完恢复原封面与报告）。
- 候选匹配与去重（0.5.6）：`build_candidates` 返回前按图片内容 SHA1 去重，重复的丢弃并从后续候选补位（最多仍 6 张）；下载的源图按 `candidates/_src/<system>_<sha1(name)[:12]>.png` 全局缓存，不同 id 命中同一盒绘只下一次。匹配打分在 `serve_library.py`：`_key_match_score` 改为 token 词边界优先（相等 1000 / 连续 token 拼接 820+ / 子串 700+ / 反向 680），`_rank_candidates_detail` 返回 `(name, strong)`；`strong=True` 需词边界命中且该 key 按词边界命中的去括号 base 名 ≤3（`mario/sonic/kirby/fzero/final/great/yoshi` 等泛用词不算高置信）；排序 strong 优先，再按分数、`_edition_rank`（Beta/Demo/Kiosk 等降权、Classic NES/Famicom Mini/Rev 降权）、`_region_rank`（正则兼容 `(USA, Australia)`）、名称；`english_fragments` 仅保留 norm 后长度 ≥5（词典别名仍 ≥4）。
- 离线预生成候选 `tools/pregen_candidates.py`（0.5.6）：扫描 index + `covers_unmatched.txt`，按新匹配预跑候选（`--unmatched` 只跑未匹配 / `--all` 全部有候选游戏 / `--max-fetch N` 限次 / `--stats` 只统计不下载），候选落 `candidates/<id>/`，**仅当首候选 `strong=True` 时自动把它覆盖为游戏封面**（`picked_targets` 去重，报告 reason 为 `pregen_pick`，并在 `reports/cover_reports.jsonl` 追加记录）。
- 资源库地址（应用内「资源库」页默认值就是它，`LibraryActivity.DEFAULT_REPO_URL`）：
  `http://192.168.1.3:8000/index.json`
- 验证：`curl -s -o /dev/null -w "%{http_code}\n" http://192.168.1.3:8000/index.json` 返回 200。
- 当前索引：**1893 个游戏** —— `fc 958`、`gba 458`、`nes 128`、`sfc 124`、`gbc 114`、`md 111`；封面 **按中文游戏名命名**（1893 个游戏共用 1746 张图，同系统内清洗后同名的版本包复用同一文件），存在 `covers_legacy/` 的是旧 id 命名备份，改名前的索引备份在 `index_before_rename.json`。`index.json` 里的 `url`/`cover` 字段已百分号编码，**拼接时不要再 encode 一次**。
- 候选预生成现状（0.5.6，2026-12-17）：`candidates/` 共 517 个 id 目录（516 个游戏有候选 + 旧调试 ID），`candidates/_src/` 790 张全局源缓存；`--unmatched` 预生成 19 个未匹配游戏（102 次请求，失败 0）并自动替换 11 张标题卡；`--all` 预生成 516 个有候选游戏（估算 2588 次 gh api 请求，首次 1 次下载超时后重跑补齐，最终失败 0）。标题卡自动替换只针对未匹配清单且首候选高置信（`strong_first`）的游戏，`--all` 阶段已无可自动替换项；`reports/cover_reports.jsonl` 共 22 行（`picked_cover` 9 + `wrong_cover` 2 + `pregen_pick` 11）；`covers_unmatched.txt` 剩 1335 个标题（对应 1746 张封面中 1295 张仍是标题卡）。
- 封面来源与维护：`tools/rename_covers.py`（id 命名 → 中文游戏名命名 + 同名合并，支持 --apply）；`tools/fetch_covers.py`（从 libretro 缩略图库下真实盒绘，经 `gh api`，现按 index 的 cover 路径写文件）；`tools/gen_title_covers.py`（没匹配到的生成中文标题封面，同样读 cover 路径）；`tools/import_chinese_packs.py`（三个中文合集 zip 导入 + FC 去重 + 重建索引与封面）。

## 4. 构建

环境：JDK 17（`C:\Users\Administrator\.jdks\corretto-17.0.13`）、Android SDK（platform 35 / build-tools 35 / NDK / CMake 3.22.1）、Gradle 8.10.2（离线缓存在 `C:\Users\Administrator\.gradle\wrapper\dists\gradle-8.10.2-bin\...\gradle-8.10.2\bin\gradle.bat`，**项目里没有 gradlew**）。

```bash
cd "C:/Users/Administrator/WorkBuddy AI/2026-12-16-22-50-56/RetroTV"
GRADLE=/c/Users/Administrator/.gradle/wrapper/dists/gradle-8.10.2-bin/a04bxjujx95o3nb99gddekhwo/gradle-8.10.2/bin/gradle.bat
$GRADLE assembleDebug   --offline -q      # 调试包
$GRADLE assembleRelease --offline -q      # 发布包（当前用 debug 签名，便于覆盖安装）
```
- 产物：`app/build/outputs/apk/release/app-{armeabi-v7a,arm64-v8a,universal,x86_64}-release.apk`
- 发版自动化（0.5.6）：`& 'C:\Program Files\Git\bin\bash.exe' 'tools/release.sh'`（沙箱需完整权限）。脚本自动读 `app/build.gradle.kts` 的 `versionName`，用上面的 Gradle/JDK 默认路径跑 `assembleRelease --offline -q --no-daemon`，并发把 4 个 ABI 复制为 `dist/RetroTV-<版本>-<abi>.apk`；支持 `--no-build`（只复制）和 `--help`。
- 发版时复制到 `dist/RetroTV-<版本>-<abi>.apk`（`dist/` 在 .gitignore 里，不进仓库）。
- 模拟器核心 `.so` 放在 `app/src/main/jniLibs/<abi>/libretro_{mgba,gambatte,fbneo,fceumm,snes9x,genesis_plus_gx}.so`，**不入 git**，新环境先跑 `python tools/fetch_cores.py` 下载。
- 拼音词表 `app/src/main/assets/pinyin_initials.txt` **已入库**；若需重新生成：`python -m pip install pypinyin` 后 `python tools/gen_pinyin_initials.py`。
- 改版本号：`app/build.gradle.kts` 里 `versionCode` / `versionName` 同步 +1 / 改号。

## 5. 推送到电视（只传文件，不安装）

```bash
cd "C:/Users/Administrator/WorkBuddy AI/2026-12-16-22-50-56/RetroTV"
adb connect 192.168.1.24:5555
APK=dist/RetroTV-0.3.6-mvp-armeabi-v7a.apk     # 电视是 32 位，只用 armeabi-v7a 包
MSYS_NO_PATHCONV=1 adb -s 192.168.1.24:5555 push $APK /sdcard/Download/RetroTV-0.3.6-mvp-armeabi-v7a.apk
MSYS_NO_PATHCONV=1 adb -s 192.168.1.24:5555 shell "mkdir -p /sdcard/RetroTV"
MSYS_NO_PATHCONV=1 adb -s 192.168.1.24:5555 push $APK /sdcard/RetroTV/RetroTV-0.3.6-mvp-armeabi-v7a.apk
```
- 然后告诉用户：在电视上打开 `/sdcard/Download/` 或 `/sdcard/RetroTV/` 点 APK 覆盖安装（**不要执行 `adb install`**）。
- 电视上次在线时装的是 `0.3.5-mvp`；`0.3.7-mvp` 尚未推送（推送时把命令里的 APK 换成 `dist/RetroTV-0.3.7-mvp-armeabi-v7a.apk`）。

## 6. 安装到坚果投影（可直接装）

> **注意**：投影仪是用户的日常使用设备，**不要拿它做开发调试/验证**（用户 2026-12-17 明确要求）；日常验证用 Android 模拟器或主机接口单测。下面命令仅在发版安装时使用。

```bash
adb connect 192.168.1.16:5555
adb -s 192.168.1.16:5555 install -r dist/RetroTV-0.3.6-mvp-armeabi-v7a.apk
adb -s 192.168.1.16:5555 shell am start -n com.retrotv.gamebox/.MainActivity
adb -s 192.168.1.16:5555 shell "dumpsys package com.retrotv.gamebox | grep versionName"   # 确认版本
```
- 投影仪当前已装 **`0.5.5-mvp` release 版**（versionCode 29，`adb install -r` 成功）；0.3.7 时已扫描完 1893 个游戏（封面按需实时拉取）。
- 投影仪偶尔会弹出系统固件升级覆盖页「系统升级已就绪」（按钮「立即升级」FOCUSED、「关机时升级」），它会盖住 App 且 `dumpsys` 里 MainActivity 仍是 resumed；**按一次 `KEYCODE_BACK` 关掉它**（它会顺带退到桌面，再 `am start -n com.retrotv.gamebox/.MainActivity` 即可），**切勿点「立即升级」**。
- 截屏验证（设备常休眠，先唤醒）：
  ```bash
  adb -s 192.168.1.16:5555 shell input keyevent KEYCODE_WAKEUP
  MSYS_NO_PATHCONV=1 adb -s 192.168.1.16:5555 shell "screencap -p /sdcard/_s.png"
  MSYS_NO_PATHCONV=1 adb -s 192.168.1.16:5555 pull /sdcard/_s.png shot.png
  ```
- 模拟遥控器操作：`adb shell input keyevent KEYCODE_DPAD_UP/DOWN/LEFT/RIGHT/CENTER/BACK`、`input tap x y`（投影仪 1920x1080 全屏，横屏）。注意 tap 搜索框后焦点不一定落在搜索框上，建议用 D-pad 移到搜索框（金色描边）再按 OK。

## 7. 推送到 GitHub（注意 TLS 问题）

**git 直推在本机会失败**：`fatal: unable to access 'https://github.com/qqchenkaiyu/RetroTV.git/': schannel: failed to receive handshake, SSL/TLS connection failed`。
所以流程是：**本地 git commit（保留完整历史）→ 用 `gh api` 推送**（gh 已登录 `qqchenkaiyu`，keyring 存着 token；本机访问 GitHub API 正常）。

关键坑（都踩过）：
- 远端 main 的提交可能不是本地 HEAD 的父提交（上次是 API 创建的 `dcd4559`），所以要先查远端 HEAD 和它的 **tree SHA**：
  ```bash
  gh api repos/qqchenkaiyu/RetroTV/git/ref/heads/main --jq '.object.sha'
  gh api repos/qqchenkaiyu/RetroTV/git/commits/<远端sha> --jq '.tree.sha'
  ```
- `git/trees` 的 `base_tree` 必须是 **tree SHA**，不能是 commit SHA（否则 422 Invalid tree info）。
- gh api 传数组要写 `-f "tree[][path]=..." -f "tree[][mode]=100644" -f "tree[][type]=blob" -f "tree[][sha]=<blob>"`；直接 `--input` 传 JSON 会被当 query 参数导致 422。
- 创建 blob 用 `-F content=@<本地文件路径> -f encoding=utf-8`（base64 方式在本机报 422）。
- 创建 commit 用 `-f message=... -f tree=<tree> -f "parents[]=<远端sha>"`。
- 更新 ref 用 `PATCH repos/qqchenkaiyu/RetroTV/git/refs/heads/main -f sha=<新commit> -F force=false`。

一次完整推送示例（只提交**改动的文件**，其余文件在远端 tree 里保持不变）：
```bash
cd "C:/Users/Administrator/WorkBuddy AI/2026-12-16-22-50-56/RetroTV"
git add <改动文件> && git commit -m "..."
REMOTE=$(gh api repos/qqchenkaiyu/RetroTV/git/ref/heads/main --jq '.object.sha')
BASETREE=$(gh api repos/qqchenkaiyu/RetroTV/git/commits/$REMOTE --jq '.tree.sha')
ARGS=(-X POST -f "base_tree=$BASETREE")
for f in <改动文件列表>; do
  SHA=$(gh api repos/qqchenkaiyu/RetroTV/git/blobs -X POST -f encoding=utf-8 -F "content=@$f" --jq '.sha')
  ARGS+=(-f "tree[][path]=$f" -f "tree[][mode]=100644" -f "tree[][type]=blob" -f "tree[][sha]=$SHA")
done
TREE=$(gh api repos/qqchenkaiyu/RetroTV/git/trees "${ARGS[@]}" --jq '.sha')
MSG=$(git log -1 --pretty=%B)
COMMIT=$(gh api repos/qqchenkaiyu/RetroTV/git/commits -X POST -f "message=$MSG" -f "tree=$TREE" -f "parents[]=$REMOTE" --jq '.sha')
gh api repos/qqchenkaiyu/RetroTV/git/refs/heads/main -X PATCH -f "sha=$COMMIT" -F force=false --jq '.object.sha'
```
- 推完核对：`gh api repos/qqchenkaiyu/RetroTV/contents/<新文件>` 应能看到新文件。
- 不要提交 `dist/`、`app/build/`、`jniLibs/`、`tmp_*` 截图等（`dist/`、`app/build/`、`jniLibs/` 已在 .gitignore；临时截图记得删）。

## 8. 当前功能清单（截至 0.5.6-mvp）

- **海报墙**：RecyclerView 5 列网格；分类按钮 全部 / 收藏 / GBA / GBC / FC / SFC / MD / 街机；封面缺失回退彩色系统标签；焦点记忆。
- **收藏（0.5.4 新增）**：磁贴封面左上角 ☆ 星标可直接点击收藏/取消（★ 金色 / ☆ 灰色，`focusable=false` 不抢遥控器焦点）；「收藏」分类过滤 `allGames.filter { it.id in favoriteIds }`，**混合显示各模拟器的收藏游戏**；收藏存独立 SharedPreferences `"favorites"/"ids"`（`data/Favorites.kt`），重新扫描资源库不丢；收藏分类空状态有专属提示文案。
- **长按游戏菜单（0.5.4）**：长按磁贴弹出「游戏菜单」对话框：游戏标题 + 系统 +「☆ 加入收藏 / ★ 取消收藏」「换一张封面（立即选图）」「上报封面有误」「取消」；遥控器方向键 + OK 可用（触摸长按打开时首项设了 `isFocusableInTouchMode`，单次 OK 即可触发）；关闭后恢复列表焦点。0.5.5 起改为**全屏 `android.app.Dialog` + 居中卡片**（`android.app.Dialog(this, R.style.DarkDialog)` + `FrameLayout` scrim + `bg_dialog` 卡片，宽 0.48 屏），不再用 `AlertDialog`（见 §10 第 12 条）。
- **立即选图（0.5.4 新增）**：游戏菜单 →「换一张封面（立即选图）」→ `RepoClient.fetchCoverCandidates`（裸 Socket POST，60s 超时）→ 3 列候选网格对话框（最多 6 张，后台 `RepoClient.fetchBytes` 拉缩略图，名称两行）→ 选定后 `RepoClient.chooseCover` 提交服务端覆盖封面 → `GameAdapter.invalidateCoverCache` 清本地缓存并删封面文件 → 重新拉新封面刷新磁贴 + Toast「封面已更换」；候选为空/获取失败/更换失败各有 Toast 提示。0.5.5 起候选对话框同样是全屏 Dialog + 居中卡片（宽 0.86 屏、高 ≤90% 屏），网格放 `android.widget.ScrollView`、图片高度按可用空间自适应、取消按钮固定底部。
- **首字母搜索（0.3.6 新增）**：标题栏搜索框，输入中文拼音首字母实时过滤，每多一个字母结果更少（实测 1893 个里 `K`→765、`KD`→123、`KDYG`→67）。
  - 输入：遥控器数字键 T9（`2=ABC` … `9=WXYZ`）、实体键盘 A-Z、中文直接输入；自绘对话框，**不弹系统软键盘**。
  - 匹配优先级：连续首字母（`Pinyin.matchesCompact`）→ 首字母子序列（`matchesSubsequence`）→ 中文包含（`matchesChinese`）。
  - 键位：对话框内 返回 = 退格（字母删完才退出）、长按返回 = 清空；主界面长按返回 = 清空搜索；切分类自动清空搜索。
  - 注意：GBC 标题形如 `K 口袋妖怪-银[...]`（开头是排序用的单字母前缀），`Pinyin.stripTitle()` 会去掉它再算首字母。
  - 代码：`data/Pinyin.kt`、`MainActivity.kt`（`SearchInputView`、`showSearchDialog`、`filterBySearch`、`onSearchChanged` 120ms 防抖）。
  - 系统软键盘（0.5.1 修复）：搜索输入框为原生 `EditText`（Gboard 拒绝自绘 `BaseInputConnection` 的 TextView），弹窗显示后延迟 `showSoftInput` 并加 `IME_FLAG_NO_FULLSCREEN | IME_FLAG_NO_EXTRACT_UI` 防横屏全屏提取；T9 与 BACK 退格逻辑保留。
  - 进入结果（0.5.3 新增）：搜索对话框里有「进入结果列表（N 个）」按钮（文案随命中数更新）；遥控器确定键、软键盘「完成」键、该按钮都能收掉对话框并把焦点落到结果列表第一项（自动滚到顶部），再按 OK 即开始游戏。
- **错图上报（0.5.2 新增，0.5.4 起入口移到长按游戏菜单）**：`RepoClient.reportWrongCover` 以裸 Socket POST 到资源库服务 `/report_cover`，服务端落盘 `reports/cover_reports.jsonl`，App Toast 反馈。
- **封面（0.5.6 增强）**：
  - 服务端候选去重：`build_candidates` 按图片 SHA1 去重并从后续候选补位；源图全局缓存 `candidates/_src`；匹配改用 token 词边界打分 + 泛用词降级 + 版本/区域偏好（详见 §3）。
  - 离线预生成与自动替换：`tools/pregen_candidates.py` 预生成候选至 `candidates/<id>/`，高置信（`strong=True`）首候选自动覆盖未匹配标题卡（报告 `pregen_pick`）。
  - 客户端加载优先级与取消（`ui/GameAdapter.kt`）：`ThreadPoolExecutor + PriorityBlockingQueue`，新绑定的磁贴优先（`CoverTask.seq` 大者先执行）；最近 60 个活跃 holder 以内才加载，滚出屏幕或被回收的任务会被 `cancelled` 不再落盘；`invalidateCoverCache` 也会取消在途任务。
- **公共弹窗 `ui/CardDialog.kt`（0.5.6 新增）**：全屏 `Dialog(this, R.style.DarkDialog)` + `FrameLayout` scrim（点空白关闭）+ 居中卡片（`R.drawable.bg_dialog`，`boardWidthRatio` / `boardHeight` 可配，`onShow`/`onDismiss` 回调，`focusInTouchMode` 方便触摸模式首项拿焦点）。主界面游戏菜单、候选网格弹窗、模拟器存档槽位弹窗均复用它。
- **模拟器即时存档缩略图（0.5.6 新增）**：保存即时存档时置 `pendingThumbSlot`，GL 线程在 `onDrawFrame` 取当前帧（RGBA→ARGB）缩放 160 宽 PNG 写到 `files/states/<keyName>_s<slot>.png`（临时文件+改名）；槽位弹窗（保存/读取/删除）每个槽位左侧 112×80dp 缩略图框，有图显示 PNG，无图/旧存档显示「无缩略图」；删除槽位时连带删除 `_s<slot>.png`。
- **模拟器**：6 核心自动选择（扩展名映射见 README）；GLSurfaceView 渲染 + AudioTrack 音频；Gambatte 失败自动回退 mGBA。
- **手柄**：HID 按键/摇杆映射，设置页可重映射（`RemapActivity`、`InputMapper`）；遥控器兜底。
- **存档**：SRAM 自动保存 `.srm`；3 个即时存档槽位（保存/读取/删除/显示时间；0.5.6 起带缩略图）。
- **加速**：1x / 1.5x / 2x / 3x / 4x，音频同步；暂停菜单可临时开关。**没有连发**（手柄硬件自带）。
- **FPS**：可开关，游戏右上角实时显示。
- **独立设置页** `SettingsActivity`：缓存数量（1-200，默认 20）、手柄重映射入口、加速、FPS、**封面实时拉取线程数（1-16，默认 3，键名仍为 `scan_threads`）**；游戏暂停菜单可直接进入设置。
- **JSON 资源库扫描** `RepoScanManager`：应用级后台，**只拉索引写库，不再批量下载封面**（1893 项扫描写库约 1s）；封面改由 `GameAdapter` 在海报墙显示时**实时拉取**（线程数沿用设置页配置，MIN_PRIORITY，下完落盘 `files/covers/<id>.png` 并 notifyItemChanged 回填，下次翻页直接用缓存；旧版本已下载的封面文件按 id 命名可直接复用不重下）；批量写库 `GameStore.addAll`，进度节流 500ms，结束显示新增/更新/失败/已缓存封面数和失败原因。`Game` 新增 `coverUrl` 字段（持久化在 games.json）。
- **按需下载**：点游戏才下单个 ROM，落盘后按 `Content-Length` 二次校验；`exists() && length() > 0` 才算已缓存（修过 0 字节残留导致 GBC 报 `ROM is missing or too small` 的 bug）；LRU 淘汰。

## 9. 代码导航

```
app/src/main/
├─ cpp/retro_bridge.c              # libretro JNI 桥：核心加载、音视频/输入回调、帧转换、存档
├─ java/com/retrotv/gamebox/
│  ├─ MainActivity.kt              # 首页：海报墙、分类、搜索框+输入对话框、按需下载、LRU
│  ├─ LibraryActivity.kt           # 资源库页：JSON 地址、扫描、进度、失败明细
│  ├─ SettingsActivity.kt          # 设置页：缓存/手柄/加速/FPS/扫描线程数
│  ├─ RemapActivity.kt             # 手柄重映射
│  ├─ EmulatorSettings.kt          # 全局配置持久化（SharedPreferences "cfg"）
│  ├─ EmulatorActivity.kt          # 模拟器页：GL、音频、输入、加速、FPS、暂停菜单、存档
│  ├─ emu/RetroCore.kt             # JNI 声明与核心映射
│  ├─ emu/InputMapper.kt           # 按键/摇杆映射
│  ├─ data/GameStore.kt            # games.json 读写、缓存目录、LRU、addAll 批量写入
│  ├─ data/RepoClient.kt           # index.json 解析、ROM/封面下载（含大小校验）
│  ├─ data/RepoScanManager.kt      # 后台扫描、线程池、进度广播
│  ├─ data/Pinyin.kt               # 拼音首字母表、匹配（compact/subsequence/chinese）
│  ├─ data/Favorites.kt            # 收藏 ids（SharedPreferences "favorites"/"ids" StringSet）
│  ├─ ui/CardDialog.kt             # 公共全屏卡片弹窗（scrim + bg_dialog + onShow/onDismiss）
│  └─ ui/GameAdapter.kt            # 海报墙适配器（含星标状态、invalidateCoverCache、封面加载优先级/取消）
├─ assets/pinyin_initials.txt      # 拼音词表（3768 行，入库）
└─ res/                            # 布局、主题、drawable（bg_search.xml 等）
tools/                             # fetch_cores / fetch_covers / fetch_covers2 / rename_covers / gen_title_covers / gen_pinyin_initials / import_chinese_packs / gen_assets / build_testrom / serve_library / pregen_candidates / release.sh
  └─ _boxlist/*.json               # 各平台 libretro 盒绘文件名清单（服务端候选匹配依赖，已入库）
```
- 应用日志：`Log.i/w("RetroTV", ...)`、核心日志 tag `RetroCore`；`adb -s <设备> logcat -d -t 300 | grep -iE "RetroTV|RetroCore|AndroidRuntime"`。
- 配置键（`EmulatorSettings`）：`fastForward`、`speed`、`showFps`、`scan_threads`。
- `LibraryActivity.DEFAULT_REPO_URL = "http://192.168.1.3:8000/index.json"`（换服务器 IP 要改这里）。

## 10. 已知问题 / 待办

1. **搜索对话框焦点**：投影仪上用 `adb input tap` 点标题栏搜索框后，焦点偶尔落到列表第一项或「资源库」按钮上（D-pad 导航时正常）。如果用户反馈「点搜索框没反应」，可考虑给 `searchBox` 加 `nextFocus*` 或让 `MainActivity` 收到某个遥控器键时直接打开搜索。弹窗打开后会自动弹出系统软键盘（0.5.1 起）；输入后按确定键、软键盘「完成」键或「进入结果列表」按钮即可进入结果（0.5.3 起）。
2. **搜索输入用 T9 数字键**：多个字母共用一个数字键（2=ABC），目前是「按一下出第一个字母」，同键多字母只能靠实体键盘/外接输入法；如需「连按切换字母」可增强 `SearchInputView.onKeyDown`。
3. **封面**：1746 张封面中仍有 1295 张是脚本生成的中文标题封面（0.5.6 预生成候选后 `pregen_pick` 自动替换了 11 张；剩余 1335 个标题在 `D:\RetroTV-Library\covers_unmatched.txt`），候选已预生成到 `candidates/<id>/`（516 个游戏有候选，共 2760 张候选图），客户端长按选图秒回；低置信候选保留标题卡由用户手动选。
4. **街机**：FBNeo 需要对应 romset 和 `neogeo.zip` BIOS（放应用 `files/system`），资源库里目前没有街机游戏。
5. **MD 的 `.bin/.cue`**：Sega CD 类格式在导入时被跳过（记录在 `D:\RetroTV-Library\skipped.txt`）。
6. 本机资源服务器（端口 8000）现由 `tools/serve_library.py` 常驻（不再是 `python -m http.server`），日志在 `tools/serve_library.out.log` / `.err.log`；电脑重启或脚本停了就 404/拒绝连接，电视/投影扫描前先确认它活着。
7. 投影仪当前已装 **`0.5.5-mvp`**（versionCode 29）；`0.5.6-mvp`（versionCode 30，含候选去重/预生成自动替换、CardDialog、封面加载优先级/取消、即时存档缩略图、release.sh）发布包已构建在 `dist/`，待用户安装（**不要拿投影做调试/验证**）。电视上次在线时装的是 `0.3.5-mvp`，后续版本尚未推送到电视，电视在线后按 §5 流程推送（只传不装）。
8. 本机用 Qoder/沙箱终端跑 gradle 时，CMake/ninja 子进程会因沙箱写限制假报 `C++ build system [build] failed`；需以完整权限 + `--no-daemon` 执行（手动跑 ninja 会显示 no work to do，具迷惑性）。
9. **Android 模拟器验证环境（AVD Medium_Phone_API_35，android-35 google_apis_playstore x86_64）**：
   - 默认 2G RAM + `-gpu swiftshader_indirect`（纯软件渲染 1080x2400@420）+ Play 商店后台，会导致内存吃满/swap 抖动/load 20+，安装和操作极慢甚至 ANR。
   - 调优：`%USERPROFILE%\.android\avd\Medium_Phone.avd\config.ini` 改 `hw.ramSize=4096`、`hw.cpu.ncore=4`、`hw.keyboard=yes`；启动命令 `emulator.exe -avd Medium_Phone_API_35 -no-snapshot -gpu angle_indirect -no-audio -no-boot-anim -no-window -memory 4096 -cores 4`（宿主 Ryzen 7 5800X / 64G 内存 / RX 6700 XT，WHPX 可用）；启动后 `settings put global window_animation_scale 0`（以及 transition/animator 两项）并 `pm disable-user --user 0 com.android.vending`。调优后冷启动 MainActivity 从 +18s 降到 1~1.5s。
   - 安装用 `adb install --no-streaming -r <x86_64 apk>`（streamed install 曾卡数分钟）。
   - Windows PowerShell 下 `adb exec-out screencap -p > x.png` 会把二进制写成 UTF-16 损坏 PNG，改用 `adb shell screencap -p /sdcard/x.png; adb pull /sdcard/x.png x.png`。
   - UI 断言用 `adb shell uiautomator dump /sdcard/ui.xml; adb pull /sdcard/ui.xml`，PowerShell 里 `python -X utf8` 解析中文（注意 PowerShell 管道给 python 的 stdin 会按 GBK 编码导致中文乱码，临时脚本要用 UTF-8 文件；PowerShell 的 `-like '?? *'` 会匹配空格开头的已修改行，清理 untracked 文件不要用它筛 git status）。
   - 模拟器可当第二台验证设备，但真机（坚果投影 1920x1080@320dpi Android 9，冷启动约 1.3s，已授权 adb）更流畅；纯逻辑/接口用主机直连 `127.0.0.1:8000` 做 HTTP 单测最快。
10. **焦点坑（0.5.4 已修）**：`rv.findFocus()` 可能返回 `RecyclerView` 自身，此时 `getChildViewHolder` 抛 `IllegalArgumentException: View ... is not a direct child of ...RecyclerView`；`currentFocusedPosition()` 已改为沿 parent 找到 `rv` 的直接子项再取 ViewHolder，`restoreListFocus(position<0)` 直接返回。触摸长按打开对话框后系统处于 touch mode，首项需 `isFocusableInTouchMode = true` 才能在 onShow 里成功拿焦点，否则第一次按 OK 只落焦不触发点击。
11. **本机命令执行约定（2026-12-17 起）**：优先用 **Git Bash**（`C:\Program Files\Git\bin\bash.exe`，bash 5.2；git/adb/python/gh 均在 PATH，gradle 仍需上面的绝对路径）写 `.sh` 脚本再执行，避免 PowerShell 5 的二进制重定向损坏 PNG、管道给 python 按 GBK 乱码、`&&` 不可用、引号解析等坑。Git Bash 下注意：`adb shell` 传 `/sdcard/...` 要加 `MSYS_NO_PATHCONV=1`；bash 里 `?` 同样是单字符 glob，**不要用模式匹配去筛 `git status` 输出再删除**（应解析 porcelain 前两列是否为 `??`，或先 `git clean -nd` / `git rm --cached` 预览，或显式列路径）；输出 UTF-8 中文加 `export PYTHONIOENCODING=utf-8` + `python -X utf8`。
12. **投影上对话框被裁（0.5.5 已修）**：坚果投影 Android 9（1920x1080@320dpi）把 `AlertDialog` wrap 内容的高度压到约半屏（~525px），长按游戏菜单底部「上报封面有误」「取消」被裁掉、候选网格两行也被裁。修复：两个对话框都改为全屏 `android.app.Dialog(this, R.style.DarkDialog)`（`window.setLayout(MATCH_PARENT, MATCH_PARENT)` + 透明窗口背景）+ `FrameLayout` scrim（点击空白 dismiss）+ 居中卡片 `LinearLayout`（`R.drawable.bg_dialog`，`isClickable=true` 吃点击，宽 0.48 / 0.86 屏）；候选网格放入 `ScrollView`（weight 1）+ 图片高度按可用空间动态计算 `coerceIn(dp(44), dp(150))`。`menuButton`/标题/间距等尺寸统一用 `dp(v)`。2026-12-17 已在投影上实测菜单/候选弹窗完整显示、按钮不再被裁，用户反馈使用正常；当时用 `adb shell input keyevent KEYCODE_BACK` 注入返回键未能关闭全屏 Dialog（疑似 adb 注入路径问题，用户实际遥控器操作正常），如后续有反馈再排查。
13. **0.5.6 实施与验证（2026-12-17）**：
    - 候选匹配改进后 `pregen_candidates.py --unmatched` 为 19 个未匹配游戏生成候选（消耗 102 次下载，失败 0），其中高置信 11 张标题卡自动替换为盒绘（报告 `pregen_pick` 11 条，其余低置信保留标题卡）；`--all` 预生成 516 个有候选游戏（估算 2588 次请求，最终失败 0，结果见 §3 统计），已无可自动替换项。
    - 背景：原匹配把 `english_fragments` 的短英文片段（如 `seed`/`zero`/`mario`/`sonic`）当 spec key 做子串匹配，造成大量错配（Gundam Seed → 全部 SEED 作、F-Zero → zero 类游戏、Dr. Mario 等）；现已改为词边界打分 + 泛用词降级 + `english_fragments` 长度 ≥5，并补充/修正 `ZH_ALIAS`（水浒传去 `sui ko`，新增马里奥医生、耀西的饼干/蛋/岛、星之卡比梦之泉、索尼克战斗、极速传说、幽游白书Final、JuJu传说等）。
    - 模拟器（emulator-5554，x86_64 0.5.6-mvp）验证：长按磁贴弹出 CardDialog 游戏菜单；「换一张封面」服务端返回去重后 3 张（3 张都在 `candidates/<id>/` 且内容互异），候选弹窗 3 张卡片 + 满宽取消按钮正常；启动三国志5（MD）按 BACK 暂停菜单 → 保存即时存档 → CardDialog 槽位弹窗 3 行均显示「无缩略图」占位、首行高亮 → 点槽位 1 Toast「已保存到槽位 1」→ 重新打开读取/删除槽位弹窗，槽位 1 左侧显示游戏画面缩略图（「槽位 1（12-17 04:08 · 1012KB）」），加载成功 Toast「已读取槽位 1」；删除槽位 1 后槽位回到「无缩略图 /（空）」；logcat 无崩溃。
    - 注意：release 包不可 `run-as`，模拟器上无法直接 `ls files/states/`，存档缩略图存在性通过读取/删除弹窗 UI 确认；若需命令行排查需用调试包或模拟器 root。

## 11. 常用排查速查

```bash
# 电视/投影当前前台页面、已装版本
adb -s 192.168.1.16:5555 shell "dumpsys package com.retrotv.gamebox | grep -E 'versionName|versionCode'"
# 看应用崩溃/日志
adb -s 192.168.1.16:5555 logcat -d -t 300 | grep -iE "RetroTV|RetroCore|FATAL|AndroidRuntime"
# 服务器是否活着
curl -s -o /dev/null -w "%{http_code}\n" http://192.168.1.3:8000/index.json
# 投影能否连到本机服务器
adb -s 192.168.1.16:5555 shell "ping -c 1 -W 2 192.168.1.3"
```
