# Zebra Java 桥接服务

独立 HTTP 服务，使用本地 Zebra Link-OS SDK v2.15.5376，通过 TCP 访问已配置的 ZPL 打印机。本目录为独立 Java 项目，可单独构建、测试和部署，由 Go 网关通过 HTTP 调用。

## 环境和启动

需要 JDK 17+（包含 `java`、`javac` 和 `jar`）。本机已通过 JDK 17 编译及模拟设备测试；厂商文档使用 JDK 21，部署推荐使用 JDK 21，并对实际机型验证。

保留厂商 SDK 的完整 `lib` 目录。SDK 不复制进仓库，部署时需单独提供并遵守厂商许可。构建不需要 Maven 或联网下载依赖。

```bash
cd /home/zhanglei/project/nova/zebra-bridge
export ZEBRA_SDK_LIB='/path/to/PC/v2.15.5376/lib'
./build.sh
cp bridge.example.properties bridge.properties
```

将 `bridge.properties` 中 `printer.label-1.host` 的示例地址替换为实际打印机 IP；确认端口，通常为 9100。然后启动：

```bash
./run.sh
```

也可以传入配置文件的绝对路径：

```bash
./run.sh /etc/nova/zebra-bridge.properties
```

默认监听 `127.0.0.1:18080`，Ctrl+C 停止。通过管理页面修改打印机配置后即时生效；手工修改文件后需重启服务。`bridge.properties` 和 `build/` 已忽略，不应提交本地配置或构建产物。

## 接口

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| GET | `/health` | 服务存活检查，不检查打印机在线状态 |
| GET | `/printers/{id}/status` | 通过 SDK 实时查询打印机状态 |
| POST | `/printers/{id}/jobs` | 同步发送 ZPL，最多 1 MiB JSON 请求体 |

打印机 ID 必须在配置中声明。请求不能指定任意设备地址。

```bash
curl --fail-with-body http://127.0.0.1:18080/health
curl --fail-with-body http://127.0.0.1:18080/printers/label-1/status
curl --fail-with-body http://127.0.0.1:18080/printers/label-1/jobs \
  -H 'Content-Type: application/json' \
  --data '{"zpl":"^XA^FO30,30^A0N,30,30^FDNova Gateway Test^FS^XZ"}'
```

最后一条命令会实际打印，请仅向测试设备发送。打印请求只能包含字符串字段 `zpl`，内容必须以 `^XA` 开头、`^XZ` 结尾。UTF-8 字节发送，中文仍需设备字体和 ZPL 编码设置支持；边界校验不等于对所有 ZPL 命令做白名单检查，调用方必须可信。

打印成功响应：

```json
{"code":"ok","data":{"printerId":"label-1","state":"sent","completionConfirmed":false}}
```

`sent` 只表示 SDK 写入成功，不表示标签已实际输出。此接口同步执行，不是持久任务队列，没有历史查询、自动重试或幂等去重；请求断开或失败后不要自动重发，应先核对设备是否已经出标。同一已配置地址和端口的请求共用锁，忙碌时立即返回 409，不排队；同一设备应始终使用相同地址，避免 IP 与 DNS 别名绕过串行保护。

状态返回 `ready`、`paused`、`headOpen`、`paperOut`、`ribbonOut`、`headTooHot`、`receiveBufferFull`、`labelsRemainingInBatch`。状态是查询时的设备快照，不作为某一打印任务已完成的凭据。

错误响应统一为 `{"code":"...","message":"..."}`：

| HTTP 状态 | 含义 |
| --- | --- |
| 400 | JSON、字段类型或 ZPL 边界不合法 |
| 401 | Bearer token 缺失或错误 |
| 404 | 接口或打印机 ID 不存在 |
| 405 | 请求方法错误，`Allow` 表示支持的方法 |
| 409 | 打印机忙碌 |
| 413 | 请求超过 1 MiB |
| 415 | 需要 `application/json` |
| 502 | 设备访问失败；打印请求返回 `print_result_unknown`，可能已经部分发送 |

## 配置与部署

`printers` 使用逗号分隔多个 ID；每个 ID 配置 `printer.<id>.host` 和 `printer.<id>.port`。`printer.timeout-ms` 为 SDK 首次读取响应的等待时间，默认 5000 ms，范围 100–60000 ms；后续数据读取间隔为 200 ms。它不是端到端 HTTP 超时，TCP 建连和写入由 SDK 管理。Go 调用方应设置合理的 HTTP 超时，并将超时后的打印结果标记为未知。

可通过环境变量启用认证：

```bash
export ZEBRA_BRIDGE_TOKEN='<由部署环境注入的令牌>'
./run.sh
```

启用后包括健康检查在内的接口都需要 `Authorization: Bearer <令牌>`。绑定非回环地址必须设置令牌；跨主机部署还应使用受控网络和 HTTPS 反向代理。服务本身不提供 TLS 或跨域访问；内置同源配置管理页面。

部署时携带 `build/zebra-bridge.jar`、`run.sh`、独立配置和 SDK `lib` 目录，并保持脚本与 `build` 的相对目录结构。也可以直接运行：

```bash
java --add-modules jdk.httpserver \
  -cp '/opt/zebra-bridge/build/zebra-bridge.jar:/opt/zebra-sdk/lib/*' \
  com.nova.zebra.Main /etc/nova/zebra-bridge.properties
```

## 验证

```bash
./build.sh
python3 tests/smoke.py
```

测试启动真实 Java 服务、加载真实 SDK，并使用本地 TCP 模拟打印机，覆盖 HTTP 认证、参数校验、请求大小、ZPL 实际发送、SDK 状态解析、同设备并发拒绝及离线错误。测试进程自动退出并清理临时配置，不会连接实际打印机。

当前仅支持网口 ZPL；USB、CPCL、模板编辑、图片转换、持久任务记录及 Go 业务接入不在本版范围。真实机型、缺纸/开盖等故障、中文字体及实际出标效果仍需现场联调。

## 可视化配置管理

构建并启动新版服务后，打开 `http://127.0.0.1:18080/`。

- 查看、新增、编辑、移除打印机，配置 ID、主机地址及 TCP 端口。
- 调整设备响应等待时间，保存到启动时使用的配置文件并立即生效。
- 点击“查询状态”验证已保存设备连接，不会发送打印任务。
- 启用认证时先输入令牌并连接；令牌只保留在当前页面内存，不写入浏览器存储。
- 监听地址、端口仍为启动配置，页面仅展示；修改它们需要重启。

配置文件目录必须可写，保存采用同目录临时文件及原子替换。保存失败不会替换运行配置；设备正在执行请求时返回 409，可稍后重试。多页面通过 revision 检测冲突，避免覆盖其他页面的修改。手工修改配置文件会阻止页面保存，必须重启服务读取新文件，再刷新页面。保存会整理 properties 格式和注释，保留其他配置键。支持空设备列表和最多 128 台打印机。

管理 API：`GET /api/config` 读取配置；`PUT /api/config` 提交 `revision`、整数 `timeoutMs` 及 `printers: [{id, host, port}]`。监听参数不可通过此接口修改。静态页面公开加载，配置和设备 API 沿用 Bearer 认证，并拒绝携带其他来源 Origin 的请求。

## MQTT 接入 Nova（新增）

MQTT 3.1.1 使用 Eclipse Paho Java 1.2.5（EPL-2.0 / EDL-1.0）。首次运行 `./fetch-dependencies.sh` 下载固定版本并校验 SHA-256；部署需要携带项目 `lib` 目录。原厂 SDK 仍使用 `ZEBRA_SDK_LIB`。

在实际 `bridge.properties` 中加入示例文件末尾的 `mqtt.*` 配置，将 `mqtt.enabled=true`，设置 Broker 地址和唯一 client ID 后重启服务。用户名和密码分别通过 `ZEBRA_MQTT_USERNAME`、`ZEBRA_MQTT_PASSWORD` 注入。可使用 `ssl://host:8883` 和 JVM 默认信任库启用 TLS；不要跳过证书验证。当前 MQTT 设置在文件中管理，修改后重启；现有页面继续管理打印机并即时生效。

主题（默认前缀 `nova/zebra`）：

| 主题 | 方向 | 保留消息 |
| --- | --- | --- |
| `nova/zebra/bridge/availability` | 桥接服务发布 JSON：{"online":true/false}，含遗嘱 | 是 |
| `nova/zebra/label-1/status` | 状态发布，QoS 1 | 否 |
| `nova/zebra/label-1/command` | 打印命令订阅，QoS 1 | 必须关闭 |
| `nova/zebra/label-1/result` | 执行结果发布，QoS 1 | 否 |

状态包含原有状态字段和 `online`、`valid`、`collectedAt`（Unix 毫秒）。设备查询失败时发布 `online=false, valid=false, ready=false`，其他故障字段不发布，不代表已经恢复。网关应同时判断 online/valid，并对 collectedAt 做过期判断；服务掉线后不会有新设备状态，应结合 availability 和超时判定失联。发布周期为一轮处理结束后的间隔，设备查询和打印较慢时周期会延长。

打印命令 JSON（以下 expiresAt 是示意，调用前需替换为未来的 Unix 毫秒时间）：

```json
{"jobId":"order-001-label-01","zpl":"^XA^FO30,30^A0N,30,30^FDNova Test^FS^XZ","expiresAt":4102444800000}
```

字段必须恰好为 jobId、zpl、expiresAt；最大报文 64 KiB。ID 使用字母、数字、短横线和下划线，长度不超过 64。无效报文不执行且不回传结果。命令主题中的设备 ID 决定目标设备。生产环境应使用短有效期，不使用示例中的长有效期。

结果字段为 jobId、printerId、state、completionConfirmed=false、updatedAt。state 为 sent（SDK 写入成功）、rejected（已过期或无设备）、unknown（发送异常或崩溃时结果不确定）。不提供实际出标完成确认。

任务按打印机 ID 和 jobId 去重，原文重复任务回传既有结果，不重打；同一任务号不同内容忽略。日志持久化于配置文件相邻的 runtime/jobs，日志目录有进程锁，不可多实例共享。pending 在重启后恢复并再次校验有效期，sending 恢复为 unknown，绝不自动重打。原子替换并对文件执行 force 后才发送；断电、损坏磁盘等仍需运维核对。最多保留 10000 个任务，达到上限拒绝新任务；不得随意删除日志，否则旧任务号会失去去重保护。未成功回传的结果会在恢复连接后补发；下游也须按 jobId 去重结果。

使用 clean session：桥接离线期间 Broker 不保存新的命令，调用方应等待桥接在线后重发相同 jobId。禁止使用 retained 命令；MQTT 3.1.1 无法识别在线转发时的原始 retain 标志，因此还应使用 Broker ACL/策略禁止对命令主题发布保留消息。MQTT 接收成功并不等于打印完成，必须等待匹配 jobId 的执行结果。

### Nova 界面配置参考

网关代码未修改。创建 MQTT 设备，连接同一 Broker，订阅 `nova/zebra/label-1/status`，负载格式选择 JSON。只读测点用顶层路径 online、valid、ready、paperOut、ribbonOut、headOpen、paused 等，类型为 bool；collectedAt 用 int64。结果消息可增加订阅 `nova/zebra/label-1/result`，映射 jobId、state 为 string，updatedAt 为 int64。

控制写入主题使用 `nova/zebra/label-1/command`，三个写入字段路径分别为 jobId（string）、zpl（string）、expiresAt（int64）。必须使用同一消息内的组合写入，一次提交完整 JSON；不能将三个字段分别发布。网关已存在组合 MQTT 报文能力，但具体界面的组合操作和动态任务号/有效期生成需在你运行的版本现场核对，不能把单测点写入当作完整任务控制。若界面没有完整组合操作，可先用 MQTT 客户端验证链路，暂不接自动调度。

### MQTT 测试

`tests/mqtt-smoke.py` 使用本地 amqtt Broker 和 Paho Python 测试客户端，依赖 amqtt、paho-mqtt。请在独立 Python 虚拟环境安装，然后设置 ZEBRA_SDK_LIB 并运行该脚本。生产不依赖这些 Python 包。

### MQTT 页面配置

首页新增 MQTT 连接配置区域，可设置开关、Broker 地址、客户端 ID、主题前缀和采集间隔。点击“保存 MQTT 配置（需重启）”后写入现有配置文件，重启 Java 服务生效；不会把“保存成功”显示为 Broker 连接成功。用户名、密码仍使用环境变量注入，本版页面不编辑凭据。配置接口沿用认证、参数校验和 revision 冲突保护。
