# 传感器监控（Sensor Monitor）

一个 Android 应用（Kotlin + Jetpack Compose），把手机上的电池、传感器和定位数据做成桌面小部件和一组实用工具。界面支持中文和英文。

- 包名：`com.lonny.sensorwidget`
- 最低 Android 8.0（API 26），目标 API 36

## 功能

**仪表盘与小部件**
- 电池温度、电流、电压、功率，充电状态和发热等级
- 可配置的桌面小部件
- 今日步数（按本地日历日统计，重启手机不丢失）
- 信号强度

**传感器**：实时查看各个传感器的读数。

**工具**
- **运动追踪**：记录轨迹、配速、速度、分段和卡路里，轨迹显示在地图上。
- **超速提醒**：超过限速时提醒，连接 Android Auto 时语音播报。
- **加速测试**：零百加速、自定义速度区间、400 米等。GNSS 速度和加速度计融合，减少 GPS 更新慢带来的误差。
- **原路找回**：在商场、停车场、小区里记录走过的路，随时指引你回到起点。见下一节。

## 原路找回

用行人航位推算（PDR）在没有 GPS 的地方记录路线：计步、估算步长、推算每一步的方向，再用 GPS、指南针和气压计（楼层）修正。

**使用方式**
1. 在出发的地方点“开始记录”，正常走路，手机拿在手里、甩着或放进口袋都行。
2. 可以在途中“标记路标”、拍照、记车位号。
3. 想回去时选择“原路返回”（沿来路走回）或“最近路线”。
4. 结束后，这次行程保存在“历史记录”里，可以查看地图或简图。

**算法要点**（代码都在 `app/src/main/java/com/lonny/sensorwidget/Way*.kt`）

| 模块 | 作用 |
|---|---|
| `GyroAttitude` | 陀螺仪积分 + 游戏旋转矢量（GRV）做倾斜修正，按时间对齐处理传感器批量送达；短暂断流沿用当前转速，长断流用参考姿态补上 |
| `GyroBias` | 学习陀螺仪自身的固定零偏（个别手机可达 3°/分以上，表现为航向慢慢漂移）：看指南针北向在陀螺坐标系里的长期变化，或手机静置时的读数；确定后才扣除，并按机型保存，没有 GPS 和指南针时也有效 |
| `WalkDirection` | 一个步态周期内手机指向的平均值，识别换握 |
| `GripAngle` | 手机指向和行进方向之间的夹角，从“看屏幕”的姿态和步伐加速度轴学习 |
| `StepDirection` + `GripRelock` | 只用加速度判断行进方向（水平加速度主轴 + 倒立摆相位分前后），握法突然变了（换手、放口袋）时重新锁定握持角 |
| `HeadingWatch` | 与 GNSS 航向或指南针持续大幅不一致时，一次性修正航向 |
| `PdrEkf`（`WayFusion.kt`） | 位置、航向偏差和步长比例的扩展卡尔曼滤波，融合 GPS |
| `WayStepFill` | 系统计步器漏步或停止时，从竖直加速度里自己检测步伐 |
| `WayMatch` | 返回时按路口序列匹配来路 |
| 直接回起点模式 | 返回时故意不走原路，不强行拉回路线，直接指向起点；重新走回原路后自动恢复 |
| Root 增强模式（可选） | 已 Root 设备上关闭 Wi‑Fi 扫描限速、采集 Wi‑Fi 指纹作室内闭环锚点、完整 GNSS 跟踪、息屏保活；无 Root 或关闭时行为不变（`RootHelper` / `WifiFingerprint`） |
| 温控智能充电（可选） | 按电池温度与夜间静置场景暂停/限充，闹钟前补电；Root 写 sysfs，无 Root 只读（`ChargePolicy` / `SysfsChargingController`） |
| 信号热力图 | 室内 PDR 采样 Wi‑Fi / 蜂窝，IDW 二维热力图、筛选与导出（`SignalHeatmapGrid`） |

**停车自动记位**（默认关闭，在“设置”或原路找回首页打开）：开车后步行离开时自动开始记录，再次开车时自动结束并存入历史。
- 判断开车：连接了 Android Auto，或 GPS 速度持续超过 25 km/h；判断停车：开车之后出现连续步伐。逻辑在 `ParkDetector`，由常驻的 `MonitorService` 运行。
- 省电：平时只等“显著运动”传感器，动了才短暂打开 GPS；自动记录 5 分钟没走动就关闭 GPS，1 小时没走动就让传感器休眠。
- 需要“始终允许”定位、身体活动权限，并忽略电池优化。

有 GPS 时用 MapLibre（OpenFreeMap 底图）显示地图，没有时显示简图。

**3D 方向调试页**：行程进行中，原路找回页面右上角有一个 3D 图标，点它进入。页面显示：
- 手机的实时 3D 姿态；
- 推算行进、手机指向、加速度方向、GPS 航向、指南针五个方向；
- 近 2 分钟内各方向与 GPS 航向的偏差；
- 握持角、重锁次数等内部状态。

只在页面打开时计算，用来在实地排查方向问题。

## 构建

需要 JDK 17 或更高（推荐 21）和 Android SDK。

```bash
./gradlew :app:assembleDebug          # 调试包
./gradlew :app:testDebugUnitTest      # 单元测试
./gradlew :app:assembleRelease -PversionCode=2003 -PversionName=1.0.3
```

**签名**：正式包读取根目录的 `keystore.properties` 和 `release.jks`。这两个文件不在仓库里（见 `.gitignore`）。

**CI**：`.github/workflows/android.yml` 在每次推送到 `main` 时构建签名 APK，并发布为 GitHub Release。
- 需要在仓库 Secrets 里配置 `ANDROID_KEYSTORE_BASE64`、`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`。
- 版本号由提交数生成：`versionName = 1.0.<提交数>`，`versionCode = 2000 + 提交数`。本地打包测试时用同样的规则，否则之后 CI 的包会因为版本号更小而装不上。

应用内更新从 GitHub Release 下载新版本。

## 日志与回放测试

原路找回和加速测试会把原始传感器数据写到手机上，方便离线分析：

```
Android/data/com.lonny.sensorwidget/files/waylog/way-*.csv
Android/data/com.lonny.sensorwidget/files/accellog/accel-*.csv
```

日志的行格式见 `WayLog.kt` 和 `AccelLog.kt`。

回放测试（`*ReplayTest.kt`）读取这些日志，重跑算法并打印结果。没有设置环境变量时会自动跳过：

```bash
adb pull /sdcard/Android/data/com.lonny.sensorwidget/files/waylog/ logs/
WAYLOG=logs/way-xxx.csv ./gradlew :app:testDebugUnitTest --tests '*WayHeadingReplayTest' --rerun-tasks
```

- 输出在 `app/build/test-results/testDebugUnitTest/` 的 XML 里。
- Gradle 会缓存测试结果，所以换了日志要加 `--rerun-tasks`。
- 日志里有 GPS 坐标，不要提交到仓库。
