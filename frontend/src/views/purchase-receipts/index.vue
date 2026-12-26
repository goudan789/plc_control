<script setup lang="ts">
import { computed, h, onUnmounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import Magnify from '~icons/mdi/magnify';
import Plus from '~icons/mdi/plus';
import { purchaseBuyer, purchaseReceiver } from '@/constants/access';
import { receiptStatusLabels as labels } from '@/constants/purchase';
import { createReceipt, fetchPurchaseContract, fetchPurchaseContracts, fetchReceipt, fetchReceipts, reverseReceipt, reviewReceipt, submitReceipt, updateReceipt } from '@/service/api/purchase';
import type { ContractDetail, ContractHeader, ReceiptDecision, ReceiptDetail, ReceiptFilters, ReceiptInput, ReceiptListItem, ReceiptOverage, ReceiptReviewInput, ReceiptStatus } from '@/service/api/purchase';
import { useAuthStore } from '@/store/modules/auth';
import DeliveryProgress from './components/delivery-progress.vue';
import WarehouseTrace from './components/warehouse-trace.vue';
import CorrectionPreparation from './components/correction-preparation.vue';
import type { ReceiptPreparationProgress } from '@/service/api/purchase';
import { formatReceiptQuantity } from './format-quantity';

type EditorLine = {
  contractLineId: string;
  weighedQuantity: string;
  acceptedQuantity: string;
  returnedQuantity: string;
  acceptedCoilCount: number | null;
  returnReason: string;
  amounts: Record<string, string>;
};

const path = '/purchase-receipts';
const route = useRoute();
const router = useRouter();
const auth = useAuthStore();
const canReceive = computed(() => auth.userInfo.roles.includes(purchaseReceiver));
const isBuyer = computed(() => auth.userInfo.roles.includes(purchaseBuyer));
const canReview = computed(() => isBuyer.value && detail.value?.status === 'PENDING_REVIEW');
const scope = computed(() => typeof route.query.contractId === 'string' ? route.query.contractId : undefined);
const scopeOverview = ref<ContractDetail>();
const scopeLoading = ref(false);
const scopeError = ref('');
let scopeRequest: AbortController | undefined;
const contractOptions = ref<ContractHeader[]>([]);
const contractOptionsLoading = ref(false);
const contractOptionsError = ref('');
let contractOptionsRequest: AbortController | undefined;
const selectableContracts = computed(() => {
  const options = new Map(contractOptions.value.map(item => [item.contractId, item]));
  if (scopeOverview.value) options.set(scopeOverview.value.contractId, scopeOverview.value);
  return [...options.values()].map(item => ({ value: item.contractId, label: item.number + ' · ' + item.supplierName }));
});
const selectedId = computed(() => typeof route.query.id === 'string' ? route.query.id : undefined);
const newReceipt = computed(() => route.query.new === '1' && Boolean(scope.value) && canReceive.value);
const drawer = computed(() => route.path === path && Boolean(selectedId.value || newReceipt.value));
const statuses = Object.entries(labels).map(([value, label]) => ({ value, label }));
const time = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'medium' });

const rows = ref<ReceiptListItem[]>([]);
const keyword = ref('');
const status = ref<ReceiptStatus | null>(null);
const page = ref(1);
const pageSize = 20;
const total = ref(0);
const listLoading = ref(false);
const listError = ref('');
let filters: ReceiptFilters = {};
let listRequest: AbortController | undefined;

const detail = ref<ReceiptDetail>();
const contract = ref<ContractDetail>();
const opening = ref(false);
const action = ref<'save' | 'submit' | 'reverse' | ReceiptDecision>();
const problem = ref('');
const notice = ref('');
const reviewReason = ref('');
const reverseForm = ref(false);
const reverseReason = ref('');
const correctionProgress = ref<ReceiptPreparationProgress>();
const preparing = ref(false);
const traceRefresh = ref(0);
const fields = ref<Record<string, string>>({});
const stale = ref(false);
const saved = ref('');
const form = ref({ deliveryNo: '', arrivedAt: '', lines: [] as EditorLine[] });
let detailRequest: AbortController | undefined;
let detailGeneration = 0;
let submission: { id: string; version: number; requestId: string } | undefined;
let reviewAttempt: (ReceiptReviewInput & { id: string }) | undefined;
let reverseAttempt: { id: string; version: number; reason: string; requestId: string } | undefined;
const reprocessing = computed(() => detail.value?.status === 'NEEDS_ACTION');
const correcting = computed(() => detail.value?.status === 'PENDING_CORRECTION');
const lockedSlip = computed(() => reprocessing.value || correcting.value);
const lastRejection = computed(() => {
  const event = detail.value?.history.at(-1);
  return event?.snapshot.review?.decision === 'REJECT' ? event : undefined;
});
const editable = computed(() => contract.value?.status === 'ACTIVE' && (correcting.value ? isBuyer.value
  : canReceive.value && (newReceipt.value || detail.value?.status === 'DRAFT' || reprocessing.value)));
const canPrepare = computed(() => isBuyer.value && contract.value?.status === 'ACTIVE' && detail.value?.status === 'POSTED');
const canReverse = computed(() => {
  if (!canPrepare.value || preparing.value) return false;
  const progress = correctionProgress.value;
  if (!progress) return true;
  return progress.confirmedInbounds === 0 && progress.remainingStock.length === 0
    && (progress.reversedInbounds === 0 || progress.preparation?.status === 'ACTIVE');
});

function showCorrectionProgress(value: ReceiptPreparationProgress | undefined) {
  if (correctionProgress.value && value) traceRefresh.value++;
  correctionProgress.value = value;
}
const dirty = computed(() => JSON.stringify(payload()) !== saved.value);
const lineLookup = computed(() => new Map(contract.value?.lines.map(line => [line.contractLineId, line])));
const remainingOptions = computed(() => (contract.value?.lines ?? []).flatMap((line, index) =>
  form.value.lines.some(current => current.contractLineId === line.contractLineId) ? [] :
    [{ value: line.contractLineId, label: (index + 1) + ' · ' + lineName(line.contractLineId) }]
));
const title = computed(() => detail.value ? '磅单 ' + detail.value.deliveryNo : newReceipt.value ? '登记到货' : '到货详情');
const columns = computed<DataTableColumns<ReceiptListItem>>(() => [
  { title: '磅单号', key: 'deliveryNo', minWidth: 155, render: row =>
    h(NButton, { text: true, type: 'primary',
      onClick: () => router.push({ path, query: { contractId: scope.value, view: route.query.view, id: row.receiptId } }) },
      () => row.deliveryNo) },
  ...(!scope.value ? [
    { title: '合同编号', key: 'contractNumber', minWidth: 145 },
    { title: '供应商', key: 'supplierName', minWidth: 150 }
  ] : []),
  { title: '到货时间', key: 'arrivedAt', width: 176, render: row => time.format(new Date(row.arrivedAt)) },
  { title: '过磅量', key: 'weighedQuantity', minWidth: 105, render: row => quantityCells(row, 'weighedQuantity') },
  { title: '接收量', key: 'acceptedQuantity', minWidth: 105, render: row => quantityCells(row, 'acceptedQuantity') },
  { title: '退回量', key: 'returnedQuantity', minWidth: 105, render: row => quantityCells(row, 'returnedQuantity') },
  {
    title: '实收卷数', key: 'acceptedCoilCount', minWidth: 110, render: row => {
      const counts = row.quantities.filter(item => item.acceptedCoilCount !== null);
      if (!counts.length) return '—';
      const known = counts.reduce((sum, item) => sum + (item.acceptedCoilCount ?? 0), 0);
      return formatReceiptQuantity(known) + ' 卷' + (row.quantities.every(item => item.coilCountComplete) ? '' : '（部分）');
    }
  },
  { title: '状态', key: 'status', width: 105, render: row =>
    h(NTag, { size: 'small', bordered: false, type: row.status === 'POSTED' ? 'success'
      : row.status === 'PENDING_REVIEW' ? 'warning'
        : row.status === 'NEEDS_ACTION' || row.status === 'PENDING_CORRECTION' ? 'error' : 'default' }, () => labels[row.status]) }
]);

function quantityCells(row: ReceiptListItem, field: 'weighedQuantity' | 'acceptedQuantity' | 'returnedQuantity') {
  if (!row.quantities.length) return '—';
  return row.quantities.map(item => h('span', { key: item.unit, class: 'block whitespace-nowrap tabular-nums' },
    formatReceiptQuantity(item[field]) + ' ' + item.unit));
}

function lineName(id: string) {
  const line = lineLookup.value.get(id);
  if (!line) return '合同明细';
  const spec = line.product.specification;
  return [line.product.materialName, spec.materialCode, spec.grade, spec.widthMm && '宽 ' + spec.widthMm,
    spec.thicknessMm && '厚 ' + spec.thicknessMm].filter(Boolean).join(' · ');
}

function overageName(overage: ReceiptOverage) {
  const line = lineName(overage.contractLineId);
  if (!overage.planLineId) return line;
  const part = detail.value?.lines.find(row => row.contractLineId === overage.contractLineId)
    ?.allocations.find(row => row.planLineId === overage.planLineId);
  return part ? part.planNumber + ' · 第 ' + part.planLinePosition + ' 行 · ' + part.department : line;
}

function historyLabel(entry: ReceiptDetail['history'][number], index: number) {
  if (entry.action === 'REVERSE') return '撤销整批入账';
  const decision = entry.snapshot.review?.decision;
  if (decision) {
    if (entry.snapshot.correction) return decision === 'ACCEPT' ? '采购确认更正入账' : '采购驳回更正';
    return decision === 'ACCEPT' ? '采购确认入账' : '采购驳回';
  }
  const status = entry.snapshot.receipt.status;
  if (entry.snapshot.correction) return '更正提交 · ' + labels[status];
  if (index > 0) {
    if (status === 'PENDING_REVIEW') return '重新提交 · 待采购确认';
    return status === 'RETURNED' ? '重新提交 · 整批退回' : '重新提交 · 正式到货';
  }
  if (status === 'PENDING_REVIEW') return '首次提交 · 待采购确认';
  return status === 'RETURNED' ? '提交到货 · 整批退回' : '提交到货';
}

function allocations(id: string) {
  return lineLookup.value.get(id)?.allocations ?? [];
}

function unit(id: string) {
  return lineLookup.value.get(id)?.product.specification.unit ?? '';
}

function decimal(value: string) {
  const normalized = value.trim();
  if (!/^\d{1,12}(\.\d{1,3})?$/.test(normalized)) return null;
  const [whole, fraction = ''] = normalized.split('.');
  return BigInt(whole) * 1000n + BigInt(fraction.padEnd(3, '0'));
}

function difference(line: EditorLine) {
  const accepted = decimal(line.acceptedQuantity);
  const assigned = Object.values(line.amounts).filter(value => value.trim() !== '').map(decimal);
  if (accepted === null || assigned.some(value => value === null)) return null;
  return assigned.reduce<bigint>((remaining, value) => remaining - (value ?? 0n), accepted);
}

function displayAmount(value: bigint) {
  const absolute = value < 0n ? -value : value;
  return (absolute / 1000n).toString() + '.' + (absolute % 1000n).toString().padStart(3, '0');
}

function payload(): ReceiptInput {
  const arrivedAt = new Date(form.value.arrivedAt);
  const unchangedTime = detail.value && form.value.arrivedAt === localTime(new Date(detail.value.arrivedAt));
  return {
    deliveryNo: form.value.deliveryNo.trim(),
    arrivedAt: unchangedTime && detail.value ? detail.value.arrivedAt : Number.isNaN(arrivedAt.getTime()) ? '' : arrivedAt.toISOString(),
    lines: form.value.lines.map(line => ({
      contractLineId: line.contractLineId,
      weighedQuantity: line.weighedQuantity.trim(),
      acceptedQuantity: line.acceptedQuantity.trim(),
      returnedQuantity: line.returnedQuantity.trim(),
      acceptedCoilCount: line.acceptedCoilCount,
      returnReason: line.returnReason.trim() || null,
      allocations: allocations(line.contractLineId).flatMap(part => {
        const amount = line.amounts[part.planLineId]?.trim();
        return amount && decimal(amount) !== 0n ? [{ planLineId: part.planLineId, quantity: amount }] : [];
      })
    }))
  };
}

function localTime(value: Date) {
  const local = new Date(value.getTime() - value.getTimezoneOffset() * 60000);
  return local.toISOString().slice(0, 23);
}

function addLine(contractLineId: string) {
  form.value.lines.push({ contractLineId, weighedQuantity: '', acceptedQuantity: '', returnedQuantity: '0',
    acceptedCoilCount: null, returnReason: '', amounts: {} });
}

function setDetail(receipt: ReceiptDetail) {
  detail.value = receipt;
  form.value = {
    deliveryNo: receipt.deliveryNo, arrivedAt: localTime(new Date(receipt.arrivedAt)),
    lines: receipt.lines.map(line => ({
      ...line, acceptedCoilCount: line.acceptedCoilCount ?? null, returnReason: line.returnReason ?? '',
      amounts: Object.fromEntries(line.allocations.map(part => [part.planLineId, part.quantity]))
    }))
  };
  saved.value = JSON.stringify(payload());
}

async function loadList() {
  listRequest?.abort();
  const request = new AbortController();
  listRequest = request;
  listLoading.value = true;
  listError.value = '';
  const result = await fetchReceipts({ ...filters, contractId: scope.value, page: page.value, size: pageSize }, request.signal);
  if (request.signal.aborted) return;
  listLoading.value = false;
  if (result.error) {
    listError.value = result.error.response?.data?.message || '读取到货记录失败，请重试。';
    return;
  }
  rows.value = result.data.items;
  total.value = result.data.total;
}

function search() {
  filters = { keyword: keyword.value.trim() || undefined, status: status.value ?? undefined };
  page.value = 1;
  void loadList();
}

async function searchContracts(value: string, selectDefault = false) {
  contractOptionsRequest?.abort();
  const request = new AbortController();
  contractOptionsRequest = request;
  contractOptionsLoading.value = true;
  contractOptionsError.value = '';
  const keyword = value.trim() || undefined;
  const [active, closed] = await Promise.all([
    fetchPurchaseContracts({ status: 'ACTIVE', page: 1, size: 20, keyword }, request.signal),
    fetchPurchaseContracts({ status: 'CLOSED', page: 1, size: 20, keyword }, request.signal)
  ]);
  if (request.signal.aborted) return;
  contractOptionsLoading.value = false;
  contractOptions.value = [...(active.data?.items ?? []), ...(closed.data?.items ?? [])];
  if (active.error || closed.error) contractOptionsError.value = '部分合同读取失败，可重新搜索。';
  const first = contractOptions.value[0];
  if (selectDefault && first && route.path === path && !scope.value && !selectedId.value && route.query.view !== 'all') {
    void router.replace({ path, query: { contractId: first.contractId } });
  }
}

function chooseContract(id: string | null) {
  keyword.value = '';
  status.value = null;
  filters = {};
  void router.push({ path, query: id ? { contractId: id } : { view: 'all' } });
}

async function refreshOverview() {
  scopeRequest?.abort();
  const id = scope.value;
  scopeError.value = '';
  if (scopeOverview.value?.contractId !== id || route.path !== path) scopeOverview.value = undefined;
  if (route.path !== path || !id) {
    scopeLoading.value = false;
    return;
  }
  const request = new AbortController();
  scopeRequest = request;
  scopeLoading.value = true;
  const result = await fetchPurchaseContract(id, request.signal);
  if (request.signal.aborted) return;
  scopeLoading.value = false;
  if (result.error) scopeError.value = result.error.response?.data?.message || '读取合同到货进度失败。';
  else scopeOverview.value = result.data;
}

function refreshProgressAndList() {
  if (route.path !== path) return;
  void refreshOverview();
  void loadList();
}

async function loadDetail(id: string | undefined, contractId: string | undefined) {
  detailRequest?.abort();
  detailGeneration++;
  detail.value = contract.value = undefined;
  opening.value = Boolean(id || contractId);
  action.value = undefined;
  submission = undefined;
  reviewAttempt = undefined;
  reviewReason.value = '';
  correctionProgress.value = undefined;
  preparing.value = false;
  reverseAttempt = undefined;
  reverseForm.value = false;
  reverseReason.value = '';
  stale.value = false;
  problem.value = notice.value = '';
  fields.value = {};
  if (!id && !contractId) return;
  const request = new AbortController();
  detailRequest = request;
  let receipt: ReceiptDetail | undefined;
  if (id) {
    const result = await fetchReceipt(id, request.signal);
    if (request.signal.aborted) return;
    if (result.error) {
      problem.value = result.error.response?.data?.message || '读取到货详情失败。';
      opening.value = false;
      return;
    }
    receipt = result.data;
  }
  const source = receipt?.contractId ?? contractId;
  if (!source) return;
  const result = await fetchPurchaseContract(source, request.signal);
  if (request.signal.aborted) return;
  opening.value = false;
  if (result.error) {
    problem.value = result.error.response?.data?.message || '读取采购合同失败。';
    return;
  }
  contract.value = result.data;
  if (receipt) {
    setDetail(receipt);
  } else if (contract.value.status !== 'ACTIVE') {
    problem.value = '请选择执行中的采购合同登记到货。';
  } else {
    form.value = { deliveryNo: '', arrivedAt: localTime(new Date()), lines: [] };
    if (contract.value.lines.length === 1) addLine(contract.value.lines[0].contractLineId);
  }
}

function close() {
  void router.replace({ path, query: { contractId: scope.value, view: route.query.view } });
}

function reload() {
  void loadDetail(selectedId.value, newReceipt.value ? scope.value : undefined);
}

function receiptStateChanged(code?: string) {
  return code === 'PURCHASE_RECEIPT_STATE_CONFLICT' || code === 'PURCHASE_CONTRACT_STATE_CONFLICT';
}

async function save() {
  if (!editable.value || !contract.value || action.value) return;
  const generation = detailGeneration;
  const current = detail.value;
  const source = contract.value.contractId;
  const data = payload();
  action.value = 'save';
  problem.value = notice.value = '';
  fields.value = {};
  const result = current ? await updateReceipt(current.receiptId, { ...data, version: current.version }) : await createReceipt(source, data);
  if (generation !== detailGeneration) return;
  action.value = undefined;
  if (result.error) {
    const error = result.error.response?.data;
    problem.value = error?.message || '保存结果未确认，可按磅单号查询。';
    fields.value = error?.fields ?? {};
    stale.value = receiptStateChanged(error?.code);
    return;
  }
  setDetail(result.data);
  submission = undefined;
  notice.value = result.data.status === 'PENDING_CORRECTION' ? '更正已保存'
    : result.data.status === 'NEEDS_ACTION' ? '处理结果已保存' : '到货草稿已保存';
  if (!current) await router.replace({ path, query: { contractId: scope.value, id: result.data.receiptId } });
  if (generation === detailGeneration) void loadList();
}

async function submit() {
  const current = detail.value;
  if (!current || !editable.value || dirty.value || action.value) return;
  const generation = detailGeneration;
  if (submission?.id !== current.receiptId || submission.version !== current.version) {
    submission = { id: current.receiptId, version: current.version, requestId: crypto.randomUUID() };
  }
  action.value = 'submit';
  problem.value = notice.value = '';
  fields.value = {};
  const result = await submitReceipt(current.receiptId, { version: submission.version, requestId: submission.requestId });
  if (generation !== detailGeneration) return;
  action.value = undefined;
  if (result.error) {
    const error = result.error.response?.data;
    problem.value = error?.message || '提交结果未确认，可以重试。';
    fields.value = error?.fields ?? {};
    stale.value = receiptStateChanged(error?.code);
    return;
  }
  setDetail(result.data);
  if (current.status === 'PENDING_CORRECTION') {
    notice.value = result.data.status === 'POSTED' ? '更正已计入正式到货'
      : result.data.status === 'PENDING_REVIEW' ? '更正批次已提交采购确认' : '更正已登记整批退回';
  } else {
    notice.value = result.data.status === 'PENDING_REVIEW' ? '整批已提交采购确认'
      : result.data.status === 'POSTED' ? '已计入正式到货' : '已登记整批退回';
  }
  refreshProgressAndList();
}

async function review(decision: ReceiptDecision) {
  const receipt = detail.value;
  const pending = receipt?.pendingReview;
  const reason = reviewReason.value.trim();
  if (!receipt || !pending || !canReview.value || !reason || stale.value || action.value) return;
  const generation = detailGeneration;
  if (!reviewAttempt || reviewAttempt.id !== receipt.receiptId || reviewAttempt.version !== receipt.version
    || reviewAttempt.contractVersion !== pending.contractVersion || reviewAttempt.decision !== decision || reviewAttempt.reason !== reason) {
    reviewAttempt = { id: receipt.receiptId, version: receipt.version, contractVersion: pending.contractVersion,
      decision, reason, requestId: crypto.randomUUID() };
  }
  const { id, ...payload } = reviewAttempt;
  action.value = decision;
  notice.value = problem.value = '';
  fields.value = {};
  const result = await reviewReceipt(id, payload);
  if (generation !== detailGeneration) return;
  action.value = undefined;
  if (result.error) {
    const error = result.error.response?.data;
    problem.value = error?.message || '审核结果未确认，可以重试。';
    fields.value = error?.fields ?? {};
    stale.value = receiptStateChanged(error?.code) || error?.code === 'PURCHASE_RECEIPT_CONTRACT_CHANGED';
    return;
  }
  setDetail(result.data);
  notice.value = decision === 'ACCEPT' ? '整批已计入正式到货'
    : result.data.status === 'PENDING_CORRECTION' ? '已驳回，整批待更正' : '已驳回，整批待处理';
  refreshProgressAndList();
}

async function reverse() {
  const current = detail.value;
  const reason = reverseReason.value.trim();
  if (!current || !canReverse.value || !reason || stale.value || action.value) return;
  const generation = detailGeneration;
  const previous = reverseAttempt;
  const requestId = previous?.id === current.receiptId && previous.version === current.version && previous.reason === reason
    ? previous.requestId : crypto.randomUUID();
  reverseAttempt = { id: current.receiptId, version: current.version, reason, requestId };
  action.value = 'reverse';
  problem.value = notice.value = '';
  fields.value = {};
  const result = await reverseReceipt(current.receiptId, { version: current.version, reason, requestId });
  if (generation !== detailGeneration) return;
  action.value = undefined;
  if (result.error) {
    const error = result.error.response?.data;
    problem.value = error?.message || '撤销结果未确认，可以用原原因重试。';
    fields.value = error?.fields ?? {};
    stale.value = receiptStateChanged(error?.code);
    return;
  }
  await loadDetail(current.receiptId, undefined);
  if (detail.value?.receiptId === current.receiptId && correcting.value) notice.value = '已撤销整批入账';
  refreshProgressAndList();
}

watch([() => route.path, scope], ([current]) => {
  if (current !== path) {
    listRequest?.abort();
    return;
  }
  page.value = 1;
  void loadList();
}, { immediate: true });
watch([() => route.path, scope], refreshOverview, { immediate: true });
watch(() => route.path, current => {
  if (current === path) void searchContracts('', true);
  else contractOptionsRequest?.abort();
}, { immediate: true });
watch(() => [route.path, selectedId.value, newReceipt.value ? scope.value : undefined] as const, ([current, id, source]) => {
  if (current === path && id && id === detail.value?.receiptId && !opening.value) return;
  void loadDetail(current === path ? id : undefined, current === path ? source : undefined);
}, { immediate: true });
onUnmounted(() => {
  detailGeneration++;
  detailRequest?.abort();
  listRequest?.abort();
  scopeRequest?.abort();
  contractOptionsRequest?.abort();
});
</script>

<template>
  <section class="min-w-0">
    <header class="receipt-header">
      <h1>到货记录</h1>
      <NButton v-if="canReceive && scopeOverview?.status === 'ACTIVE'" type="primary"
        @click="router.push({ path, query: { contractId: scope, new: '1' } })">
        <template #icon><Plus aria-hidden="true" /></template>
        登记到货
      </NButton>
    </header>
    <div class="contract-toolbar">
      <label id="receipt-contract-label">采购合同</label>
      <NSelect id="receipt-contract-selector" :value="scope ?? null" :options="selectableContracts" :loading="contractOptionsLoading"
        class="contract-selector" filterable remote clearable placeholder="按合同编号或供应商搜索"
        aria-labelledby="receipt-contract-label" @search="searchContracts" @update:value="chooseContract" />
      <NButton v-if="scope" text type="primary" class="shrink-0" @click="chooseContract(null)">全部批次</NButton>
    </div>
    <NAlert v-if="contractOptionsError" type="warning" class="mb-12px">{{ contractOptionsError }}</NAlert>
    <NAlert v-if="scopeError" type="error" role="alert" class="mb-12px">{{ scopeError }}</NAlert>
    <DeliveryProgress v-if="scopeOverview" :contract="scopeOverview" class="mb-20px" />
    <NSkeleton v-else-if="scope && scopeLoading" height="232px" class="mb-20px rounded-8px" />
    <div v-else-if="!scope && route.query.view !== 'all' && !contractOptionsLoading && !selectableContracts.length && !contractOptionsError"
      class="receipt-empty">
      <div>
        <h2>暂无可跟踪到货的合同</h2>
        <p>采购合同生效后，这里会显示实收、待到和收货进度。</p>
      </div>
      <RouterLink to="/purchase-contracts">查看采购合同 ↗</RouterLink>
    </div>
    <section class="receipt-ledger bg-container" aria-labelledby="receipt-ledger-title">
      <header class="ledger-toolbar">
        <h2 id="receipt-ledger-title">到货明细</h2>
        <NForm class="ledger-filters" :show-feedback="false" @submit.prevent="search">
          <NInput v-model:value="keyword" size="small" clearable :placeholder="scope ? '搜索磅单号' : '磅单号、合同编号或供应商'"
            :input-props="{ id: 'receipt-keyword', 'aria-label': scope ? '搜索磅单号' : '搜索磅单号、合同编号或供应商' }">
            <template #prefix><Magnify aria-hidden="true" /></template>
          </NInput>
          <NSelect v-model:value="status" size="small" :options="statuses" clearable placeholder="全部状态" aria-label="批次状态" />
          <NButton size="small" secondary attr-type="submit">查询</NButton>
          <NButton size="small" quaternary @click="keyword = ''; status = null; search()">重置</NButton>
        </NForm>
      </header>
      <NAlert v-if="listError" type="error" role="alert" class="mx-16px mb-12px">{{ listError }}</NAlert>
      <NDataTable size="small" :bordered="false" :columns="columns" :data="rows" :loading="listLoading"
        :row-key="row => row.receiptId" :scroll-x="scope ? 870 : 1165">
        <template #empty><NEmpty :description="status || keyword ? '暂无匹配的到货批次' : '暂无到货批次'" /></template>
      </NDataTable>
      <footer class="ledger-footer">
        <span>共 {{ total }} 批</span>
        <NPagination :page="page" :page-size="pageSize" :item-count="total" :page-slot="5" @update:page="value => { page = value; loadList(); }" />
      </footer>
    </section>

    <NDrawer :show="drawer" :width="850" :style="{ maxWidth: '100vw' }"
      :mask-closable="!action" :close-on-esc="!action" @update:show="value => { if (!value && !action) close(); }">
      <NDrawerContent :title="title" :closable="!action">
        <NSpin v-if="opening" />
        <NAlert v-if="problem" type="error" role="alert" class="mb-12px">{{ problem }}</NAlert>
        <NAlert v-if="notice" :type="detail?.status === 'PENDING_REVIEW' ? 'info' : 'success'" role="status" class="mb-12px">{{ notice }}</NAlert>
        <NDescriptions v-if="contract && !opening" :column="1" label-placement="left" bordered class="mb-16px">
          <NDescriptionsItem label="采购合同">
            <RouterLink class="text-primary" :to="{ path: '/purchase-contracts', query: { id: contract.contractId } }">{{ contract.number }}</RouterLink>
          </NDescriptionsItem>
          <NDescriptionsItem label="供应商">{{ contract.supplierName }}</NDescriptionsItem>
          <NDescriptionsItem v-if="detail" label="状态">{{ labels[detail.status] }}</NDescriptionsItem>
          <NDescriptionsItem v-if="detail && !editable" label="到货时间">{{ time.format(new Date(detail.arrivedAt)) }}</NDescriptionsItem>
        </NDescriptions>
        <NAlert v-if="(reprocessing || correcting) && lastRejection" type="warning" class="mb-16px">
          <span class="font-600">采购驳回意见</span>
          <p>{{ lastRejection.snapshot.review?.reason }}</p>
        </NAlert>
        <NAlert v-if="correcting && detail?.lastReversal" type="warning" class="mb-16px">
          <span class="font-600">撤销原因</span>
          <p>{{ detail.lastReversal.reason }}</p>
          <p v-for="progress in detail.lastReversal.contractProgress" :key="progress.unit">
            撤销时合同正式到货 {{ progress.acceptedQuantity }} / {{ progress.signedQuantity }} {{ progress.unit }}
          </p>
        </NAlert>
        <section v-if="detail?.pendingReview && !opening" class="mb-16px" aria-label="超量核对">
          <h3 class="mb-8px font-600">超量核对</h3>
          <p class="mb-8px text-13px">采购确认前，整批接收量暂未计入正式到货。</p>
          <div v-if="detail.pendingReview.overages.length" class="overflow-x-auto">
            <NTable size="small" :single-line="false" class="min-w-610px">
              <thead><tr>
                <th scope="col">超量位置</th><th scope="col">签约</th><th scope="col">已收</th>
                <th scope="col">本批拟收</th><th scope="col">预计累计</th><th scope="col">超量</th>
              </tr></thead>
              <tbody>
                <tr v-for="row in detail.pendingReview.overages" :key="row.contractLineId + ':' + (row.planLineId ?? '')">
                  <th scope="row">
                    <span>{{ row.planLineId ? '计划分配' : '合同明细' }}</span>
                    <div class="text-13px">{{ overageName(row) }}</div>
                  </th>
                  <td>{{ row.signedQuantity }} {{ row.unit }}</td>
                  <td>{{ row.acceptedQuantity }} {{ row.unit }}</td>
                  <td>{{ row.proposedQuantity }} {{ row.unit }}</td>
                  <td>{{ row.projectedQuantity }} {{ row.unit }}</td>
                  <td class="font-600 text-warning">{{ row.excessQuantity }} {{ row.unit }}</td>
                </tr>
              </tbody>
            </NTable>
          </div>
          <p v-else>按当前累计已无超量，仍需处理这条待确认记录。</p>
        </section>

        <NForm v-if="editable && !opening" id="receipt-form" :disabled="Boolean(action)" @submit.prevent="save">
          <div class="grid gap-x-16px sm:grid-cols-2">
            <NFormItem label="磅单号" label-for="receipt-number" required :feedback="fields.deliveryNo" :validation-status="fields.deliveryNo ? 'error' : undefined">
              <NInput v-model:value="form.deliveryNo" :readonly="lockedSlip" :maxlength="64" :input-props="{ id: 'receipt-number' }" />
            </NFormItem>
            <NFormItem label="到货时间（本机时区）" label-for="receipt-time" required :feedback="fields.arrivedAt" :validation-status="fields.arrivedAt ? 'error' : undefined">
              <input id="receipt-time" v-model="form.arrivedAt" type="datetime-local" step="0.001" :disabled="Boolean(action)" :readonly="lockedSlip"
                class="h-34px w-full border border-solid border-gray-300 rounded-4px bg-transparent px-10px" />
            </NFormItem>
          </div>
          <NFormItem v-if="!reprocessing && remainingOptions.length" label="添加到货明细" :feedback="fields.lines" :validation-status="fields.lines ? 'error' : undefined">
            <NSelect :value="null" :options="remainingOptions" placeholder="选择本批到货的合同明细" @update:value="addLine" />
          </NFormItem>
          <NCard v-for="(line, i) in form.lines" :key="line.contractLineId" size="small" class="mb-12px" :title="lineName(line.contractLineId)">
            <template v-if="!reprocessing" #header-extra>
              <NButton text :disabled="Boolean(action)" @click="form.lines.splice(i, 1)">移除</NButton>
            </template>
            <div class="grid gap-x-12px sm:grid-cols-3">
              <NFormItem v-for="field in [{ key: 'weighedQuantity', label: '过磅量' }, { key: 'acceptedQuantity', label: '接收量' }, { key: 'returnedQuantity', label: '退回量' }] as const"
                :key="field.key" :label="field.label + '（' + unit(line.contractLineId) + '）'"
                :label-for="'receipt-' + field.key + '-' + i" :feedback="fields['lines[' + i + '].' + field.key]"
                :validation-status="fields['lines[' + i + '].' + field.key] ? 'error' : undefined">
                <NInput v-model:value="line[field.key]" :readonly="reprocessing && field.key === 'weighedQuantity'" :maxlength="16"
                  :input-props="{ id: 'receipt-' + field.key + '-' + i }" />
              </NFormItem>
            </div>
            <div class="grid gap-x-12px sm:grid-cols-2">
              <NFormItem label="实收卷数（选填）" :feedback="fields['lines[' + i + '].acceptedCoilCount']">
                <NInputNumber v-model:value="line.acceptedCoilCount" :min="0" :max="2147483647" :precision="0" class="w-full" />
              </NFormItem>
              <NFormItem v-if="(decimal(line.returnedQuantity) ?? 0n) > 0n || line.returnReason" label="退回原因"
                :label-for="'receipt-return-reason-' + i" :required="(decimal(line.returnedQuantity) ?? 0n) > 0n"
                :feedback="fields['lines[' + i + '].returnReason']"
                :validation-status="fields['lines[' + i + '].returnReason'] ? 'error' : undefined">
                <NInput v-model:value="line.returnReason" :maxlength="200" :input-props="{ id: 'receipt-return-reason-' + i }" />
              </NFormItem>
            </div>
            <div class="mb-10px flex flex-wrap justify-between gap-6px">
              <h3 class="font-600">计划实际分配</h3>
              <span v-if="difference(line) === null">请填写有效的接收量和分配量</span>
              <span v-else :class="{ 'text-warning': difference(line) !== 0n }">
                {{ (difference(line) ?? 0n) < 0n ? '多分配' : '未分配' }} {{ displayAmount(difference(line) ?? 0n) }} {{ unit(line.contractLineId) }}
              </span>
            </div>
            <div v-for="(part, j) in allocations(line.contractLineId)" :key="part.planLineId"
              class="grid items-center gap-x-12px sm:grid-cols-[1fr_175px]">
              <div>
                <span>{{ part.planNumber }} · 第 {{ part.planLinePosition }} 行 · {{ part.department }}</span>
                <p class="text-13px">签约分配 {{ part.quantity }} · 已收 {{ part.acceptedQuantity }} {{ unit(line.contractLineId) }}</p>
              </div>
              <NFormItem label="本批分配量" :label-for="'receipt-part-' + i + '-' + j">
                <NInput v-model:value="line.amounts[part.planLineId]" :maxlength="16" placeholder="空白表示零"
                  :input-props="{ id: 'receipt-part-' + i + '-' + j }" />
              </NFormItem>
            </div>
          </NCard>
        </NForm>

        <template v-else-if="detail && !opening">
          <NCard v-for="line in detail.lines" :key="line.contractLineId" size="small" class="mb-12px" :title="lineName(line.contractLineId)">
            <p>过磅 {{ line.weighedQuantity }} · {{ detail.status === 'POSTED' || detail.status === 'RETURNED' ? '接收' : '拟接收' }} {{ line.acceptedQuantity }} · 退回 {{ line.returnedQuantity }} {{ unit(line.contractLineId) }}</p>
            <p v-if="line.acceptedCoilCount !== null && line.acceptedCoilCount !== undefined" class="mt-6px">
              {{ detail.status === 'POSTED' ? '实收' : '登记卷数' }} {{ line.acceptedCoilCount }} 卷
            </p>
            <p v-if="line.returnReason" class="mt-6px">退回原因 {{ line.returnReason }}</p>
            <p v-if="detail.status === 'DRAFT'" class="mt-6px">接收与分配差额 {{ line.unallocatedQuantity }} {{ unit(line.contractLineId) }}</p>
            <ul class="mt-10px grid gap-6px">
              <li v-for="part in line.allocations" :key="part.planLineId">
                <RouterLink class="text-primary" :to="{ path: '/purchase-plans', query: { id: part.planId } }">{{ part.planNumber }}</RouterLink>
                · 第 {{ part.planLinePosition }} 行 · {{ part.department }} · {{ part.quantity }} {{ unit(line.contractLineId) }}
              </li>
            </ul>
          </NCard>
        </template>
        <CorrectionPreparation v-if="isBuyer && detail && !opening" :key="detail.receiptId"
          :receipt-id="detail.receiptId" :version="detail.version" :can-prepare="canPrepare" :disabled="Boolean(action)"
          @progress="showCorrectionProgress" @busy="preparing = $event" />
        <WarehouseTrace v-if="isBuyer && detail && !opening" :receipt-id="detail.receiptId" :receipt-version="detail.version" :refresh="traceRefresh" />
        <section v-if="detail?.history.length" class="mt-16px" aria-label="提交历史">
          <h3 class="mb-8px font-600">提交历史</h3>
          <ul class="grid gap-6px">
            <li v-for="(entry, index) in detail.history" :key="entry.resultVersion">
              {{ entry.actorName ?? entry.actorId }} · {{ time.format(new Date(entry.occurredAt)) }} · {{ historyLabel(entry, index) }}
              <p v-if="entry.snapshot.review?.reason">{{ entry.snapshot.review.reason }}</p>
              <p v-if="entry.snapshot.reversal?.reason">{{ entry.snapshot.reversal.reason }}</p>
              <details v-if="entry.action === 'REVERSE' || (entry.action === 'SUBMIT' && detail.history.length > 1)" class="mt-4px text-13px">
                <summary class="cursor-pointer">{{ entry.action === 'REVERSE' ? '撤销前入账明细' : '本次提交明细' }}</summary>
                <ul class="my-6px grid gap-6px pl-12px">
                  <li v-for="line in entry.snapshot.lines" :key="line.contractLineId">
                    <p>{{ lineName(line.contractLineId) }} · 过磅 {{ line.weighedQuantity }} · 本次接收申报 {{ line.acceptedQuantity }} · 退回 {{ line.returnedQuantity }} {{ unit(line.contractLineId) }}</p>
                    <p v-if="line.returnReason">退回原因 {{ line.returnReason }}</p>
                    <p v-for="part in line.allocations" :key="part.planLineId">
                      {{ part.planNumber }} · 第 {{ part.planLinePosition }} 行 · 分配 {{ part.quantity }} {{ unit(line.contractLineId) }}
                    </p>
                  </li>
                </ul>
              </details>
            </li>
          </ul>
        </section>
        <NFormItem v-if="canReverse && reverseForm && !opening" class="mt-16px" label="撤销原因" label-for="receipt-reverse-reason" required
          :feedback="fields.reason" :validation-status="fields.reason ? 'error' : undefined">
          <NInput v-model:value="reverseReason" type="textarea" :rows="2" :maxlength="200" :disabled="Boolean(action)"
            :input-props="{ id: 'receipt-reverse-reason' }" />
        </NFormItem>
        <NFormItem v-if="canReview && !opening" class="mt-16px" label="采购意见" label-for="receipt-review-reason" required
          :feedback="fields.reason" :validation-status="fields.reason ? 'error' : undefined">
          <NInput v-model:value="reviewReason" type="textarea" :rows="2" :maxlength="200" :disabled="Boolean(action)"
            :input-props="{ id: 'receipt-review-reason' }" />
        </NFormItem>
        <template #footer>
          <div class="flex flex-wrap items-center gap-8px">
            <NButton :disabled="Boolean(action)" @click="close">关闭</NButton>
            <NButton v-if="stale" @click="reload">重新载入</NButton>
            <NButton v-if="editable && !opening" attr-type="submit" form="receipt-form" :loading="action === 'save'" :disabled="Boolean(action) || stale">
              {{ correcting ? '保存更正' : reprocessing ? '保存处理结果' : '保存草稿' }}
            </NButton>
            <NPopconfirm v-if="editable && detail && !opening" positive-text="确认提交" negative-text="取消" @positive-click="submit">
              <template #trigger>
                <NButton type="primary" :loading="action === 'submit'" :disabled="dirty || Boolean(action) || stale">
                  {{ correcting ? '提交更正' : reprocessing ? '重新提交' : '提交到货' }}
                </NButton>
              </template>
              只将实际接收量计入正式到货。任一明细或计划分配超量时，整批交采购确认。
            </NPopconfirm>
            <NButton v-if="canReverse && !reverseForm" :disabled="Boolean(action)" @click="reverseForm = true">撤销整批入账</NButton>
            <NPopconfirm v-if="canReverse && reverseForm" positive-text="确认撤销" negative-text="取消" @positive-click="reverse">
              <template #trigger>
                <NButton type="warning" :loading="action === 'reverse'" :disabled="!reverseReason.trim() || Boolean(action) || stale">撤销入账</NButton>
              </template>
              撤销将从合同和相关采购计划扣回本批正式到货。可以按原磅单填报更正。
            </NPopconfirm>
            <template v-if="canReview && !opening">
              <NPopconfirm positive-text="确认驳回" negative-text="取消" @positive-click="review('REJECT')">
                <template #trigger>
                  <NButton type="error" secondary :loading="action === 'REJECT'" :disabled="!reviewReason.trim() || Boolean(action) || stale">驳回批次</NButton>
                </template>
                整批将转为{{ detail?.lastReversal ? '待更正' : '待处理' }}，正式累计保持原值。
              </NPopconfirm>
              <NPopconfirm positive-text="确认入账" negative-text="取消" @positive-click="review('ACCEPT')">
                <template #trigger>
                  <NButton type="primary" :loading="action === 'ACCEPT'" :disabled="!reviewReason.trim() || Boolean(action) || stale">整批确认入账</NButton>
                </template>
                将本批接收量和实际分配计入正式到货。
              </NPopconfirm>
            </template>
          </div>
        </template>
      </NDrawerContent>
    </NDrawer>
  </section>
</template>

<style scoped>
.receipt-header, .contract-toolbar, .ledger-toolbar, .ledger-footer, .receipt-empty {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
}

.receipt-header, .ledger-toolbar, .ledger-footer, .receipt-empty {
  justify-content: space-between;
}

.receipt-header { margin-bottom: 14px; }
.receipt-header h1 { font-size: 24px; font-weight: 700; }
.contract-toolbar { margin-bottom: 12px; }
.contract-toolbar label { font-size: 13px; font-weight: 600; }
.contract-selector { flex: 0 1 420px; min-width: 180px; }

.receipt-ledger {
  border: 1px solid rgb(128 146 163 / 26%);
  border-radius: 10px;
  overflow: hidden;
}

.ledger-toolbar, .ledger-footer { padding: 12px 16px; }
.ledger-toolbar h2 { font-size: 17px; font-weight: 650; }
.ledger-toolbar { border-bottom: 1px solid rgb(128 146 163 / 20%); }
.ledger-footer { font-size: 13px; }

.ledger-filters {
  display: grid;
  grid-template-columns: minmax(180px, 240px) 125px auto auto;
  gap: 8px;
  align-items: center;
}

.receipt-ledger :deep(.n-data-table .n-data-table-td),
.receipt-ledger :deep(.n-data-table .n-data-table-th) {
  padding: 9px 14px;
}

.receipt-empty {
  margin-bottom: 20px;
  padding: 20px;
  border: 1px solid #2b455b;
  border-radius: 10px;
  color: #eef8ff;
  background: #152b3e;
}

.receipt-empty h2 { font-size: 16px; font-weight: 650; }
.receipt-empty p { margin-top: 4px; color: #a6bbcd; font-size: 13px; }
.receipt-empty a { color: #b0e5f8; text-underline-offset: 3px; }
.receipt-empty a:hover { text-decoration: underline; }

@media (max-width: 700px) {
  .ledger-filters { grid-template-columns: minmax(115px, 1fr) 115px auto auto; width: 100%; }
  .contract-selector { flex: 1 1 180px; }
}

@media (max-width: 480px) {
  .ledger-filters { grid-template-columns: 1fr 1fr; }
}
</style>
