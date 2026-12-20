import type { ReceiptStatus } from '@/service/api/purchase';

export const receiptStatusLabels: Record<ReceiptStatus, string> = {
  DRAFT: '草稿',
  PENDING_REVIEW: '待采购确认',
  NEEDS_ACTION: '待处理',
  POSTED: '正式到货',
  RETURNED: '已退回'
};
