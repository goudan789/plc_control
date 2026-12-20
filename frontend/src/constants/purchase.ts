import type { PurchaseContractStatus, ReceiptStatus } from '@/service/api/purchase';

export const contractStatusLabels: Record<PurchaseContractStatus, string> = {
  DRAFT: '草稿',
  ACTIVE: '执行中',
  CLOSED: '已结束'
};

export const receiptStatusLabels: Record<ReceiptStatus, string> = {
  DRAFT: '草稿',
  PENDING_REVIEW: '待采购确认',
  NEEDS_ACTION: '待处理',
  POSTED: '正式到货',
  PENDING_CORRECTION: '待更正',
  RETURNED: '已退回'
};
