# Minecraft Automation MCP

Minecraft 1.20.1 Forge 桥接模组，随游戏启动 **Streamable HTTP MCP** 服务，直接读写正在运行的单人世界状态。角色移动、视角与界面交互仍由玩家控制。

支持 AE2、GTCEu、FTB Quests、容器/流体转运以及世界状态查询（对应模组按需安装）。

## 安装与连接

构建需要 JDK 17：

```powershell
Push-Location .\forge-bridge
.\gradlew.bat build
Pop-Location
```

1. 将生成的 `forge-bridge/build/libs/minecraft-automation-mcp-bridge-0.1.0.jar` 放入 Forge 实例的 `mods/` 目录。
2. 启动游戏并进入单人存档。
3. 在 MCP 客户端中添加 Streamable HTTP 服务：

```toml
[mcp_servers.minecraft-automation-mcp]
url = "http://127.0.0.1:8765/mcp"
```

## 实例配置

配置文件位于实例的 `config/` 目录：

- `minecraft-automation-mcp-http.properties`：自定义监听端口，或配置本机 Tailscale IP / MagicDNS 与允许访问的客户端 Tailscale IP（默认仅允许本机连接，按 TCP 来源放行，无需令牌）。
- `minecraft-automation-mcp-permissions.properties` 控制测试夹具、测试方块、ME 输出测试和创造发放权限。各项默认关闭，修改后即时生效。
- `minecraft-automation-mcp-background-start`：创建该空文件即可在 Windows 上启用后台无边框启动。

## MCP 工具

### GTL 嵌入与仓室槽位

`get_gt_embeddings` 按维度批量读取 1 至 64 个 `targets`，每项含 `position`。按行返回机器、支持的物品、已用数量、容量和是否可取出。数量和容量以十进制字符串表示。

| 槽位 | 支持设备 | 规则 |
|---|---|---|
| `embedded` | 奥术星图、终焉曲折量子波动矩阵、宏原子谐振碎片剥离器、亚空间航道枢纽工业集群、太虚浊化阵 | 普通星阵计 1，压缩星阵计 1.024K。仅可增加，超额拒绝 |
| `heat` | 反熵冷凝中枢 | 一次安装 64 个相对论级热容 |
| `thread` / `concurrency` | Ω-天球分歧引擎 | 普通星阵 64 个、压缩星阵 1 个，可分别取回。额外线程和并发状态取自仓室 |
| `storage` | 太虚浊化阵 | 独立可取回槽，支持星阵及四种纳米蜂群 |

`embed_gt_items` 每次操作一个槽位。提供 `dimension`、`position`、`meNode`、`slot`、`item` 和读取所得的 `expectedBlock`、`expectedCount`。先用 `preview=true` 核对扣料，再以 `preview=false` 提交。指定整数 `amount` 追加实际物品，或指定字符串 `targetCount` 达到最终计数。两者仅选一个。可取回槽位使用较低的目标值退回 AE。多种物品变体用 `expectedSourceToken` 指定。提交后复查实际计数，超时先重读。

亚空间航道枢纽工业集群（Hub 和 Nexus）上限为 512。压缩星阵折合 1024，原生交互可能消耗整颗而只计入剩余容量。桥接拒绝这种超额消耗，请用普通星阵。

奥术星图以普通星阵补到满压缩概率时使用 `slot="embedded"`、`item="gtladditions:astral_array"`、`targetCount="42432"`。该值是成功率阈值，机器仍可继续嵌入。

### 其他工具

完整工具列表与参数定义见 [minecraft-automation-mcp-tools.json](forge-bridge/src/main/resources/minecraft-automation-mcp-tools.json)。

- **无线电网** `get_wireless_energy` 按需读取房主团队的精确储能和最近一轮设备统计（通常 20 刻）。按设备净流量分别汇总发电和消耗，未关联设备的收支不计入。坐标可能指向终端。数值以十进制字符串返回。`sampleTicks=0` 表示暂无设备数据。`limit` 控制每榜条数，默认 10，最大 100，设为 0 只查汇总。
- **MSPT 分析** 进入存档后，`get_game_status.mspt` 显示最近最多 100 个有效游戏刻的平均、中位、P95、峰值耗时及超过 50 ms 的次数。`analyze_mspt` 默认查询全局、各维度和最近一次采样。
  - `action=start` 从下一个完整游戏刻起统计方块实体，`ticks` 默认 100，可选 20–1200。采样期间重复启动会返回 `started=false` 并保留当前进度。
  - `action=status` 返回进度。完成后查看 `sample` 和 `topBlockEntities`，`limit` 默认 10，可选 1–100。每项含维度、坐标、方块 ID、调用次数、平均每游戏刻耗时和单次峰值。
  - 计时覆盖服务端标准方块实体 tick 路径，独立调度的网络和异步任务不计入单机排行。采样有额外开销。结果保留至下次采样、`action=clear` 或退出存档。
- **实例与世界**：连接与存档状态查询、方块读写/放置/拆除、重载数据包与 KubeJS、区块临时加载、生物群系/流浪商人设置
- **批量投掷** `drop_me_items` 从 `meNode` 向已加载的空气方块 `dimension`、`position` 投放 `item`。先用 `preview=true` 核对数量与组数，再用 `preview=false` 启动。单次最多 1M 件，`stacksPerTick` 默认 8，最高 32。多种同名物品用 `expectedSourceToken` 区分。
  - `get_me_drop_job` 查询本次存档会话的最近一次任务，传入 `jobId` 和 `cancel=true` 可停止后续投放。超时后先查进度，避免重复下单。退出存档后任务结束。
  - 投放点周围 4 格内有 256 个或更多掉落物实体时暂停，连续阻塞 600 刻后停止。逐组提取，生成失败时尝试退回。检查 `dropped` 和 `notReturned`，已投出的物品不会自动回收，投出数量也不代表机器已吸收的数量。
- **库存与流体**：Forge 容器与流体槽查询及搬运、ME 存储查询与批量收补料、主背包与 ME 互转
- **AE2 自动化**：工作台与 ME 自动合成、合成 CPU 管理、样板/催化剂编辑、库存输入总成/存储总线/发信器配置
- **无线 ME 网络** `wireless_me_network` 无参数列出可用网络。传入 `dimension` 和 `targets` 可查询最多 64 个仓室，每项填写 `position`，线缆部件可指定 `side`。
  - 设置 `action` 为 `connect` 或 `disconnect`，通过 `network` 指定网络名或 UUID，并在每项提供 `expectedBlock`。切换网络前先断开原网络。
  - `bound` 表示已保存绑定，`wireless` 表示存在无线链路，`connected` 表示已连通。批量操作后检查各项 `ok` 和失败数量。
- **样板总成配置** `me_pattern_buffer_settings` 支持同一维度内最多 64 台设备。每个目标只填 `position` 时读取该型号支持的配置。写入时同时填 `expectedBlock`。可在同一批里为各台分别指定不同设置。
  - `name` 传空字符串恢复默认名称。`priority` 为优先级，`hidden` 控制终端隐藏，`disableByproducts` 控制禁用副产物。
  - `sharedCircuit` 设置共享电路，-1 清空。`patternCircuit` 和 `skipExisting` 设置样板电路编辑器。显式传 `circuitAction` 为 `apply` 或 `clear` 才会批量写入或清除整台总成内的处理样板电路。
  - `patternSlot` 选择从 0 开始的可见样板槽，读取或设置该槽的 `cacheCount`（1～127）。
  - `refund` 为 true 时调用原生返还操作。共享物品、流体和各样板催化剂由 `get_me_catalysts` 与 `edit_me_catalysts` 管理。样板内容由 `get_me_pattern_provider` 与 `edit_me_provider_patterns` 管理。
  - `proxies` 列出镜像位置。设置 `proxy` 时提供镜像的 `position`、`expectedBlock` 和 `bind`。旧版镜像若无解除接口会拒绝解绑。
  - 超级总成支持 `forgeMode`、`forgeMultiplier`（1～30）和 `outputLimit`（1～4096）。库存型的同步偏移为 `syncOffset`，库存设置由 `edit_me_stocking_hatch` 管理。
  - `recipeControls` 为 true 时可用 `me_recipe_buffer` 分页查询配方，指定 `recipe` 查看输入备选和产物。写入需提供 `expectedBlock`。支持黑白名单、过滤规则、输入选择和主产物选择，序号从 0 开始，-1 恢复默认。
- **GTCEu 机器**：配方查询、机器配置/朝向/盖板/维护仓设置、多方块图纸读取/建造/校验
- **通用机器设置** `gt_machine_settings` 按机器能力识别配方模式和频率。只传 `dimension`、`position` 可查看当前设置。写入时加上查询返回的方块 ID 作为 `expectedBlock`，每次选择以下一种操作。
  - 单块放置、批量替换和搭建多方块时，支持的无线电网终端、无线能源仓、激光仓、无线能源接口及云端光学设备会自动绑定房主。已放置的设备用 `bindHost: true` 补绑，不覆盖已有归属。检查 `hostBinding.assigned` 和 `hostBinding.matchesHost`，自适应网络的频率和连通状态另查。
  - 空闲机器可用 `recipeType` 指定 `recipeTypes` 中的完整 ID，或用 `modeIndex` 指定从 0 开始的序号。
  - 用 `frequency` 改变频率，保留当前网络绑定。支持有符号 64 位十进制字符串，安全整数也可直接传数字。返回的频率为字符串。
  - 用 `networkSource` 指定已绑定仓或终端的 `dimension` 和 `position`，复制网络和频率。可同时指定 `frequency` 覆盖源频率。放置新仓后应回读 `bound` 和 `connected`，分别确认已绑定和已连通。
- **其他**：FTB 任务查询与提交、树场与采收、测试夹具

### 拆除与 AE2 回收

先用 `preview=true` 核对范围和数量，再用 `preview=false` 执行。用 `meNode` 指定目标网络。

- `dismantle_gt_multiblock` 按已成型的 GT 结构拆除，保留主机。先清空库存、流体和样板，核对共用结构。设 `keepHatches=true` 保留仓室，设为 `false` 连仓室一起拆。需要拆主机时另用下项。
- `break_blocks_to_me` 一次处理 1–128 个方块，逐个提供坐标和预期方块 ID。整批预检后按顺序拆除，检查 `broken` 与 `planned` 是否一致。
- `collect_drops_to_me` 按中心坐标和半径拾取立方体内的掉落物。可用 `items` 限定物品 ID，`limit` 限制实体数。出现 `truncated` 时可再次拾取。

拆除只回收新生成的物品。核对 `stored` 入网数与 `remaining` 留在地上的数量。若中途断网或方块变化，重新检查现场后再继续。

### AE2 只读合成预览

用 `preview_me_craft` 指定网络坐标、物品或流体和数量。流体输入为整数 B。预览只计算材料需求，即使材料齐全也不会提交订单。每个存档会话保留最近三份预览。

用返回的 `previewId` 调用 `get_me_craft_preview`，等到 `state=ready`。默认返回计划字节数、可用量、缺口、计划合成量及 GTL 合成轮数。可用 `view=missing` 单查缺口，或在 `ringAvailable=true` 时用 `view=ring` 查看合成环。按 `nextOffset` 翻页，合成环按原始行号分页，使用 `query` 过滤时即使本页为空也要检查下一页。

### AE2 合成明细

先用 `list_me_crafting_cpus` 查看任务，再用同一网络坐标调用 `get_me_crafting_details`。普通合成 CPU 和超限演算阵列都支持查询。仅有一笔运行中任务时可省略选择条件。多笔任务优先传 `ae2JobId`，也可传当前的 `cpuIndex`。任务变化后序号可能重新排列。

每行分别返回任务内可用量 `stored`、已发出等待回流量 `crafting` 和计划合成量 `pending`。流体按 B 返回。用 `filter` 选择 `all`、`stored`、`crafting`、`pending` 或 `withReasons`，用 `query` 搜索名称、ID 或 NBT。分页用 `offset` 和 `limit`，默认每页 100 条，最多 500 条。

`dispatchReasons` 显示 GTLCore 当前报告的调度原因，可能只是正常等待。没有记录原因时列表为空。查询某台机器的实际运行状态仍需读取对应控制器。

### 创造发放

`creative_give` 直接向指定 AE2 网络发放普通物品或流体。仅在用户明确授权后将实例权限文件中的 `allowCreativeGive` 设为 `true`，完成后恢复为 `false`。旧配置缺少此项时默认关闭。通过 `get_game_status` 核对权限、实例和存档。

传入当前 `instanceId`、`worldFolder`、网络节点的 `dimension` 和 `position`，按需指定 `side`。用 `kind=item` 或 `kind=fluid` 选择类型，`id` 填注册名，`amount` 填正整数，物品按个、流体按 mB 计。每次发放使用新的 UUID 作为 `requestId`。

先模拟网络能否完整接收，再执行发放。检查返回的 `accepted` 和 `complete`。超时后先查库存，原样重试沿用同一编号。去重记录只保留在当前存档会话的有限缓存中。

### GTL 虚拟原料供应机

从同一在线 ME 网络用 `from_me` 投入尚未供应的原料。先用 `get_me_item` 或 `get_me_fluid` 取得来源变体的 `meToken`，传给 `expectedSourceToken`。

- `transfer_me_item` 向空槽 0 投入 1 件实体物品。
- `transfer_me_fluid` 向空罐投入 1 B 无标签流体，参数 `amount` 填 1000。

供应机会消耗原料并清空入口。核对 `virtualSupplied`、`intakeEmpty` 和 `balanceVerified`，再用 `get_me_item` 查询 `gtlcore:virtual_ingredient` 的对应变体。批量 ME 转运沿用上述规则。普通容器之间的转运不支持以供应机为目标。

若超时或封存状态不明，先查网络中的虚拟变体、实体库存和机器入口。机器可能自行退回封存失败的流体，请勿直接补料或重复退款。

### 可配置维护仓

`configure_gt_maintenance` 只传维度和坐标列表时会返回各仓的主机、倍率和倍率范围。重力仓还会返回 `gravity`。写入时可指定 0 到 100 的整数，零重力用 0，强重力用 100。省略该参数会保留原重力。

可同时设置倍率、安装主机和调整重力。指定重力时，整批目标都必须是可配置重力仓，否则会在写入前拒绝请求。

## 许可协议

本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)（`LicenseRef-MITNC-1.0`）。
