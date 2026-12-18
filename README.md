# 车间工控机与采集程序监控运维平台

车间数据停止更新时，值班人员可以查看工控机、采集程序和数据上报状态，跟进告警处理与维修工单。

第一版以一台工控机和两个采集程序为演示范围。通过在本机启停程序和暂停数据上报，可以验证主机失联、程序失联、业务数据停更，以及告警恢复后的工单结单流程。

任务 01 至 06 已实现工控机及采集程序登记、首次上线、独立心跳、失联告警及恢复观察。设备详情同时展示程序心跳、实时采样进度和告警记录。开发和验收以 [V1 正式规格](docs/specs/0001-workshop-monitoring.md) 为准。业务讨论见[项目设计](项目设计.md)。

[V1 开发任务](docs/tickets/README.md)列出了任务文档、对应的 GitHub Issue 和前置关系。

## 在 Windows 本机运行

使用 Java 17、Maven 3.9 和 MySQL Server 8.0。前端采用 Naive UI，用 Node 24 和 pnpm 11.25.0 构建。[SoybeanAdmin v2.3.1](https://github.com/soybeanjs/soybean-admin/releases/tag/v2.3.1) · [模板许可证](frontend/LICENSE)。以下命令在项目根目录的 PowerShell 中执行，要求 `mysql.exe` 和 `mysqld.exe` 位于同一个 MySQL 安装目录，且能通过 PATH 找到 `mysql.exe`。

### 1. 启动数据库并打包

```powershell
Set-Location frontend
pnpm.cmd install --frozen-lockfile --ignore-scripts
pnpm.cmd build
Set-Location ..
. .\scripts\local-mysql.ps1
mvn.cmd clean package
```

Spring Boot 把 `frontend/dist` 打包为静态页面。开发前端时，也可在 Spring Boot 运行于 8080 端口后，在 `frontend` 目录执行 `pnpm.cmd dev`，从 9527 端口访问开发页面。开发请求通过 Vite 转发到现有的 `/api/v1`。

脚本在本机回环地址的 13316 端口启动单独的 MySQL 实例，数据和随机凭据保存在已忽略的 `.local` 目录。应用使用 `plc_control`，HTTP 集成测试使用 `plc_control_test`。每次打开新的 PowerShell 运行平台或测试前，先执行上面的点调用以载入连接信息。使用自备数据库时，可预建同名的两个空库，设置 `MYSQL_PORT`、`MYSQL_USER` 和 `MYSQL_PASSWORD` 后直接打包。

### 2. 登录并登记

```powershell
$env:WORKSHOP_INITIAL_PASSWORD = Read-Host '设置首次登录密码' -MaskInput
java -jar target/workshop-0.1.0.jar
```

首次启动在空库创建演示账号 `admin`、`duty`、`repair1` 和 `repair2`，共用你输入的初始密码。后续启动使用已存密码。上述隐藏输入命令适用于 PowerShell 7。

打开 [工控机总览](http://127.0.0.1:8080/)，用 `admin` 登录。点击「登记工控机」，输入编码、名称和所属产线。确认登记后复制仅本次显示的上报凭据，保留详情窗口。

### 3. 启动主机监控

在项目目录另开一个 PowerShell 7 窗口，输入上一步复制的凭据。

```powershell
$env:INGEST_TOKEN = Read-Host '粘贴主机上报凭据' -MaskInput
java -jar target/workshop-0.1.0.jar monitor
```

首条心跳有效后，详情和总览显示「在线」及北京时间。监控进程每 5 秒上报，页面每 2 秒刷新。两个进程可分别用 Ctrl+C 停止。应用端口默认为 8080，调整端口时，在两个终端设置相同的 `PORT` 环境变量。

在监控进程窗口按 Ctrl+C 停止上报。最近有效心跳满 20 秒后，打开工控机详情中的活动告警，查看最后上报和发现时间。用同一凭据重新运行监控进程，详情依次显示恢复观察进度，第 3 次计入心跳后显示在线。打开已恢复记录可核对三次心跳和确认时间。

### 4. 验证两个采集程序

在主机详情中点「登记采集程序」，分别登记 A、B，分别保存各自的上报凭据。再开两个 PowerShell 窗口，分别用 A、B 的凭据执行上一步的 `monitor` 命令。三个进程每 5 秒独立上报，凭据决定它们在页面上对应的对象。

保持主机和 A 运行，在 B 的窗口按 Ctrl+C。约 20 秒后，主机详情中仅 B 显示失联，可以打开 B 的告警查看证据。也可以同时停止三路上报，观察主机失联和已超时程序的「待确认」。重新启动主机并完成恢复观察后，待确认程序有 20 秒重新上报。若只停主机，继续上报的程序仍显示在线。

### 5. 模拟业务数据停更

用采集程序的凭据运行 `java -jar target/workshop-0.1.0.jar monitor sampling`。确认详情显示「更新中」后，在该窗口输入 `freeze` 并回车，程序继续上报心跳和最后一个样本。也可以输入 `backfill` 模拟历史补传，两种操作都不会推进实时采样。距最后一次有效实时采样接收满 30 秒后，打开详情中的数据停更告警。输入 `live` 恢复实时采样，再查看告警中的恢复样本及平台接收时间。

### 6. 重启进程与轮换上报凭据

普通重启继续使用原凭据。进程建立新会话后，心跳和采样序号可以从 1 开始，平台继续按原设备档案保存历史。

凭据遗失时，使用管理员账号打开工控机详情，选择「轮换主机凭据」或对应采集程序的「轮换程序凭据」。确认轮换后复制新凭据。将对应终端的 `INGEST_TOKEN` 换成新凭据，再运行原来的监控命令。旧凭据和旧会话随轮换立即作废。原设备详情仍可查看最近有效心跳、采样和告警记录。

### 7. 从告警建立工单

用 `duty` 登录，在工控机详情展开一条活动或已恢复告警，点击「从告警建单」。可以填写最多 200 字的备注。提交后打开「待认领」工单，里面有原告警和建单记录。以后可以从原告警点「查看关联工单」，也可以在侧栏的「工单列表」按状态查找。同一条告警始终关联同一张工单。

结束演示后执行 `& .\scripts\local-mysql.ps1 -Stop` 关闭项目专用的 MySQL 实例。下次启动时会复用本地数据。
