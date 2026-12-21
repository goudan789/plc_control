<script setup lang="ts">
import { h, ref, watch } from 'vue';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { confirmOpeningStock, createOpeningStock, fetchOpeningStock, fetchOpeningStocks } from '@/service/api/warehouse';
import type { OpeningDetail, OpeningDraft, OpeningStock, WarehouseLocation } from '@/service/api/warehouse';
import WarehouseMovements from '@/components/business/warehouse-movements.vue';
import OpeningStockForm from './opening-stock-form.vue';
import { requestIds, specificationLabel, warehouseTime } from '../warehouse-shared';

const props = defineProps<{ show: boolean; openingId?: string; locations: WarehouseLocation[] }>();
const emit = defineEmits<{ close: []; confirmed: [] }>();
const selected = ref<string>();
const creating = ref(false);
const busy = ref(false);
const listLoading = ref(false);
const detailLoading = ref(false);
const listError = ref('');
const detailError = ref('');
const actionError = ref('');
const rows = ref<OpeningStock[]>([]);
const detail = ref<OpeningDetail>();
const accepting = ref<boolean>();
const page = ref(1);
const size = 15;
const total = ref(0);
const refresh = ref(0);
const ids = requestIds();

function selectOpening(id?: string) {
  creating.value = false;
  selected.value = id;
  actionError.value = '';
  detailError.value = '';
}

watch([() => props.show, () => props.openingId], ([show, id]) => {
  if (!show) return;
  if (accepting.value !== false) accepting.value = undefined;
  page.value = 1;
  selectOpening(id);
});

watch([() => props.show, page, refresh], async ([show, currentPage], _previous, onCleanup) => {
  if (!show) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  listLoading.value = true;
  listError.value = '';
  const result = await fetchOpeningStocks({ page: currentPage, size }, controller.signal);
  if (controller.signal.aborted) return;
  if (result.data) {
    rows.value = result.data.items;
    total.value = result.data.total;
    if (accepting.value !== false) accepting.value = result.data.acceptingOpeningStock;
  } else {
    listError.value = '读取期初库存失败。';
  }
  listLoading.value = false;
});

watch([() => props.show, selected], async ([show, id], _previous, onCleanup) => {
  if (!show || !id) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  detail.value = undefined;
  detailError.value = '';
  detailLoading.value = true;
  const result = await fetchOpeningStock(id, controller.signal);
  if (controller.signal.aborted) return;
  detail.value = result.data ?? undefined;
  detailLoading.value = false;
  if (result.error) detailError.value = result.error.response?.data?.message || '读取期初单失败。';
});

const columns: DataTableColumns<OpeningStock> = [
  { title: '物料', key: 'material', minWidth: 145, render: row => row.specification.materialCode + ' · ' + row.specification.materialName },
  { title: '库位', key: 'locationCode', minWidth: 95 },
  { title: '数量', key: 'quantity', width: 100, render: row => row.quantity + ' ' + row.specification.unit },
  { title: '状态', key: 'status', width: 86, render: row =>
    h(NTag, { type: row.status === 'DRAFT' ? 'default' : 'success', size: 'small' }, () => row.status === 'DRAFT' ? '草稿' : '已入账') },
  { title: '登记时间', key: 'createdAt', width: 146, render: row => warehouseTime(row.createdAt) },
  { title: '操作', key: 'action', width: 80, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => selectOpening(row.openingId) }, () => '查看') }
];

async function save(input: OpeningDraft) {
  if (busy.value || !accepting.value) return;
  busy.value = true;
  actionError.value = '';
  try {
    const result = await createOpeningStock({ ...input, requestId: ids.for('create', input) });
    if (result.data) {
      ids.clear();
      page.value = 1;
      selectOpening(result.data.opening.openingId);
      refresh.value++;
    } else {
      const failure = result.error?.response?.data;
      actionError.value = failure?.message || '未收到保存结果，可按原内容重试。';
      if (failure?.code === 'OPENING_STOCK_CLOSED') accepting.value = false;
    }
  } finally {
    busy.value = false;
  }
}

async function confirm() {
  const opening = detail.value?.opening;
  if (!opening || busy.value || !accepting.value || opening.locationFrozen || opening.status !== 'DRAFT') return;
  const input = { version: opening.version };
  busy.value = true;
  actionError.value = '';
  try {
    const result = await confirmOpeningStock(opening.openingId, { ...input, requestId: ids.for(opening.openingId, input) });
    if (result.data) {
      ids.clear();
      detail.value = result.data;
      refresh.value++;
      emit('confirmed');
    } else {
      const failure = result.error?.response?.data;
      actionError.value = failure?.message || '未收到入账结果，可重试确认。';
      if (failure?.code === 'OPENING_STOCK_CLOSED') accepting.value = false;
    }
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <NDrawer :show="show" width="min(840px, 100vw)" :mask-closable="!busy" :close-on-esc="!busy"
    @update:show="value => { if (!value && !busy) emit('close'); }">
    <NDrawerContent title="期初库存" :closable="!busy">
      <NAlert v-if="accepting === false" type="info" class="mb-16px">
        仓库已开始日常记账，期初库存登记和确认已关闭。账实差异请通过库位盘点调整。
      </NAlert>
      <NAlert v-if="listError || actionError || detailError" type="error" class="mb-16px">{{ actionError || detailError || listError }}</NAlert>

      <OpeningStockForm v-if="creating && accepting !== false" :locations="locations" :saving="busy"
        @cancel="selectOpening()" @save="save" />

      <template v-else-if="selected">
        <NButton class="mb-16px" :disabled="busy" @click="selectOpening()">返回期初记录</NButton>
        <NSpin :show="detailLoading">
          <template v-if="detail">
            <NDescriptions bordered size="small" :column="2" class="mb-16px">
              <NDescriptionsItem label="物料" :span="2">
                {{ detail.opening.specification.materialCode }} · {{ detail.opening.specification.materialName }}
                <div class="text-sm">{{ specificationLabel(detail.opening.specification) }}</div>
              </NDescriptionsItem>
              <NDescriptionsItem label="库位">{{ detail.opening.locationCode }} · {{ detail.opening.locationName }}</NDescriptionsItem>
              <NDescriptionsItem label="期初数量">{{ detail.opening.quantity }} {{ detail.opening.specification.unit }}</NDescriptionsItem>
              <NDescriptionsItem label="批次来源" :span="2">{{ detail.opening.sourceNote }}</NDescriptionsItem>
              <NDescriptionsItem label="登记人">{{ detail.opening.createdByName }}</NDescriptionsItem>
              <NDescriptionsItem label="登记时间">{{ warehouseTime(detail.opening.createdAt) }}</NDescriptionsItem>
              <NDescriptionsItem label="状态">{{ detail.opening.status === 'DRAFT' ? '草稿' : '已入账' }}</NDescriptionsItem>
              <NDescriptionsItem v-if="detail.opening.batchId" label="库存批次">{{ detail.opening.batchId }}</NDescriptionsItem>
              <template v-if="detail.opening.status === 'CONFIRMED'">
                <NDescriptionsItem label="确认人">{{ detail.opening.confirmedByName }}</NDescriptionsItem>
                <NDescriptionsItem label="确认时间">{{ warehouseTime(detail.opening.confirmedAt) }}</NDescriptionsItem>
              </template>
            </NDescriptions>
            <WarehouseMovements v-if="detail.movements.length" :items="detail.movements" />
            <template v-if="detail.opening.status === 'DRAFT' && accepting">
              <NAlert v-if="detail.opening.locationFrozen" type="warning">该库位正在盘点，解冻后可确认期初。</NAlert>
              <div v-else class="flex justify-end">
                <NPopconfirm positive-text="确认入账" negative-text="返回核对" @positive-click="confirm">
                  <template #trigger><NButton type="primary" :loading="busy">确认期初</NButton></template>
                  核对物料、库位和数量后，确认将该批期初库存记入账本。
                </NPopconfirm>
              </div>
            </template>
          </template>
        </NSpin>
      </template>

      <template v-else>
        <div v-if="accepting" class="mb-16px flex justify-start">
          <NButton type="primary" @click="creating = true">登记期初库存</NButton>
        </div>
        <NDataTable :columns="columns" :data="rows" :loading="listLoading" :scroll-x="650" />
        <NPagination v-if="total > size" v-model:page="page" class="mt-16px" :item-count="total" :page-size="size" />
      </template>
    </NDrawerContent>
  </NDrawer>
</template>
