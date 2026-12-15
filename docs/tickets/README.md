# V1 开发任务

以下任务来自已确认的 [V1 正式规格](../specs/0001-workshop-monitoring.md)，发布为 [规格 Issue #1](https://github.com/goudan789/plc_control/issues/1) 的子任务。仓库任务单保存交付范围、接口和验收条件。开发进度及阻塞状态在对应的 GitHub Issue 中更新。

| 任务 | 仓库任务单 | GitHub Issue | 前置任务 |
| --- | --- | --- | --- |
| 01 | [登记工控机并看到首次上线](01-register-host.md) | [#2](https://github.com/goudan789/plc_control/issues/2) | 无 |
| 02 | [发现主机失联并确认恢复](02-host-offline-recovery.md) | [#3](https://github.com/goudan789/plc_control/issues/3) | 01 |
| 03 | [区分主机和采集程序失联](03-collector-offline.md) | [#4](https://github.com/goudan789/plc_control/issues/4) | 02 |
| 04 | [采集程序在线时发现业务数据停更](04-sampling-stall.md) | [#5](https://github.com/goudan789/plc_control/issues/5) | 03 |
| 05 | [进程重启或凭据轮换后恢复上报](05-restart-and-credentials.md) | [#6](https://github.com/goudan789/plc_control/issues/6) | 04 |
| 06 | [从告警建单并查回处理记录](06-create-work-order.md) | [#7](https://github.com/goudan789/plc_control/issues/7) | 02 |
| 07 | [计划停机暂停监控并重新观察](07-monitoring-pause.md) | [#8](https://github.com/goudan789/plc_control/issues/8) | 04、06 |
| 08 | [认领工单并在告警恢复后结单](08-claim-and-close.md) | [#9](https://github.com/goudan789/plc_control/issues/9) | 06 |
| 09 | [退回待认领并由另一人接手](09-release-and-reassign.md) | [#10](https://github.com/goudan789/plc_control/issues/10) | 08 |

九项完成后，用一台电脑走一次 V1 整体验收。停掉一个采集进程，平台定位失联。值班员建单，两名维修员同时认领。重启进程并确认告警恢复，由认领人填写结果并结单。最后从设备详情回查告警与工单历史。
