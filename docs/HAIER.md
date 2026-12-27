# 海尔 Android 4.0.4 播放适配 · V4.57

[海尔分支](https://github.com/dddsssaaa/TVBoxOS/tree/haier-api15) · [构建记录](https://github.com/dddsssaaa/TVBoxOS/actions) · [上游基线](https://github.com/rbqvq/TVBoxOS/tree/3c6b948573fb3a9f35af8997e59065b1c500da07)

本分支把此前在 Legacy APK 上验证的改动移植回 Java 工程。保留上游历史，可用 `git diff 3c6b948...haier-api15` 查看差异。原始 Legacy APK 样本 SHA-256 为 `044b8a2fd69af1f9bb2401ec6278f9352256340dfd3ad1a25db2357252ee8dd0`。该哈希用于辨认样本，无法仅凭它确认当时的编译提交。

## 改动位置

- V1 至 V3.1 的兼容性和解码排查保留了 API 15 适配与 IJK 备用设置。主路径使用电视系统播放器，API 16 以下跳过音轨查询，避免进入详情页时崩溃。
- V4 至 V4.3 的电视内 HLS 中转见 [Relay.java](../app/src/main/java/haier/v4/Relay.java)。根据此前修改版中的自有类反编译结果和 smali 恢复了 Java 实现，接入 [HaierPlayer](../app/src/main/java/haier/v4/HaierPlayer.java)。历史试验包、反编译出的第三方库和整份 smali 目录没有纳入本分支。
- V4.43 保留详情页小窗自动播放、SurfaceView 和全屏切换。入口在 PlayerHelper、DetailActivity、PlayFragment 和 PlayActivity。
- V4.50 至 V4.51 的选线、页面解析和验证见 [routes](../app/src/main/java/haier/routes)。支持无指定外部解析器的类型 0/1 接口。优先记住同集播放进度已推进的线路，其次优先直链。手选网页线路时先检查页面中的媒体地址，无法确认时保留原网页流程。
- 起播失败后先找同站未试过的同集直链，再查最多三个可搜索的 HTTPS JSON 站点，最后尝试剩余可用网页。跨站要求规范化片名、年份和集数匹配，并核对导演或至少两名演员。不会按固定站名轮换。
- V4.52 按同一来源、影片和集数共享断点。确认进度推进后每 12 秒记录一次，离开和断流时追加保存。提前结束、播放器报错或前台进度停滞 24 秒时，先回退约 3 秒在原线路重连一次。重连失败或再次中断则按上述规则找同集备用线路，超过上次中断位置 30 秒后恢复一次重连机会。暂停和失去焦点期间不计入卡顿时间。正常片尾、跳片尾和明确重新播放时清理共享断点。
- 对适用的点播 HLS 清单，按分片时长从断点附近重新生成本机播放列表。界面时长和进度仍使用整片时间。不同站点的剪辑差异会造成画面偏移。其它格式仍需播放器支持定位。
- [诊断代码](../app/src/main/java/haier/diag) 和 [测试工具](../tools) 独立存放。海尔网络模块使用 [curl 提供的 Mozilla CA 快照](https://curl.se/docs/caextract.html)（2026-12-03），更新时请核对来源和摘要。

## V4.57 快进、快退和换源续播

- 拖动进度或按键跳转时，中转立即撤销无关的在途下载（包括等待响应的请求），移除过期的排队预读任务。保留目标分片、已经向播放器发送数据的请求和仍有读者的磁盘分片。
- 取消请求时即归还下载名额。以播放器实际请求的分片为准，先满足当前读取，在目标数据可用后恢复后续预读。动态内存预算、磁盘上限和最近分片缓存沿用 V4.56。
- 线路探测和当前分片遇到 `ConnectException` 时，与超时共用一次补试机会，分别沿用 4 秒和 6 秒补试预算。已发出响应头的直传不重新拼接，HTTP 拒绝和证书错误不补试。
- 立即记录最后一次跳转目标。确认新位置开始推进前，忽略旧位置的进度回报，断流重连和换源时保留目标。正常播放后的断流仍按原规则回退约 3 秒。各源剪辑和分片边界可能导致实际落点有偏差。
- 电脑端模拟源覆盖明文和加密分片、阻塞下载、延迟退出、快进后的预读恢复和连续连接失败。单元测试覆盖连续跳转、快退、换源及片尾处理。电视实测待进行。

## V4.56 回读和网络超时

- 原厂播放器在起播、续播时有时会先读取下一片，再回到前一片。点播 HLS 中转最多保留最近 3 个已请求的旧分片。命中时直接复用，不因短距离回读而撤销前方预加载。普通直传遇到完整的小分片也可以边转发边留存。
- 历史分片与预读共用动态内存预算和 48 MiB 磁盘上限，旧分片最多占其中 16 MiB 磁盘。内存紧张时优先淘汰历史，切换播放或退出时清理。日志中的 `replay hit` 表示播放器再次请求时命中已读缓存。
- 线路探测超时后最多补试一次，补试上限 4 秒。当前分片加载遇到网络超时后等待 180 毫秒，最多补试一次，补试使用 6 秒的请求预算。尚未轮到的预读分片不会主动重试。直传仅在尚未发送响应头时补试，避免在已输出的数据后重复拼接。HTTP 拒绝、证书错误、存储不足不触发该超时补试。原有断流恢复和跨站切换继续生效。
- `haierRelaySmoke` 覆盖连续回读、历史淘汰、内存和磁盘复用、短暂超时恢复、重复超时停止、403 不补试及退出清理。

## V4.55 视频分片混合缓存

- 沿用 0、1、2.5、4 MiB 四档内存预读预算。小分片优先放在内存中，超过 2 MiB 或放不进当前预算的预读分片可转入应用私有缓存目录。系统内存紧张时停止新增预读。已知长度的普通分片支持写入过程中读取，需解码的分片在完整验证后提供给播放器。
- [SegmentStore](../app/src/main/java/haier/v4/SegmentStore.java) 限制所有播放会话同时只有一个磁盘写入者，单文件最多 16 MiB，总计最多 48 MiB。新写入要留出至少 300 MiB 空间。磁盘不可用时可回退内存或普通网络读取。不会向 U 盘写入。
- 不再需要的分片随播放窗口移动释放。换片、停止、退出时关闭会话，已打开的文件随最后一个读取者关闭释放。启动时只清理应用缓存根目录中符合新旧视频临时文件命名规则的残留文件。其他应用数据和观看记录保留。
- 本地诊断日志中，`disk ready` 表示写完，`disk streaming` 表示开始读取正在写入的分片，`disk served` 表示从文件交付成功。用退出前后的实际文件数和总字节数复核清理。原厂播放器的缓冲不足告警次数与用户感知的卡顿次数不等同。

## V4.54 起播优化

- [Net](../app/src/main/java/haier/routes/Net.java) 检查直链后，把合适的 HTTPS 清单交给本次播放的 [Opening](../app/src/main/java/haier/v4/Opening.java)。单一、同源且格式简单的子清单可提前请求。播放器仅在完整地址相同、没有自定义请求头且交接未过期时接收一次。支持取消和失败回退。探测与中转共用 OkHttp 连接池。
- 中转保留 768 KiB 清单上限，直接从受限的缓冲区解码。广告扫描时保留原始分片时长供重写使用，减少重复解析和目录字符串分配。延用 V4.53 的分片缓存预算、起播等待和恢复策略。
- 日志中 `list net` 分开显示收到响应头、读取正文、解码的耗时，`list work` 记录分类、广告扫描、重写和复用的时长条数。`list probe reused` 的等待时间与前面的网络请求有重叠，不能重复相加。用进入详情页到进度推进的时间比较整段起播。日志不包含清单地址或请求头内容。

## V4.53 点播缓冲与广告过滤

- 海尔系统播放器通过本地中转读取点播 HLS。最多两个预加载线程，按内存余量向前取 0 至 3 个分片。起播时目标是准备约 6 秒连续内容，最多为预加载额外等 2.5 秒。弱网下仍需等待首个可用分片。没有增加频繁卡顿换源的触发条件。
- [BufferBudget](../app/src/main/java/haier/v4/BufferBudget.java) 使用系统可用内存减去低内存阈值，并同时检查 Java 堆余量。两项中较紧的一项决定预算。系统报告低内存、系统余量低于 7 MiB 或堆余量低于 9 MiB 时停用预加载，其余按 1、2.5、4 MiB 分档。请求新分片时重新评估，采样间隔至少 900 毫秒。
- 4 MiB 是单次播放会话的分片数据上限，包含内存中保留的、正在分配和仍被播放器读取的分片。低内存时只按需读取当前分片。普通分片可回退到直接转发。初始两个普通分片仍可使用临时文件。网络库、播放清单、界面和原厂解码器另有内存开销。
- 设置中的「去广告」在海尔版默认开启，保留已有选择。修改后下次载入生效。[AdBreaks](../app/src/main/java/haier/v4/AdBreaks.java) 仅检查有限点播清单，识别成对的 CUE-OUT/CUE-IN，以及独立目录中路径与时长组合重复或带广告目录标识的短段。单凭时长和切段标记不会删除。候选总时长超过全片五分之一或结构无法确认时保留原清单。视频画面中嵌入的广告无法通过清单过滤。切换开关时按当前清单换算断点，来源剪辑或插入点变化可能带来时间偏差。
- 电脑端使用模拟源检查并发、内存降档、分片顺序、广告过滤与断点换算。电视实际流畅度和内存余量需另行实测。

## 打包和安装

**[下载最新签名 APK](https://github.com/dddsssaaa/TVBoxOS/releases/latest/download/TVBox-Haier-signed.apk)** · [查看历史版本和校验值](https://github.com/dddsssaaa/TVBoxOS/releases)

直接下载 `TVBox-Haier-signed.apk` 即可安装。在 `haier-api15` 分支推送代码会触发 [Haier API 15](../.github/workflows/haier.yml)，仅修改 Markdown 会跳过构建。编译、测试和验签通过后，独立的 release 任务复核提交和 APK 的 SHA-256，发布 APK 和 SHA256SUMS。发布标签包含应用版本、构建序号和重跑次数。每次发布保留独立版本，重跑旧构建不会替换更新构建的下载链接。

GitHub Releases 上的附件独立于 Actions 临时产物保存。`haier-api15-signed` 构建归档保留 14 天，`haier-build-input` 是未签名的中间文件。需要用 ADB 安装时，将同一版本的 APK 与 SHA256SUMS 下载到同一目录后运行下列命令。

```sh
shasum -a 256 -c SHA256SUMS
apksigner verify --min-sdk-version 14 --verbose --print-certs TVBox-Haier-signed.apk
adb install -r TVBox-Haier-signed.apk
```

独立签名任务仅在本仓库的 haier-api15 分支运行。GitHub 环境 `haier-signing` 只允许该分支。环境密钥 `HAIER_KEYSTORE_BASE64` 保存 PKCS12 的 Base64，`HAIER_KEYSTORE_PASSWORD` 保存密码。签名步骤使用临时文件，退出时删除。工作流会检查包名、最低版本、对齐、v1 签名和证书 SHA-256。证书指纹应为 `68c4562a5eda4efda5a9a6dfcea0c35c17226854dfafaeb9b479f7c9c39650c6`。只有可信人员应能向该分支推送或修改签名工作流。保留独立的本机备份，勿把密钥或密码提交到仓库。

### 本机备用构建

本机使用 JDK 17、Gradle 7.3.3、Android SDK 33 和 Build Tools 30.0.3。在仓库根目录执行以下命令。

```sh
gradle --console plain -PhaierOnly haierRelaySmoke :app:testLegacyDebugUnitTest :app:assembleLegacyRelease
```

APK 位于 `app/build/outputs/apk/legacy/release/`。测试用的 Android 替身仅在独立 JVM 测试中使用。测试覆盖播放列表、范围请求、分段缓存、标准 HLS 读取、同集匹配和网页解析，不需要真实片源。

如需手动签名，将本地构建的 APK 复制为 TVBox-Haier-unsigned.apk。把 Android Build Tools 加入 PATH，设置 KEYSTORE 指向自己的密钥库，由 apksigner 交互读取密码。旧电视需要 v1 签名。

```sh
zipalign -f 4 TVBox-Haier-unsigned.apk aligned.apk
apksigner sign --ks "$KEYSTORE" --v1-signing-enabled true --out Haier.apk aligned.apk
apksigner verify --min-sdk-version 14 --verbose Haier.apk
adb install -r Haier.apk
```

桌面名称为「TVBox 海尔版」，沿用「TVBox 诊断」的包名 `com.github.tvbox.haierdiag` 和签名，覆盖安装可保留原有设置。与原版 `com.github.tvbox.osc` 相互独立。首次运行默认读取 `clan://localhost/TVBox/tvbox-haier-direct-4.json`，也可在设置中选择自己的合法配置。仓库未附个人配置、历史、诊断会话或海尔签名密钥。

## 实机验证

1. 通过 `adb logcat -v time HaierTrace:I HaierV4:I '*:S'` 观察起播。核对小窗、全屏、退出全屏和返回列表。结合视频尺寸、播放进度和实际画面判断，单独收到 prepared 不代表正常显示。
2. 用同一部影片分别测试网页和直链，退出再进入检查选线记忆。用另一个站点确认能独立播放。
3. 在测试设备上从根目录运行 `sh tools/routecheck/build.sh`，用同一个密钥签名 `build/routecheck/unsigned.apk` 并安装。该独立测试包在准备阶段调用一次播放失败回调，会中断当前播放。分别选多线路站点和单线路站点，观察 switch、lookup、matched 和 success 日志，确认实际播放画面。测试结束只移除测试包。

```sh
adb shell am instrument -w -e source "$SITE_KEY" -e id "$VIDEO_ID" com.github.tvbox.haierdiag.test45/.RouteCheck
# 可选，指定毫秒位置，依次模拟提前结束和播放器错误，检查原线重连和换源后的进度
adb shell am instrument -w -e source "$SITE_KEY" -e id "$VIDEO_ID" -e position "$POSITION_MS" com.github.tvbox.haierdiag.test45/.RouteCheck
adb uninstall com.github.tvbox.haierdiag.test45
```

Release 只记录本地海尔诊断日志。可选的局域网调试仅在可信网络使用，在仓库根目录执行 `python3 tools/receiver.py "$HOST_IP" "$TV_IP"` 后构建 `:app:assembleLegacyDebug`。会话一小时有效，使用带随机令牌的明文 HTTP。调试 APK 包含临时会话，请勿分发。调试包默认签名与本地正式签名不同，切勿为此清除现有安装数据。

## V4.51-src 构建记录

[Actions 运行 51920774932](https://github.com/dddsssaaa/TVBoxOS/actions/runs/51920774932) 对应 [fec98e9](https://github.com/dddsssaaa/TVBoxOS/commit/fec98e953066e81cc79493831d8499dd979cfa04)。本机同一份源码的独立测试共通过 57 项中转检查、23 项选线检查和 13 项页面解析检查。该次 Actions 未签名 APK 的 SHA-256 为 `731f519e7ff5bb956702bc308c7d65c0a58d994621894430a9cb03537a4c4981`。签名后摘要会改变。

### Android 4.0.4 实机回归

在 API 15 上用本机签名的 Actions 产物覆盖升级，保留原诊断版数据。首次启动等待命令超时，随后进入首页。用同一部电影做了下列检查。

| 场景 | 观察结果 |
|---|---|
| 首页普通搜索 | 推荐卡片进入搜索，得到两个站点的同名结果。详情页的快速搜索在本次配置中关闭，未改动站点开关 |
| 历史记录和详情 | 记录保留，能打开详情，读到之前记住的网页线路。系统播放器跳过低版本不支持的音轨查询 |
| 网页与直链 | 天堂 dytt 解析后交给原生播放器，360zy 直链可播。两者均有进度推进及可见画面 |
| 小窗与全屏 | 合成器输入完整 1920×1080，预览区 470×264，全屏覆盖 1280×720 界面。返回后恢复预览 |
| 同站换线 | 模拟 dytt 起播失败，自动切换到 dyttm3u8。约 14 秒后进度推进，后续截图有画面 |
| 跨站换线 | 模拟 360zy 起播失败，匹配到巨量 jlm3u8。进度推进，后续截图看到了片头和正片。详情来源保留 360，实际线路在下方标出 |

两次模拟只触发起播失败回调，备用线路的查询、选择和播放均走应用实际流程。部分起播初期的截图为黑屏。本轮没有验收声音、音画同步、长时间播放、所有线路耗尽和连续剧连播。站点可用性随时间和网络变化。

## V4.52 断流验证

- 一次长片播放中，原厂播放器报告约 4,126 秒，同次请求的完整 HLS 清单时长约 8,540 秒。原厂播放器在中段也可能发出正常结束事件。现在使用整份点播清单判断是否到达片尾。
- Android 4.0.4 真机测试在约 1:07:50 模拟提前结束，360zy 重新起播并推进至 1:07:51。再次模拟播放错误后，应用自动匹配巨量的 jlm3u8，时间再次推进至 1:07:51，截图确认有画面。两个故障由独立测试组件触发，网络、换源、解码和进度采样均使用实际播放流程。
- 测试不覆盖整片长时间连续播放或不同剪辑的逐帧对齐。原厂播放器内部截断的具体条件尚未证实。
