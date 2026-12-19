# 原材料采购与到货跟踪 V1 开发任务

以下任务来自[采购正式规格](../../specs/0002-purchase-and-receiving.md)，并发布为[规格 Issue #11](https://github.com/goudan789/plc_control/issues/11)的子任务。每份任务单包含可独立验收的交付场景、数据与接口、测试标准和前置任务。开发进度以对应的 GitHub Issue 为准。

| 任务 | 本地任务单 | GitHub Issue | 前置任务 |
| --- | --- | --- | --- |
| 01 | [维护供应商档案](01-manage-suppliers.md) | [#12](https://github.com/goudan789/plc_control/issues/12) | 无 |
| 02 | [起草并提交采购计划](02-submit-purchase-plan.md) | [#13](https://github.com/goudan789/plc_control/issues/13) | 无 |
| 03 | [独立审核采购计划并处理重提](03-review-purchase-plan.md) | [#14](https://github.com/goudan789/plc_control/issues/14) | 02 |
| 04 | [签合同并拆分或合并采购需求](04-sign-and-allocate-contract.md) | [#15](https://github.com/goudan789/plc_control/issues/15) | 01、03 |
| 05 | [登记分批到货并按实际分配](05-receive-and-distribute-batch.md) | [#16](https://github.com/goudan789/plc_control/issues/16) | 04 |
| 06 | [超量到货整批待采购确认](06-review-excess-receipt.md) | [#17](https://github.com/goudan789/plc_control/issues/17) | 05 |
| 07 | [处理退回批次并登记部分收货](07-return-part-of-receipt.md) | [#18](https://github.com/goudan789/plc_control/issues/18) | 06 |
| 08 | [短量结束合同并释放补购余量](08-close-short-contract.md) | [#19](https://github.com/goudan789/plc_control/issues/19) | 06 |
| 09 | [撤销整批并按原磅单更正](09-correct-posted-receipt.md) | [#20](https://github.com/goudan789/plc_control/issues/20) | 07、08 |

任务 01 和 02 可以先并行开展。每个收货任务单可使用一份满足其前置状态的测试合同或批次单独验收。全流程验收可从两张计划合签一份合同开始，依次核对分批分配、超量确认、部分退回、正式到货更正和短量结束后的补购余量。
