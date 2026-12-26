<script setup lang="ts">
import { computed, h, onMounted, ref, watch } from 'vue';
import { RouterLink, useRoute } from 'vue-router';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { fetchStockDetails, fetchStockMovements, fetchStockSummary, fetchTransfer, fetchWarehouseLocations, fetchWarehouseReceipt } from '@/service/api/warehouse';
import type { StockDetail, StockMovement, StockSummary, TransferDetail, WarehouseLocation, WarehouseReceiptSource } from '@/service/api/warehouse';
import WarehouseMovements from '@/components/business/warehouse-movements.vue';
import { specificationLabel, warehouseTime } from '../warehouse-shared';
import TransferDialog from './transfer-dialog.vue';
import OpeningStocks from './opening-stocks.vue';

const locations = ref<WarehouseLocation[]>([]);
const search = ref({ materialCode: '', deliveryNo: '', locationId: null as string | null });
const filters = ref({ ...search.value });
const tab = ref<'summary' | 'details'>('summary');
const specification = ref<StockSummary>();
const page = ref(1);
const size = 20;
const total = ref(0);
const busy = ref(false);
const error = ref('');
const locationError = ref('');
const summaries = ref<StockSummary[]>([]);
const details = ref<StockDetail[]>([]);
const selected = ref<StockDetail>();
const route = useRoute();
const traceSource = ref<string>();
const traceMovement = ref<string>();
const movements = ref<StockMovement[]>([]);
const movementPage = ref(1);
const movementTotal = ref(0);
const movementLoading = ref(false);
const movementError = ref('');
const source = ref<{ id: string; version: number | null }>();
const sourceReceipt = ref<WarehouseReceiptSource>();
const sourceLoading = ref(false);
const sourceError = ref('');
const transferStock = ref<StockDetail>();
const transferId = ref<string>();
const transferDetail = ref<TransferDetail>();
const transferLoading = ref(false);
const transferError = ref('');
const openingShown = ref(false);
const openingId = ref<string>();
const refresh = ref(0);
const options = computed(() => locations.value.map(row => ({ label: row.code + ' · ' + row.name, value: row.locationId })));

function drill(row: StockSummary) {
  specification.value = row;
  tab.value = 'details';
  page.value = 1;
}

function switchTab(value: 'summary' | 'details') {
  tab.value = value;
  specification.value = undefined;
  total.value = 0;
  page.value = 1;
}

function openMovement(row: StockDetail, sourceId?: string, movement?: string) {
  movementPage.value = 1;
  traceSource.value = sourceId;
  traceMovement.value = movement;
  selected.value = row;
}

watch(() => route.query, async ({ batch, location, issue, materialReturn, correction, movement }, _previous, onCleanup) => {
  const source = correction ?? materialReturn ?? issue;
  if (typeof batch !== 'string' || typeof location !== 'string' || typeof source !== 'string') return;
  const abort = new AbortController();
  onCleanup(() => abort.abort());
  const result = await fetchStockDetails({ batchId: batch, locationId: location, page: 1, size: 1 }, abort.signal);
  if (abort.signal.aborted) return;
  if (result.data?.items[0]) openMovement(result.data.items[0], source, typeof movement === 'string' ? movement : undefined);
  else error.value = '找不到库存流水关联的批次。';
}, { immediate: true });

function showTransfer(id: string) {
  transferId.value = id;
}

function showOpenings(id?: string) {
  openingId.value = id;
  openingShown.value = true;
}

function transferSaved(transfer: TransferDetail) {
  transferStock.value = undefined;
  refresh.value++;
  showTransfer(transfer.transferId);
}

const summaryColumns: DataTableColumns<StockSummary> = [
  { title: '物料', key: 'materialName', minWidth: 180,
    render: row => row.specification.materialName + ' · ' + row.specification.materialCode },
  { title: '规格', key: 'specification', minWidth: 175, render: row => specificationLabel(row.specification) },
  { title: '单位', key: 'unit', width: 78, render: row => row.specification.unit },
  { title: '账面量', key: 'onHandQuantity', minWidth: 110 },
  { title: '可发量', key: 'availableQuantity', minWidth: 110 },
  { title: '期初批次现存', key: 'openingQuantity', minWidth: 120 },
  { title: '操作', key: 'show', width: 110, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => drill(row) }, () => '查看明细') }
];

const detailColumns: DataTableColumns<StockDetail> = [
  { title: '物料', key: 'materialName', minWidth: 180,
    render: row => row.specification.materialName + ' · ' + row.specification.materialCode },
  { title: '规格', key: 'specification', minWidth: 165, render: row => specificationLabel(row.specification) },
  { title: '批次', key: 'batchId', minWidth: 125, render: row => row.batchId.slice(0, 8).toUpperCase() },
  { title: '批次来源', key: 'source', minWidth: 170, render: row => {
    if (row.openingId) {
      return h(NButton, { text: true, type: 'primary', onClick: () => showOpenings(row.openingId ?? undefined) },
        () => '期初 · ' + row.openingId?.slice(0, 8).toUpperCase());
    }
    if (row.countId) {
      return h(RouterLink, { class: 'text-primary', to: { path: '/warehouse-counts', query: { id: row.countId } } }, () => row.countNumber);
    }
    return h(NButton, { text: true, type: 'primary', disabled: !row.receiptId,
      onClick: () => { if (row.receiptId) openReceipt(row.receiptId, row.sourceVersion); } }, () => row.deliveryNo ?? '—');
  } },
  { title: '库位', key: 'locationCode', minWidth: 145,
    render: row => h('div', [
      row.locationCode + ' · ' + row.locationName,
      row.locationFrozen ? h(NTag, { size: 'small', type: 'warning', class: 'ml-8px' }, () => '盘点冻结') : null
    ]) },
  { title: '账面量', key: 'onHandQuantity', minWidth: 115,
    render: row => row.onHandQuantity + ' ' + row.specification.unit },
  { title: '可发量', key: 'availableQuantity', minWidth: 115,
    render: row => h('div', [
      row.availableQuantity + ' ' + row.specification.unit,
      row.correctionPreparation ? h(NTag, { size: 'small', type: 'warning', class: 'ml-8px' }, () => '更正准备') : null,
      row.inactiveSource ? h(NTag, { size: 'small', class: 'ml-8px' }, () => '旧到货版本') : null
    ]) },
  { title: '操作', key: 'actions', width: 145, render: row =>
    h('div', { class: 'flex gap-12px' }, [
      h(NButton, { text: true, type: 'primary', onClick: () => openMovement(row) }, () => '查看流水'),
      h(NButton, { text: true, type: 'primary', disabled: row.locationFrozen || Number(row.onHandQuantity) <= 0,
        onClick: () => transferStock.value = row }, () => '移库')
    ]) }
];

function applyFilters() {
  filters.value = { ...search.value };
  specification.value = undefined;
  page.value = 1;
}

watch([tab, page, filters, specification, refresh], async ([currentTab, currentPage, currentFilters, currentSpec], _prev, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  busy.value = true;
  error.value = '';
  const params = {
    page: currentPage, size, materialCode: currentFilters.materialCode || undefined,
    deliveryNo: currentFilters.deliveryNo || undefined, locationId: currentFilters.locationId || undefined
  };
  if (currentTab === 'summary') {
    const result = await fetchStockSummary(params, controller.signal);
    if (controller.signal.aborted) return;
    summaries.value = result.data?.items ?? [];
    total.value = result.data?.total ?? 0;
    if (result.error) error.value = '读取库存汇总失败。';
  } else {
    const result = await fetchStockDetails({ ...params, specificationKey: currentSpec?.specificationKey }, controller.signal);
    if (controller.signal.aborted) return;
    details.value = result.data?.items ?? [];
    total.value = result.data?.total ?? 0;
    if (result.error) error.value = '读取批次明细失败。';
  }
  busy.value = false;
}, { immediate: true });

watch([selected, movementPage, traceSource, traceMovement], async ([locationStock, currentPage, source, movement], _prev, onCleanup) => {
  if (!locationStock) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  movements.value = [];
  movementError.value = '';
  movementLoading.value = true;
  const result = await fetchStockMovements({
    batchId: locationStock.batchId, locationId: locationStock.locationId, sourceId: source, page: currentPage, size: movement ? 100 : size
  }, controller.signal);
  if (controller.signal.aborted) return;
  movements.value = result.data?.items.filter(item => !movement || item.movementId === movement) ?? [];
  movementTotal.value = movement ? movements.value.length : result.data?.total ?? 0;
  movementLoading.value = false;
  if (result.error) movementError.value = '读取库存流水失败。';
});

function openReceipt(id: string, version: number | null) {
  source.value = { id, version };
}

watch(source, async (selection, _prev, onCleanup) => {
  if (!selection) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  sourceReceipt.value = undefined;
  sourceError.value = '';
  sourceLoading.value = true;
  const result = await fetchWarehouseReceipt(selection.id, controller.signal, selection.version);
  if (controller.signal.aborted) return;
  sourceReceipt.value = result.data ?? undefined;
  sourceLoading.value = false;
  if (result.error) sourceError.value = result.error.response?.data?.message || '读取原磅单失败。';
});

watch(transferId, async (id, _prev, onCleanup) => {
  if (!id) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  transferDetail.value = undefined;
  transferError.value = '';
  transferLoading.value = true;
  const result = await fetchTransfer(id, controller.signal);
  if (controller.signal.aborted) return;
  transferDetail.value = result.data ?? undefined;
  transferLoading.value = false;
  if (result.error) transferError.value = result.error.response?.data?.message || '读取移库记录失败。';
});

onMounted(async () => {
  const result = await fetchWarehouseLocations();
  if (result.data) locations.value = result.data;
  else locationError.value = '库位选项读取失败。';
});
</script>

<template>
  <NCard title="库存查询">
    <template #header-extra>
      <NButton secondary type="primary" @click="showOpenings()">期初库存</NButton>
    </template>
    <NTabs type="line" :value="tab" @update:value="switchTab">
      <NTab name="summary">规格汇总</NTab>
      <NTab name="details">批次与库位</NTab>
    </NTabs>
    <NForm class="mt-16px" inline :show-feedback="false" @submit.prevent="applyFilters">
      <NFormItem label="物料编码"><NInput v-model:value="search.materialCode" clearable /></NFormItem>
      <NFormItem label="来源磅单">
        <NInput v-model:value="search.deliveryNo" clearable :input-props="{ 'aria-label': '来源磅单' }" />
      </NFormItem>
      <NFormItem label="库位"><NSelect v-model:value="search.locationId" clearable filterable :options="options" class="min-w-180px" /></NFormItem>
      <NFormItem><NButton type="primary" attr-type="submit">查询</NButton></NFormItem>
    </NForm>
    <NAlert v-if="error || locationError" :type="error ? 'error' : 'warning'" class="mt-12px">{{ error || locationError }}</NAlert>
    <NTag v-if="tab === 'details' && specification" class="mt-12px" closable @close="switchTab('details')">
      {{ specification.specification.materialName }} · {{ specification.specification.materialCode }} · {{ specificationLabel(specification.specification) }}
    </NTag>
    <NDataTable v-if="tab === 'summary'" class="mt-16px" :columns="summaryColumns" :data="summaries" :loading="busy" :scroll-x="910" />
    <NDataTable v-else class="mt-16px" :columns="detailColumns" :data="details" :loading="busy" :scroll-x="1170" />
    <div class="mt-16px flex items-center justify-between gap-8px">
      <span class="text-sm">共 {{ total }} 条</span>
      <NPagination v-model:page="page" :item-count="total" :page-size="size" />
    </div>
  </NCard>
  <NDrawer :show="Boolean(selected) && !openingShown" width="min(900px, 100vw)"
    @update:show="show => { if (!show) selected = undefined; }">
    <NDrawerContent title="库存流水" closable>
      <p v-if="selected">
        {{ selected.deliveryNo ?? selected.countNumber ?? '期初库存' }} · 批次 {{ selected.batchId }} · {{ selected.locationCode }}
      </p>
      <p v-if="traceMovement" class="mb-12px text-sm">流水号 {{ traceMovement }}</p>
      <NAlert v-if="movementError" type="error">{{ movementError }}</NAlert>
      <NSpin :show="movementLoading">
        <WarehouseMovements v-if="movements.length" :items="movements" inspect-source
          @receipt="openReceipt" @transfer="showTransfer" @opening="showOpenings" />
        <NEmpty v-else-if="!movementLoading && !movementError" description="暂无流水" />
      </NSpin>
      <NPagination v-if="movementTotal > size" v-model:page="movementPage" class="mt-16px" :item-count="movementTotal" :page-size="size" />
    </NDrawerContent>
  </NDrawer>
  <OpeningStocks :show="openingShown" :opening-id="openingId" :locations="locations"
    @close="openingShown = false" @confirmed="refresh++" />
  <TransferDialog :stock="transferStock" @close="transferStock = undefined" @saved="transferSaved" />
  <NModal :show="Boolean(transferId)" preset="card" title="移库记录" class="max-w-[min(860px,calc(100vw-32px))]"
    @update:show="show => { if (!show) transferId = undefined; }">
    <NAlert v-if="transferError" type="error">{{ transferError }}</NAlert>
    <NSpin :show="transferLoading">
      <template v-if="transferDetail">
        <NDescriptions bordered size="small" :column="2" class="mb-16px">
          <NDescriptionsItem label="移库单号" :span="2">{{ transferDetail.transferId }}</NDescriptionsItem>
          <NDescriptionsItem label="原库位">
            {{ transferDetail.movements.find(row => row.locationId === transferDetail?.fromLocationId)?.locationCode }}
          </NDescriptionsItem>
          <NDescriptionsItem label="目标库位">
            {{ transferDetail.movements.find(row => row.locationId === transferDetail?.toLocationId)?.locationCode }}
          </NDescriptionsItem>
          <NDescriptionsItem label="操作人">{{ transferDetail.actorName }}</NDescriptionsItem>
          <NDescriptionsItem label="记账时间">{{ warehouseTime(transferDetail.occurredAt) }}</NDescriptionsItem>
          <NDescriptionsItem label="备注" :span="2">{{ transferDetail.note ?? '—' }}</NDescriptionsItem>
        </NDescriptions>
        <WarehouseMovements :items="transferDetail.movements" />
      </template>
    </NSpin>
  </NModal>
  <NModal :show="Boolean(source)" preset="card" title="原磅单" class="max-w-[min(800px,calc(100vw-32px))]"
    @update:show="show => { if (!show) source = undefined; }">
    <NAlert v-if="sourceError" type="error">{{ sourceError }}</NAlert>
    <NSpin :show="sourceLoading">
      <template v-if="sourceReceipt">
        <NDescriptions bordered size="small" :column="2" class="mb-16px">
          <NDescriptionsItem label="磅单号">{{ sourceReceipt.receipt.deliveryNo }}</NDescriptionsItem>
          <NDescriptionsItem label="合同号">{{ sourceReceipt.receipt.contractNumber }}</NDescriptionsItem>
          <NDescriptionsItem label="供应商">{{ sourceReceipt.receipt.supplierName }}</NDescriptionsItem>
          <NDescriptionsItem label="正式到货版本">{{ sourceReceipt.receipt.sourceVersion }}</NDescriptionsItem>
          <NDescriptionsItem label="到货时间">{{ warehouseTime(sourceReceipt.receipt.arrivedAt) }}</NDescriptionsItem>
        </NDescriptions>
        <div class="overflow-x-auto">
          <NTable size="small">
            <thead><tr><th>物料</th><th>规格</th><th>过磅量</th><th>正式接收</th><th>退回量</th></tr></thead>
            <tbody>
              <tr v-for="line in sourceReceipt.lines" :key="line.contractLineId">
                <td>{{ line.specification.materialName }} · {{ line.specification.materialCode }}</td>
                <td>{{ specificationLabel(line.specification) }}</td>
                <td>{{ line.weighedQuantity }} {{ line.specification.unit }}</td>
                <td>{{ line.acceptedQuantity }} {{ line.specification.unit }}</td>
                <td>{{ line.returnedQuantity }} {{ line.specification.unit }}</td>
              </tr>
            </tbody>
          </NTable>
        </div>
      </template>
    </NSpin>
  </NModal>
</template>
