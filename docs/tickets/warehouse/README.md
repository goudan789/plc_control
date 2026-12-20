# 原材料仓库管理 V1 开发任务

以下 12 个任务来自[仓库 V1 正式规格](../../specs/0003-raw-material-warehouse.md)，已发布为[规格 Issue #21](https://github.com/goudan789/plc_control/issues/21)的子任务。每个任务均包含可演示的页面操作、业务数据、接口及独立验收场景。实现进度以 GitHub Issue 为准。

| 任务 | 任务单 | GitHub Issue | 前置任务 |
| --- | --- | --- | --- |
| 01 | [采购入库](01-purchase-inbound.md) | [#22](https://github.com/goudan789/plc_control/issues/22) | 无 |
| 02 | [库位盘点与冻结](02-count-and-freeze-bin.md) | [#23](https://github.com/goudan789/plc_control/issues/23) | 01 |
| 03 | [盘点差异审核](03-review-stock-count-difference.md) | [#24](https://github.com/goudan789/plc_control/issues/24) | 02 |
| 04 | [库内移库](04-transfer-within-warehouse.md) | [#25](https://github.com/goudan789/plc_control/issues/25) | 02 |
| 05 | [期初库存](05-record-opening-stock.md) | [#26](https://github.com/goudan789/plc_control/issues/26) | 03、04 |
| 06 | [车间领料申请](06-request-production-material.md) | [#27](https://github.com/goudan789/plc_control/issues/27) | 01 |
| 07 | [按实际分批发料](07-issue-material-in-parts.md) | [#28](https://github.com/goudan789/plc_control/issues/28) | 02、06 |
| 08 | [停止待发余量](08-close-unissued-remainder.md) | [#29](https://github.com/goudan789/plc_control/issues/29) | 07 |
| 09 | [原发料退料](09-return-issued-material.md) | [#30](https://github.com/goudan789/plc_control/issues/30) | 07 |
| 10 | [采购入库录错后的仓库冲销](10-correct-warehouse-inbound.md) | [#31](https://github.com/goudan789/plc_control/issues/31) | 09 |
| 11 | [发料录错后的独立审核更正](11-review-issue-correction.md) | [#32](https://github.com/goudan789/plc_control/issues/32) | 08、09 |
| 12 | [正式到货更正联动](12-coordinate-receipt-correction.md) | [#33](https://github.com/goudan789/plc_control/issues/33) | 04、10 |

任务 01 完成后可并行展开库位盘点和车间领料申请。全流程验收可以从一张正式收货 35 吨的磅单开始，分两个库位入库，分批发料并退回部分实物，再登记移库和盘点差异。采购更正另外使用一张已入库并领用的磅单，检查更正准备、实物退回、入库冲销及新版本重新入库。
