<script setup lang="ts">
import { computed, h, onMounted, ref, watch } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { NButton } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import {
  confirmInbound, createInbound, fetchInbound, fetchInbounds, fetchPendingReceipt, fetchPendingReceipts,
  fetchWarehouseLocations, reverseInbound, updateInbound
} from '@/service/api/warehouse';
import type {
  InboundDetail, InboundHeader, InboundLineInput, PendingReceiptHeader, PendingReceiptLine, WarehouseLocation
} from '@/service/api/warehouse';
import WarehouseMovements from '@/components/business/warehouse-movements.vue';
import { requestIds, specificationLabel, warehouseTime } from '../warehouse-shared';

const router = useRouter();
const route = useRoute();
const tab = ref<'pending' | 'inbounds'>('pending');
const search = ref({ deliveryNo: '', contractNumber: '', materialCode: '' });
const filters = ref({ deliveryNo: '', contractNumber: '', materialCode: '' });
const page = ref(1);
const size = 20;
const total = ref(0);
const refresh = ref(0);
const busy = ref(false);
const listError = ref('');
const pendingRows = ref<PendingReceiptHeader[]>([]);
const documents = ref<InboundHeader[]>([]);
const locations = ref<WarehouseLocation[]>([]);
const locationError = ref('');
const ids = requestIds();

const statuses = { DRAFT: '草稿', CONFIRMED: '已入库', REVERSED: '已冲销', INVALIDATED: '来源已失效' };
const active = ref<{ id: string; kind: 'pending' | 'inbounds'; sourceVersion?: number }>();
const receipt = ref<PendingReceiptHeader>();
const detail = ref<InboundDetail>();
const sourceLines = ref<PendingReceiptLine[]>([]);
const blocked = ref('');
const note = ref('');
const allocations = ref<Array<InboundLineInput & { key: string }>>([]);
const opening = ref(false);
const saving = ref(false);
const confirming = ref(false);
const showingReversal = ref(false);
const reversing = ref(false);
const reversalReason = ref('');
const reversalError = ref('');
const writing = computed(() => saving.value || confirming.value || reversing.value);
const canRework = computed(() => detail.value?.inbound.status === 'REVERSED'
  && !detail.value.correctionPreparation
  && detail.value.receiptLines.some(line => Number(line.remainingQuantity) > 0));
const problem = ref('');
const initialDraft = ref('');
const editable = computed(() => !opening.value && !blocked.value && Boolean(receipt.value || detail.value?.inbound.status === 'DRAFT'));
const locationOptions = computed(() => locations.value.map(row => ({
  label: row.code + ' · ' + row.name, value: row.locationId, disabled: row.frozen
})));
const lineOptions = computed(() => sourceLines.value.map(row => ({
  label: row.specification.materialName + ' · ' + row.specification.materialCode + ' · ' + specificationLabel(row.specification),
  value: row.contractLineId
})));

function open(id: string, kind: 'pending' | 'inbounds') {
  active.value = { id, kind };
}

function openRework() {
  const original = detail.value?.inbound;
  if (original && canRework.value) {
    active.value = { id: original.receiptId, kind: 'pending', sourceVersion: original.sourceVersion };
  }
}

const pendingColumns: DataTableColumns<PendingReceiptHeader> = [
  { title: '磅单号', key: 'deliveryNo', minWidth: 165 },
  { title: '合同号', key: 'contractNumber', minWidth: 145 },
  { title: '供应商', key: 'supplierName', minWidth: 160 },
  { title: '到货时间', key: 'arrivedAt', minWidth: 155, render: row => warehouseTime(row.arrivedAt) },
  { title: '操作', key: 'action', width: 100, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => open(row.receiptId, 'pending') },
      () => row.correctionPreparation ? '更正准备中' : '办理入库') }
];

const documentColumns: DataTableColumns<InboundHeader> = [
  { title: '磅单号', key: 'deliveryNo', minWidth: 165 },
  { title: '合同号', key: 'contractNumber', minWidth: 145 },
  { title: '状态', key: 'status', minWidth: 110, render: row => statuses[row.status] },
  { title: '创建时间', key: 'createdAt', minWidth: 155, render: row => warehouseTime(row.createdAt) },
  { title: '操作', key: 'action', width: 100, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => open(row.inboundId, 'inbounds') },
      () => row.status === 'DRAFT' ? '打开草稿' : '查看') }
];

async function loadLocations() {
  const result = await fetchWarehouseLocations();
  locationError.value = result.error ? '读取库位失败。' : '';
  if (result.data) locations.value = result.data;
}

watch([tab, page, filters, refresh], async ([currentTab, currentPage, currentFilters], _previous, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  busy.value = true;
  listError.value = '';
  const params = { page: currentPage, size, deliveryNo: currentFilters.deliveryNo || undefined };
  if (currentTab === 'pending') {
    const result = await fetchPendingReceipts({
      ...params, contractNumber: currentFilters.contractNumber || undefined, materialCode: currentFilters.materialCode || undefined
    }, controller.signal);
    if (controller.signal.aborted) return;
    pendingRows.value = result.data?.items ?? [];
    total.value = result.data?.total ?? 0;
    if (result.error) listError.value = '读取待入库清单失败。';
  } else {
    const result = await fetchInbounds(params, controller.signal);
    if (controller.signal.aborted) return;
    documents.value = result.data?.items ?? [];
    total.value = result.data?.total ?? 0;
    if (result.error) listError.value = '读取入库单失败。';
  }
  const lastPage = Math.max(1, Math.ceil(total.value / size));
  if (!listError.value && currentPage > lastPage) page.value = lastPage;
  busy.value = false;
}, { immediate: true });

function switchTab(value: 'pending' | 'inbounds') {
  tab.value = value;
  page.value = 1;
  total.value = 0;
}

function applyFilters() {
  page.value = 1;
  filters.value = { ...search.value };
}

function formLines() {
  return allocations.value.map(({ contractLineId, locationId, quantity }) => ({ contractLineId, locationId, quantity: quantity.trim() }));
}

function draftState() {
  return JSON.stringify({ note: note.value.trim(), lines: formLines() });
}

function applyDetail(value: InboundDetail) {
  detail.value = value;
  receipt.value = undefined;
  blocked.value = value.correctionPreparation ? '该磅单正在更正准备。可处理原入库冲销，新增入库暂停。' : '';
  sourceLines.value = value.receiptLines;
  note.value = value.inbound.note ?? '';
  allocations.value = value.lines.map(row => ({ ...row, key: crypto.randomUUID() }));
  initialDraft.value = draftState();
}

function addLine(contractLineId = '') {
  allocations.value.push({
    key: crypto.randomUUID(), contractLineId, locationId: '', quantity: ''
  });
}

watch(active, async (selection, _previous, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  receipt.value = undefined;
  detail.value = undefined;
  problem.value = '';
  blocked.value = '';
  note.value = '';
  sourceLines.value = [];
  allocations.value = [];
  initialDraft.value = '';
  ids.clear();
  if (!selection) return;
  opening.value = true;
  if (selection.kind === 'pending') {
    const result = await fetchPendingReceipt(selection.id, controller.signal);
    if (controller.signal.aborted) return;
    if (result.data) {
      sourceLines.value = result.data.lines;
      blocked.value = result.data.blockedReason ?? '';
      if (selection.sourceVersion != null && result.data.receipt.sourceVersion !== selection.sourceVersion) {
        blocked.value = '原正式到货版本已变更，请从待入库清单查看最新版本。';
        sourceLines.value = [];
      }
      receipt.value = result.data.receipt;
      if (!blocked.value) {
        addLine(result.data.lines.find(row => Number(row.remainingQuantity) > 0)?.contractLineId);
      }
    } else problem.value = result.error?.response?.data?.message || '无法读取磅单。';
  } else {
    const result = await fetchInbound(selection.id, controller.signal);
    if (controller.signal.aborted) return;
    if (result.data) applyDetail(result.data);
    else problem.value = result.error?.response?.data?.message || '无法读取入库单。';
  }
  opening.value = false;
});

watch(() => route.query.id, id => {
  if (route.path === '/warehouse-inbounds' && typeof id === 'string') {
    switchTab('inbounds');
    open(id, 'inbounds');
  }
}, { immediate: true });

async function saveDraft() {
  const current = detail.value?.inbound;
  const source = receipt.value ?? current;
  if (!source || !editable.value) return;
  problem.value = '';
  const lines = formLines();
  if (!lines.length || lines.some(line => !line.contractLineId || !line.locationId || !/^[0-9]{1,12}(\.[0-9]{1,3})?$/.test(line.quantity)
    || Number(line.quantity) <= 0)) {
    problem.value = '请为每一行选择到货明细和库位，填写大于零且最多三位小数的数量。';
    return;
  }
  const input = { receiptId: source.receiptId, sourceVersion: source.sourceVersion, note: note.value.trim(), lines };
  saving.value = true;
  const result = current
    ? await updateInbound(current.inboundId, { ...input, version: current.version, requestId: ids.for('update', { ...input, version: current.version }) })
    : await createInbound({ ...input, requestId: ids.for('create', input) });
  saving.value = false;
  if (result.data) {
    applyDetail(result.data);
    ids.clear();
    refresh.value++;
    window.$message?.success('草稿已保存');
  } else problem.value = result.error?.response?.data?.message || '保存草稿失败。';
}

async function confirmSavedDraft() {
  const current = detail.value?.inbound;
  if (!current || current.status !== 'DRAFT' || draftState() !== initialDraft.value) return;
  problem.value = '';
  confirming.value = true;
  const version = current.version;
  const result = await confirmInbound(current.inboundId, { version, requestId: ids.for('confirm', { version }) });
  if (result.data) {
    applyDetail(result.data);
    ids.clear();
    window.$message?.success('入库已确认');
  } else {
    problem.value = result.error?.response?.data?.message || '确认入库失败。';
    const latest = await fetchPendingReceipt(current.receiptId);
    if (latest.data) {
      sourceLines.value = latest.data.lines;
      if (latest.data.correctionPreparation) blocked.value = latest.data.blockedReason ?? '';
    }
  }
  confirming.value = false;
  refresh.value++;
}

function setDrawer(show: boolean) {
  if (!show && !writing.value && !showingReversal.value) active.value = undefined;
}

function showReversal() {
  reversalReason.value = '';
  reversalError.value = '';
  showingReversal.value = true;
}

async function submitReversal() {
  const current = detail.value?.inbound;
  if (!current || current.status !== 'CONFIRMED' || reversing.value) return;
  const reason = reversalReason.value.trim();
  if (!reason) {
    reversalError.value = '请填写冲销原因。';
    return;
  }
  const input = { version: current.version, reason };
  const action = 'reverse-' + current.inboundId;
  reversing.value = true;
  reversalError.value = '';
  try {
    const result = await reverseInbound(current.inboundId, { ...input, requestId: ids.for(action, input) });
    if (result.data) {
      applyDetail(result.data);
      ids.acknowledge(action, input);
      showingReversal.value = false;
      refresh.value++;
      window.$message?.success('入库单已整单冲销');
    } else {
      const failure = result.error?.response?.data;
      reversalError.value = failure?.message || '未收到冲销结果，可按原内容重试。';
      if (failure?.batchId) {
        const unit = failure.unit ?? '';
        reversalError.value += '。批次 ' + failure.batchId.slice(0, 8).toUpperCase() + '，原库位 ' + failure.locationCode;
        if (failure.shortageQuantity && Number(failure.shortageQuantity) > 0) {
          reversalError.value += '，该库位短缺 ' + failure.shortageQuantity + ' ' + unit;
        }
        if (failure.code === 'INBOUND_HAS_UNRETURNED_MATERIAL') {
          reversalError.value += '，本批未退 ' + failure.unreturnedQuantity + ' ' + unit;
        }
        if (failure.code === 'RECEIPT_WAREHOUSE_STOCK_REMAINS') {
          reversalError.value += '，冲销后仍余 ' + failure.remainingQuantity + ' ' + unit;
        }
      }
      if (failure?.code !== 'INBOUND_NOT_REVERSIBLE' && failure?.code !== 'VERSION_CONFLICT') return;
    }
    const latest = await fetchInbound(current.inboundId);
    if (latest.data) {
      applyDetail(latest.data);
      if (showingReversal.value && latest.data.inbound.status !== 'CONFIRMED') {
        problem.value = reversalError.value;
        showingReversal.value = false;
        refresh.value++;
      }
    }
  } finally {
    reversing.value = false;
  }
}

onMounted(loadLocations);
</script>

<template>
  <div class="space-y-16px">
    <NCard title="采购入库">
      <NTabs type="line" :value="tab" @update:value="switchTab">
        <NTab name="pending">待入库</NTab>
        <NTab name="inbounds">入库单</NTab>
      </NTabs>
      <NForm class="mt-16px" inline :show-feedback="false" @submit.prevent="applyFilters">
        <NFormItem label="磅单号"><NInput v-model:value="search.deliveryNo" clearable /></NFormItem>
        <NFormItem v-if="tab === 'pending'" label="合同号"><NInput v-model:value="search.contractNumber" clearable /></NFormItem>
        <NFormItem v-if="tab === 'pending'" label="物料编码"><NInput v-model:value="search.materialCode" clearable /></NFormItem>
        <NFormItem><NButton type="primary" attr-type="submit">查询</NButton></NFormItem>
      </NForm>
      <NAlert v-if="listError" type="error" class="mt-12px">{{ listError }}</NAlert>
      <NDataTable
        v-if="tab === 'pending'" class="mt-16px" :columns="pendingColumns" :data="pendingRows" :loading="busy" :scroll-x="720"
      />
      <NDataTable v-else class="mt-16px" :columns="documentColumns" :data="documents" :loading="busy" :scroll-x="700" />
      <div class="mt-16px flex items-center justify-between gap-8px">
        <span class="text-sm">共 {{ total }} 条</span>
        <NPagination v-model:page="page" :item-count="total" :page-size="size" />
      </div>
    </NCard>
    <NDrawer :show="Boolean(active)" width="min(790px, 100vw)" :mask-closable="!writing && !showingReversal"
      :close-on-esc="!writing && !showingReversal" @update:show="setDrawer">
      <NDrawerContent :title="detail?.inbound.deliveryNo || receipt?.deliveryNo || '采购入库'" :closable="!writing && !showingReversal">
        <NSpin :show="opening">
          <NSpace vertical :size="16">
            <NAlert v-if="problem || blocked" :type="problem ? 'error' : 'warning'">{{ problem || blocked }}</NAlert>
            <div v-if="detail" class="flex flex-wrap items-center gap-8px text-sm">
              <NTag :type="detail.inbound.status === 'CONFIRMED' ? 'success' : detail.inbound.status === 'REVERSED' ? 'warning' : 'default'">
                {{ statuses[detail.inbound.status] }}
              </NTag>
              <span>入库单 {{ detail.inbound.inboundId.slice(0, 8).toUpperCase() }}</span>
              <span>正式到货版本 {{ detail.inbound.sourceVersion }}</span>
            </div>
            <div v-if="sourceLines.length" class="overflow-x-auto">
              <NTable size="small">
                <thead><tr><th>物料</th><th>规格</th><th>正式接收</th><th>已入库</th><th>待入库</th></tr></thead>
                <tbody>
                  <tr v-for="line in sourceLines" :key="line.contractLineId">
                    <td>{{ line.specification.materialName }} · {{ line.specification.materialCode }}</td>
                    <td>{{ specificationLabel(line.specification) }}</td>
                    <td>{{ line.acceptedQuantity }} {{ line.specification.unit }}</td>
                    <td>{{ line.inboundQuantity }}</td>
                    <td class="font-semibold">{{ line.remainingQuantity }}</td>
                  </tr>
                </tbody>
              </NTable>
            </div>
            <template v-if="editable">
              <NAlert v-if="locationError || !locationOptions.length" type="warning">
                {{ locationError || '请先配置存放库位。' }}
                <NButton text type="primary" class="ml-8px" @click="router.push('/warehouse-locations')">库位管理</NButton>
              </NAlert>
              <NForm :disabled="saving || confirming" :show-feedback="false">
                <div v-for="(line, index) in allocations" :key="line.key" class="mb-12px grid gap-8px md:grid-cols-[2fr_1fr_112px_auto]">
                  <NFormItem :label="'到货明细 ' + (index + 1)">
                    <NSelect :value="line.contractLineId || null" filterable :options="lineOptions" placeholder="请选择明细"
                      @update:value="value => line.contractLineId = typeof value === 'string' ? value : ''" />
                  </NFormItem>
                  <NFormItem :id="'inbound-location-' + index" label="库位">
                    <NSelect :value="line.locationId || null" filterable :options="locationOptions" placeholder="请选择库位"
                      @update:value="value => line.locationId = typeof value === 'string' ? value : ''" />
                  </NFormItem>
                  <NFormItem label="数量">
                    <NInput v-model:value="line.quantity" inputmode="decimal" :input-props="{ 'aria-label': '入库数量 ' + (index + 1) }" />
                  </NFormItem>
                  <NFormItem label="操作">
                    <NButton quaternary @click="allocations.splice(index, 1)">移除</NButton>
                  </NFormItem>
                </div>
                <NButton secondary @click="addLine()">添加入库行</NButton>
                <NFormItem label="备注" class="mt-12px">
                  <NInput v-model:value="note" type="textarea" :maxlength="200" placeholder="选填" />
                </NFormItem>
              </NForm>
            </template>
            <template v-else-if="detail">
              <p v-if="detail.inbound.note" class="m-0">{{ detail.inbound.note }}</p>
              <NDescriptions v-if="detail.reversal" size="small" bordered :column="2">
                <NDescriptionsItem label="冲销人">{{ detail.reversal.actorName }}</NDescriptionsItem>
                <NDescriptionsItem label="冲销时间">{{ warehouseTime(detail.reversal.occurredAt) }}</NDescriptionsItem>
                <NDescriptionsItem label="冲销原因" :span="2">{{ detail.reversal.reason }}</NDescriptionsItem>
              </NDescriptions>
              <WarehouseMovements v-if="detail.movements.length" :items="detail.movements" />
              <ul v-else class="my-0 pl-18px">
                <li v-for="line in detail.lines" :key="line.contractLineId + line.locationId">
                  {{ line.materialName }} · {{ line.locationCode }} · {{ line.quantity }}
                </li>
              </ul>
            </template>
          </NSpace>
        </NSpin>
        <template v-if="editable" #footer>
          <NSpace>
            <NButton :loading="saving" :disabled="confirming" @click="saveDraft">保存草稿</NButton>
            <NPopconfirm
              v-if="detail?.inbound.status === 'DRAFT'" :disabled="saving || confirming || draftState() !== initialDraft"
              positive-text="确认"
              @positive-click="confirmSavedDraft"
            >
              <template #trigger>
                <NButton type="primary" :loading="confirming" :disabled="saving || draftState() !== initialDraft">确认入库</NButton>
              </template>
              按草稿中的数量和库位记入库存？
            </NPopconfirm>
          </NSpace>
        </template>
        <template v-else-if="detail?.inbound.status === 'CONFIRMED' || canRework" #footer>
          <NButton v-if="detail?.inbound.status === 'CONFIRMED'" type="error" secondary @click="showReversal">整单冲销</NButton>
          <NButton v-else type="primary" @click="openRework">按原磅单重做</NButton>
        </template>
      </NDrawerContent>
    </NDrawer>
    <NModal v-model:show="showingReversal" preset="card" title="整单冲销采购入库" class="max-w-[min(480px,calc(100vw-32px))]"
      :closable="!reversing" :close-on-esc="!reversing" :mask-closable="!reversing">
      <NForm :disabled="reversing" @submit.prevent="submitReversal">
        <p class="mb-12px mt-0">确认后将从原批次、原库位扣回整张入库单的数量，并释放这张磅单的待入库量。</p>
        <NAlert v-if="reversalError" type="error" class="mb-12px">{{ reversalError }}</NAlert>
        <NFormItem label="冲销原因" required>
          <NInput v-model:value="reversalReason" type="textarea" :maxlength="500" :input-props="{ 'aria-label': '冲销原因' }" />
        </NFormItem>
        <div class="flex justify-end gap-8px">
          <NButton :disabled="reversing" @click="showingReversal = false">返回</NButton>
          <NButton type="error" attr-type="submit" :loading="reversing">确认冲销</NButton>
        </div>
      </NForm>
    </NModal>
  </div>
</template>
