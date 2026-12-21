<script setup lang="ts">
import { computed, h, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { useAuthStore } from '@/store/modules/auth';
import { warehouseCountReviewer, warehouseKeeper } from '@/constants/access';
import { cancelCount, fetchCount, fetchCounts, fetchWarehouseLocations, reviewCount, saveCount, startCount, submitCount } from '@/service/api/warehouse';
import type {
  CountDecision, CountDetail, CountExtraInput, CountHeader, CountLine, CountLineInput, CountStatus, PendingReceiptNote, WarehouseLocation
} from '@/service/api/warehouse';
import WarehouseMovements from '@/components/business/warehouse-movements.vue';
import CountExtraEditor from './components/count-extra-editor.vue';
import PendingReceiptNoteEditor from './components/pending-receipt-note.vue';
import { requestIds, specificationLabel, warehouseTime } from '../warehouse-shared';

const auth = useAuthStore();
const route = useRoute();
const router = useRouter();
const canCount = computed(() => auth.userInfo.roles.includes(warehouseKeeper));
const canReview = computed(() => auth.userInfo.roles.includes(warehouseCountReviewer));
const statusLabels: Record<CountStatus, string> = {
  COUNTING: '盘点中', PENDING_REVIEW: '待审核', COMPLETED: '已完成', APPROVED: '已通过', REJECTED: '已驳回', CANCELLED: '已取消'
};
const statusTypes = {
  COUNTING: 'warning', PENDING_REVIEW: 'info', COMPLETED: 'success', APPROVED: 'success', REJECTED: 'error', CANCELLED: 'default'
} as const;
const statusOptions = computed(() => Object.entries(statusLabels).filter(([value]) => canCount.value ||
  value === 'PENDING_REVIEW' || value === 'APPROVED' || value === 'REJECTED').map(([value, label]) => ({ value, label })));
const locations = ref<WarehouseLocation[]>([]);
const filterLocation = ref<string | null>(null);
const filterStatus = ref<CountStatus | null>(canCount.value ? null : 'PENDING_REVIEW');
const rows = ref<CountHeader[]>([]);
const page = ref(1);
const size = 20;
const total = ref(0);
const refresh = ref(0);
const loading = ref(false);
const listError = ref('');
const locationError = ref('');
const ids = requestIds();

const showStart = ref(false);
const startLocation = ref<string | null>(null);
const startNote = ref('');
const startError = ref('');
const starting = ref(false);

const activeId = ref<string>();
const detail = ref<CountDetail>();
const draft = ref<CountLine[]>([]);
const notes = ref<PendingReceiptNote[]>([]);
const pendingNoteOpen = ref(false);
const extraOpen = ref(false);
const extraDraft = ref<Array<CountExtraInput & { key: string; batchId: string | null }>>([]);
const opening = ref(false);
const saving = ref(false);
const finishing = ref(false);
const error = ref('');
const cancelOpen = ref(false);
const cancelReason = ref('');
const cancelError = ref('');
const reviewDecision = ref<CountDecision>();
const reviewTarget = ref<{ countId: string; version: number }>();
const reviewReason = ref('');
const reviewError = ref('');

const locationOptions = computed(() => locations.value.map(row => ({
  label: row.code + ' · ' + row.name,
  value: row.locationId,
  frozen: row.frozen
})));
const startOptions = computed(() => locationOptions.value.map(row => ({
  label: row.label + (row.frozen ? '（盘点冻结）' : ''), value: row.value, disabled: row.frozen
})));
const isCounting = computed(() => canCount.value && detail.value?.count.status === 'COUNTING');
const isStarter = computed(() => detail.value?.count.startedBy === auth.userInfo.userId);
const submittedByMe = computed(() => detail.value?.count.submittedBy === auth.userInfo.userId);
const changedLines = computed<CountLineInput[]>(() => {
  const original = new Map(detail.value?.lines.map(line => [line.countLineId, line]));
  return draft.value.flatMap(line => {
    const saved = original.get(line.countLineId);
    const actualQuantity = line.actualQuantity?.trim() || null;
    const reason = line.reason?.trim() || null;
    return saved?.actualQuantity === actualQuantity && saved?.reason === reason ? [] : [{ countLineId: line.countLineId, actualQuantity, reason }];
  });
});
const notesChanged = computed(() => JSON.stringify(notes.value) !== JSON.stringify(detail.value?.pendingReceiptNotes ?? []));
const extraPayload = computed(() => extraDraft.value.map(({ specificationId, specification, actualQuantity, reason }) => ({
  ...(specificationId ? { specificationId } : { specification }), actualQuantity, reason
})));
const extrasChanged = computed(() => JSON.stringify(extraPayload.value) !== JSON.stringify(
  detail.value?.extraLines.map(({ specification, actualQuantity, reason }) => ({ specification, actualQuantity, reason })) ?? []));
const dirty = computed(() => changedLines.value.length > 0 || notesChanged.value || extrasChanged.value);
const fullyCounted = computed(() => draft.value.every(line => Boolean(line.actualQuantity?.trim())));
const hasDifferences = computed(() => extraDraft.value.length > 0 || draft.value.some(line => Boolean(line.actualQuantity?.trim()) &&
  Number(line.actualQuantity) !== Number(line.bookQuantity)));
const canFinish = computed(() => Boolean(isCounting.value && fullyCounted.value && !dirty.value));

const columns: DataTableColumns<CountHeader> = [
  { title: '盘点号', key: 'number', minWidth: 292, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => activeId.value = row.countId }, () => row.number) },
  { title: '库位', key: 'locationCode', minWidth: 155, render: row => row.locationCode + ' · ' + row.locationName },
  { title: '清点进度', key: 'progress', width: 105, render: row => row.recordedCount + ' / ' + row.lineCount },
  { title: '状态', key: 'status', width: 105, render: row =>
    h(NTag, { size: 'small', type: statusTypes[row.status] },
      () => statusLabels[row.status]) },
  { title: '发起人', key: 'startedByName', width: 110 },
  { title: '发起时间', key: 'startedAt', minWidth: 150, render: row => warehouseTime(row.startedAt) }
];

async function loadLocations() {
  const result = await fetchWarehouseLocations();
  locationError.value = result.error ? '读取库位失败。' : '';
  if (result.data) locations.value = result.data;
}

watch([filterLocation, filterStatus], () => { page.value = 1; }, { flush: 'sync' });
watch([filterLocation, filterStatus, page, refresh], async ([locationId, status, currentPage], _prev, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  loading.value = true;
  listError.value = '';
  const result = await fetchCounts({ page: currentPage, size, locationId: locationId ?? undefined, status: status ?? undefined }, controller.signal);
  if (controller.signal.aborted) return;
  rows.value = result.data?.items ?? [];
  total.value = result.data?.total ?? 0;
  if (result.data && currentPage > Math.max(1, Math.ceil(total.value / size))) page.value = Math.max(1, Math.ceil(total.value / size));
  loading.value = false;
  if (result.error) listError.value = result.error.response?.data?.message || '读取盘点单失败。';
}, { immediate: true });

function applyDetail(value: CountDetail) {
  detail.value = value;
  draft.value = value.lines.map(line => ({ ...line }));
  notes.value = value.pendingReceiptNotes.map(note => ({ ...note }));
  extraDraft.value = value.extraLines.map(line => ({ ...line, key: line.extraLineId }));
}

watch(activeId, async (id, _prev, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  detail.value = undefined;
  error.value = '';
  if (!id) return;
  opening.value = true;
  const result = await fetchCount(id, controller.signal);
  if (controller.signal.aborted) return;
  opening.value = false;
  if (result.data) applyDetail(result.data);
  else error.value = result.error?.response?.data?.message || '读取盘点详情失败。';
});

watch(() => route.query.id, id => {
  if (typeof id === 'string') activeId.value = id;
}, { immediate: true });

function closeDetail(show: boolean) {
  if (show || saving.value || finishing.value) return;
  activeId.value = undefined;
  if (route.query.id) void router.replace({ query: { ...route.query, id: undefined } });
}

function openStart() {
  startLocation.value = null;
  startNote.value = '';
  startError.value = '';
  ids.clear();
  showStart.value = true;
  void loadLocations();
}

async function begin() {
  if (!startLocation.value || starting.value) return;
  const payload = { locationId: startLocation.value, note: startNote.value.trim() };
  startError.value = '';
  starting.value = true;
  const result = await startCount({ ...payload, requestId: ids.for('startCount', payload) });
  starting.value = false;
  if (result.data) {
    showStart.value = false;
    activeId.value = result.data.count.countId;
    ids.clear();
    window.$message?.success('盘点已发起，库位已冻结');
  } else startError.value = result.error?.response?.data?.message || '发起盘点失败。';
  refresh.value++;
  void loadLocations();
}

async function saveDraft() {
  const current = detail.value?.count;
  if (!current || !dirty.value || saving.value || finishing.value) return;
  error.value = '';
  for (const line of changedLines.value) {
    const original = draft.value.find(item => item.countLineId === line.countLineId);
    if (line.actualQuantity !== null && !/^[0-9]{1,12}(\.[0-9]{1,3})?$/.test(line.actualQuantity)) {
      error.value = '实盘数量须大于等于零，且最多三位小数。';
      return;
    }
    if (line.actualQuantity !== null && original && Number(line.actualQuantity) !== Number(original.bookQuantity) && !line.reason) {
      error.value = '实盘与账面数量有差异时，请填写差异原因。';
      return;
    }
  }
  const payload = {
    version: current.version, countedLines: changedLines.value,
    ...(notesChanged.value ? { pendingReceiptNotes: notes.value.map(({ receiptId, contractLineId, quantity, note }) => ({
      receiptId, contractLineId, quantity, note
    })) } : {}),
    ...(extrasChanged.value ? { extraLines: extraPayload.value } : {})
  };
  saving.value = true;
  const result = await saveCount(current.countId, { ...payload, requestId: ids.for(current.countId + '/save', payload) });
  saving.value = false;
  if (result.data) {
    applyDetail(result.data);
    ids.clear();
    refresh.value++;
    window.$message?.success('盘点草稿已保存');
  } else error.value = result.error?.response?.data?.message || '保存盘点草稿失败。';
}

function openCancel() {
  cancelError.value = '';
  cancelReason.value = '';
  cancelOpen.value = true;
}

async function finish(cancel: boolean) {
  const current = detail.value?.count;
  const reason = cancelReason.value.trim();
  if (!current || finishing.value || (cancel ? !isStarter.value || !reason : !canFinish.value)) return;
  error.value = '';
  cancelError.value = '';
  finishing.value = true;
  const version = current.version;
  const result = cancel
    ? await cancelCount(current.countId, { version, reason, requestId: ids.for(current.countId + '/cancel', { version, reason }) })
    : await submitCount(current.countId, { version, requestId: ids.for(current.countId + '/submit', { version }) });
  finishing.value = false;
  if (!result.data) {
    const message = result.error?.response?.data?.message || '盘点操作失败。';
    if (cancel) cancelError.value = message;
    else error.value = message;
    return;
  }
  cancelOpen.value = false;
  applyDetail(result.data);
  ids.clear();
  refresh.value++;
  void loadLocations();
  window.$message?.success(cancel ? '盘点已取消，库位已解冻' : result.data.count.status === 'PENDING_REVIEW'
    ? '已提交审核，库位继续冻结' : '盘点已完成，库位已解冻');
}

function addExtra(line: CountExtraInput) {
  extraDraft.value.push({ ...line, key: crypto.randomUUID(), batchId: null });
}

function openReview(decision: CountDecision) {
  const count = detail.value?.count;
  if (count?.status !== 'PENDING_REVIEW' || !canReview.value || submittedByMe.value) return;
  reviewTarget.value = { countId: count.countId, version: count.version };
  reviewReason.value = '';
  reviewError.value = '';
  reviewDecision.value = decision;
}

async function confirmReview() {
  const current = detail.value?.count;
  const target = reviewTarget.value;
  const decision = reviewDecision.value;
  const reason = reviewReason.value.trim();
  if (!target || !decision || finishing.value || submittedByMe.value || (decision === 'REJECT' && !reason)) return;
  if (current?.countId !== target.countId || current.version !== target.version) {
    reviewError.value = '当前盘点单已切换或更新，请重新打开审核。';
    return;
  }
  const payload = { version: target.version, decision, reason };
  finishing.value = true;
  reviewError.value = '';
  const result = await reviewCount(target.countId, { ...payload, requestId: ids.for(target.countId + '/review', payload) });
  finishing.value = false;
  if (!result.data) {
    reviewError.value = result.error?.response?.data?.message || '审核未提交，请重试。';
    return;
  }
  reviewDecision.value = undefined;
  reviewTarget.value = undefined;
  if (activeId.value === target.countId) applyDetail(result.data);
  ids.clear();
  refresh.value++;
  void loadLocations();
  window.$message?.success(decision === 'APPROVE' ? '审核已通过，库存已调整，库位已解冻' : '审核已驳回，库位已解冻');
}

onMounted(loadLocations);
</script>

<template>
  <NCard title="库位盘点">
    <template v-if="canCount" #header-extra>
      <NButton type="primary" @click="openStart">发起盘点</NButton>
    </template>
    <div class="mb-16px grid grid-cols-1 gap-12px sm:grid-cols-[minmax(180px,275px)_170px]">
      <NSelect v-model:value="filterLocation" :options="locationOptions" placeholder="全部库位" clearable filterable />
      <NSelect v-model:value="filterStatus" :options="statusOptions" placeholder="全部状态" clearable />
    </div>
    <NAlert v-if="listError || locationError" type="error" class="mb-12px">{{ listError || locationError }}</NAlert>
    <NDataTable :columns="columns" :data="rows" :loading="loading" :scroll-x="920" />
    <div class="mt-16px flex items-center justify-between gap-8px">
      <span class="text-sm">共 {{ total }} 条</span>
      <NPagination v-model:page="page" :item-count="total" :page-size="size" />
    </div>
  </NCard>

  <NModal v-model:show="showStart" preset="card" title="发起库位盘点" class="max-w-[min(490px,calc(100vw-32px))]"
    :mask-closable="!starting" :closable="!starting">
    <NAlert v-if="startError || locationError" type="error" class="mb-12px">{{ startError || locationError }}</NAlert>
    <NForm :disabled="starting" @submit.prevent="begin">
      <NFormItem id="count-start-location" label="盘点库位">
        <NSelect v-model:value="startLocation" :options="startOptions" filterable placeholder="请选择一个库位" />
      </NFormItem>
      <NFormItem label="盘点备注">
        <NInput v-model:value="startNote" type="textarea" :maxlength="200" placeholder="选填" />
      </NFormItem>
      <div class="flex items-center justify-between gap-12px">
        <span class="text-sm">发起后立即冻结所选库位。</span>
        <NButton type="primary" attr-type="submit" :disabled="!startLocation" :loading="starting">确认发起</NButton>
      </div>
    </NForm>
  </NModal>

  <NDrawer :show="Boolean(activeId)" width="min(940px, 100vw)" :mask-closable="!saving && !finishing"
    @update:show="closeDetail">
    <NDrawerContent :title="detail?.count.number || '盘点详情'" :closable="!saving && !finishing">
      <NAlert v-if="error" type="error" class="mb-12px">{{ error }}</NAlert>
      <NSpin :show="opening">
        <NSpace v-if="detail" vertical :size="16">
          <NSpace align="center">
            <NTag :type="statusTypes[detail.count.status]">
              {{ statusLabels[detail.count.status] }}
            </NTag>
            <strong>{{ detail.count.locationCode }} · {{ detail.count.locationName }}</strong>
            <NTag v-if="detail.count.locationFrozen" size="small" type="warning">当前库位已冻结</NTag>
          </NSpace>
          <NDescriptions bordered size="small" :column="2">
            <NDescriptionsItem label="发起人">{{ detail.count.startedByName }}</NDescriptionsItem>
            <NDescriptionsItem label="发起时间">{{ warehouseTime(detail.count.startedAt) }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.count.submittedByName" label="提交人">{{ detail.count.submittedByName }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.count.submittedAt" label="提交时间">{{ warehouseTime(detail.count.submittedAt) }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.count.finishedByName" label="结案人">{{ detail.count.finishedByName }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.count.finishedAt" label="结案时间">{{ warehouseTime(detail.count.finishedAt) }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.count.note" label="盘点备注">{{ detail.count.note }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.count.cancelReason" label="取消原因">{{ detail.count.cancelReason }}</NDescriptionsItem>
          </NDescriptions>
          <section aria-label="账面快照">
            <h3 class="mb-8px mt-0 text-base font-semibold">账面快照</h3>
            <NEmpty v-if="!draft.length" description="发起时此库位无账面库存。" />
            <div v-else class="overflow-x-auto">
              <NTable size="small" class="min-w-690px">
                <thead><tr><th>物料与批次</th><th>批次来源</th><th>账面数量</th><th>实盘数量</th><th>差异原因</th></tr></thead>
                <tbody>
                  <tr v-for="(line, index) in draft" :key="line.countLineId">
                    <td>
                      <strong>{{ line.specification.materialName }}</strong><br />
                      <span class="text-xs">{{ specificationLabel(line.specification) }} · {{ line.batchId.slice(0, 8).toUpperCase() }}</span>
                    </td>
                    <td>{{ line.deliveryNo ?? line.originCountNumber ?? '—' }}</td>
                    <td class="whitespace-nowrap">{{ line.bookQuantity }} {{ line.specification.unit }}</td>
                    <td class="min-w-125px">
                      <template v-if="isCounting">
                        <NInput v-model:value="line.actualQuantity" inputmode="decimal" :disabled="saving || finishing"
                          :input-props="{ 'aria-label': '实盘数量 ' + (index + 1) }" />
                        <NButton text size="tiny" type="primary" :disabled="saving || finishing"
                          @click="line.actualQuantity = line.bookQuantity; line.reason = null">与账面一致</NButton>
                      </template>
                      <template v-else>{{ line.actualQuantity ?? '未盘点' }}</template>
                    </td>
                    <td class="min-w-150px">
                      <NInput v-if="isCounting" v-model:value="line.reason" :maxlength="200" :disabled="saving || finishing"
                        placeholder="有差异时填写" :input-props="{ 'aria-label': '差异原因 ' + (index + 1) }" />
                      <template v-else>{{ line.reason ?? '—' }}</template>
                    </td>
                  </tr>
                </tbody>
              </NTable>
            </div>
          </section>
          <section v-if="isCounting || extraDraft.length" aria-label="账外实物">
            <div class="mb-8px flex flex-wrap items-center justify-between gap-8px">
              <h3 class="m-0 text-base font-semibold">账外实物</h3>
              <NButton v-if="isCounting" size="small" secondary :disabled="saving || finishing" @click="extraOpen = true">登记账外实物</NButton>
            </div>
            <NEmpty v-if="!extraDraft.length" description="暂无来源不明的账外实物。" />
            <div v-else class="overflow-x-auto">
              <NTable size="small" class="min-w-480px">
                <thead><tr><th>物料与规格</th><th>实盘数量</th><th>发现原因</th><th v-if="isCounting || detail.count.status === 'APPROVED'">{{ isCounting ? '操作' : '盘盈批次' }}</th></tr></thead>
                <tbody>
                  <tr v-for="(extra, index) in extraDraft" :key="extra.key">
                    <td>{{ extra.specification.materialName }} · {{ extra.specification.materialCode }}<br />{{ specificationLabel(extra.specification) }}</td>
                    <td class="whitespace-nowrap">{{ extra.actualQuantity }} {{ extra.specification.unit }}</td><td>{{ extra.reason }}</td>
                    <td v-if="isCounting"><NButton text :disabled="saving || finishing" @click="extraDraft.splice(index, 1)">移除</NButton></td>
                    <td v-else-if="extra.batchId">{{ extra.batchId.slice(0, 8).toUpperCase() }}</td>
                  </tr>
                </tbody>
              </NTable>
            </div>
          </section>
          <section aria-label="待入库备注">
            <div class="mb-8px flex flex-wrap items-center justify-between gap-8px">
              <h3 class="m-0 text-base font-semibold">待入库备注</h3>
              <NButton v-if="isCounting" size="small" secondary :disabled="saving || finishing" @click="pendingNoteOpen = true">添加待入库备注</NButton>
            </div>
            <NEmpty v-if="!notes.length" description="暂无待入库备注。" />
            <div v-else class="overflow-x-auto">
              <NTable size="small" class="min-w-480px">
                <thead><tr><th>磅单号</th><th>物料</th><th>现场数量</th><th>备注</th><th v-if="isCounting" scope="col">操作</th></tr></thead>
                <tbody>
                  <tr v-for="(note, index) in notes" :key="note.receiptId + note.contractLineId">
                    <td>{{ note.deliveryNo }}</td><td>{{ note.materialName }}</td>
                    <td class="whitespace-nowrap">{{ note.quantity }} {{ note.unit }}</td><td>{{ note.note }}</td>
                    <td v-if="isCounting">
                      <NButton text :disabled="saving || finishing" @click="notes.splice(index, 1)">移除</NButton>
                    </td>
                  </tr>
                </tbody>
              </NTable>
            </div>
          </section>
          <NAlert v-if="isCounting && hasDifferences" type="warning">逐行清点并保存后，可提交差异审核。审核期间库位保持冻结。</NAlert>
          <p v-else-if="isCounting && !fullyCounted" class="m-0 text-sm">逐行填写实盘数量后，保存并确认完成。</p>
          <NAlert v-if="detail.count.status === 'PENDING_REVIEW' && submittedByMe && canReview" type="info">请由另一名有权限的人员审核。</NAlert>
          <section v-if="detail.review" aria-label="审核记录">
            <h3 class="mb-8px mt-0 text-base font-semibold">审核记录</h3>
            <NDescriptions bordered size="small" :column="2">
              <NDescriptionsItem label="审核人">{{ detail.review.reviewerName }}</NDescriptionsItem>
              <NDescriptionsItem label="审核时间">{{ warehouseTime(detail.review.reviewedAt) }}</NDescriptionsItem>
              <NDescriptionsItem label="审核决定">{{ detail.review.decision === 'APPROVE' ? '通过' : '驳回' }}</NDescriptionsItem>
              <NDescriptionsItem v-if="detail.review.reason" label="审核意见">{{ detail.review.reason }}</NDescriptionsItem>
            </NDescriptions>
          </section>
          <section v-if="detail.adjustments.length" aria-label="盘点调整流水">
            <h3 class="mb-8px mt-0 text-base font-semibold">盘点调整流水</h3>
            <WarehouseMovements :items="detail.adjustments" />
          </section>
        </NSpace>
      </NSpin>
      <template v-if="isCounting || (detail?.count.status === 'PENDING_REVIEW' && canReview && !submittedByMe)" #footer>
        <NSpace v-if="isCounting">
          <NButton v-if="isStarter" :disabled="saving || finishing" @click="openCancel">取消盘点</NButton>
          <NButton :disabled="!dirty || finishing" :loading="saving" @click="saveDraft">保存盘点记录</NButton>
          <NPopconfirm :positive-text="hasDifferences ? '确认提交' : '确认完成'" :disabled="!canFinish || saving || finishing" @positive-click="finish(false)">
            <template #trigger>
              <NButton type="primary" :disabled="!canFinish || saving" :loading="finishing">{{ hasDifferences ? '提交差异审核' : '完成零差异盘点' }}</NButton>
            </template>
            {{ hasDifferences ? '提交后由另一名审核员处理，库位继续冻结。' : '完成后将解除该库位冻结，库存数量保持原值。' }}
          </NPopconfirm>
        </NSpace>
        <NSpace v-else>
          <NButton type="error" secondary :disabled="finishing" @click="openReview('REJECT')">驳回盘点</NButton>
          <NButton type="primary" :disabled="finishing" @click="openReview('APPROVE')">通过盘点</NButton>
        </NSpace>
      </template>
    </NDrawerContent>
  </NDrawer>
  <PendingReceiptNoteEditor v-model:show="pendingNoteOpen" :existing="notes" @add="note => notes.push(note)" />
  <CountExtraEditor v-model:show="extraOpen" @add="addExtra" />
  <NModal :show="Boolean(reviewDecision)" preset="card" :title="reviewDecision === 'REJECT' ? '驳回盘点' : '通过盘点'"
    class="max-w-[min(450px,calc(100vw-32px))]" :mask-closable="!finishing" :closable="!finishing"
    @update:show="show => { if (!show && !finishing) reviewDecision = undefined; }">
    <NAlert v-if="reviewError" type="error" class="mb-12px">{{ reviewError }}</NAlert>
    <NForm @submit.prevent="confirmReview">
      <NFormItem :label="reviewDecision === 'REJECT' ? '驳回原因' : '审核意见（选填）'">
        <NInput v-model:value="reviewReason" type="textarea" :maxlength="200" :disabled="finishing"
          :input-props="{ 'aria-label': '盘点审核意见' }" />
      </NFormItem>
      <div class="flex justify-end">
        <NButton type="primary" attr-type="submit" :disabled="reviewDecision === 'REJECT' && !reviewReason.trim()" :loading="finishing">
          {{ reviewDecision === 'REJECT' ? '确认驳回' : '确认通过并调整库存' }}
        </NButton>
      </div>
    </NForm>
  </NModal>
  <NModal v-model:show="cancelOpen" preset="card" title="取消盘点" class="max-w-[min(440px,calc(100vw-32px))]"
    :mask-closable="!finishing" :closable="!finishing">
    <NAlert v-if="cancelError" type="error" class="mb-12px">{{ cancelError }}</NAlert>
    <NForm @submit.prevent="finish(true)">
      <NFormItem label="取消原因">
        <NInput v-model:value="cancelReason" type="textarea" :maxlength="200" :disabled="finishing"
          :input-props="{ 'aria-label': '取消原因' }" />
      </NFormItem>
      <div class="flex justify-end">
        <NButton type="primary" attr-type="submit" :disabled="!cancelReason.trim()" :loading="finishing">确认取消并解冻</NButton>
      </div>
    </NForm>
  </NModal>
</template>
