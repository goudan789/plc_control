# GitHub Issues

仓库为 `goudan789/plc_control`。需求规格、实现任务和任务讨论使用本仓库的 [GitHub Issues](https://github.com/goudan789/plc_control/issues)。从本地仓库操作时，先确认 `origin` 指向该仓库。

## 任务操作

- 发布规格或任务时创建 Issue。用 `gh issue create --title <标题> --body-file <文件>` 保留正文格式。
- 用 `gh issue view <编号> --json number,title,body,labels,comments` 读取任务，用 `gh issue list` 按状态和标签查询。
- 用 `gh issue edit <编号> --add-label <标签>` 或 `--remove-label <标签>` 更新分类。标签名称见 `triage-labels.md`。
- 在 Issue 中记录处理结果，再用 `gh issue close <编号>` 关闭。
- `gh` 不可用时，使用 GitHub Issues API 完成对应操作。访问路径以 `repos/goudan789/plc_control/issues` 为基础，认证沿用当前已授权的 GitHub 登录。

## 拆分任务与依赖

- 用 GitHub 子 Issue 把实现任务挂在需求 Issue 下。在支持的 `gh` 版本中，可在创建时传 `--parent <编号>`，或通过 `gh issue edit <父编号> --add-sub-issue <子编号>` 关联。
- 用 GitHub 原生依赖记录阻塞关系。支持时用 `gh issue edit <任务编号> --add-blocked-by <阻塞任务编号>`。无法建立原生关联时，在正文记录 `Part of #<编号>` 或 `Blocked by: #<编号>`。
- `/wayfinder` 将地图保存为带 `wayfinder:map` 标签的 Issue。用子 Issue 记录各任务及其阻塞关系，优先认领开放、未分配且无未关闭阻塞项的任务。处理完成后，在任务中记录结果并关闭，再把结果链接补到地图。

## Pull requests

**PRs as a request surface: no.**
