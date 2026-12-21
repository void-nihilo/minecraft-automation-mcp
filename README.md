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
- `minecraft-automation-mcp-permissions.properties`：测试权限开关（`allowTestFixtures`、`allowTestBlockWrites`），默认关闭，修改后即时生效。
- `minecraft-automation-mcp-background-start`：创建该空文件即可在 Windows 上启用后台无边框启动。

## MCP 工具

完整工具列表与参数定义见 [minecraft-automation-mcp-tools.json](forge-bridge/src/main/resources/minecraft-automation-mcp-tools.json)。

- **实例与世界**：连接与存档状态查询、方块读写/放置/拆除、重载数据包与 KubeJS、区块临时加载、生物群系/流浪商人设置
- **库存与流体**：Forge 容器与流体槽查询及搬运、ME 存储查询与批量收补料、主背包与 ME 互转
- **AE2 自动化**：工作台与 ME 自动合成、合成 CPU 管理、样板/催化剂编辑、库存输入总成/存储总线/发信器配置
- **GTCEu 机器**：配方查询、机器配置/朝向/盖板/维护仓设置、多方块图纸读取/建造/校验
- **其他**：FTB 任务查询与提交、树场与采收、测试夹具

## 许可协议

本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)（`LicenseRef-MITNC-1.0`）。
