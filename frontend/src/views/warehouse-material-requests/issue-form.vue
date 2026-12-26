<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { fetchIssueStock } from '@/service/api/warehouse';
import type { IssueAllocation, IssueStock, MaterialRequestDetail } from '@/service/api/warehouse';
import { isPositiveWarehouseQuantity, specificationLabel, warehouseTime } from '../warehouse-shared';

const props = defineProps<{ order: MaterialRequestDetail; busy: boolean }>();
const emit = defineEmits<{ confirm: [allocations: IssueAllocation[]]; close: [] }>();
const pending = computed(() => props.order.lines.filter(line => Number(line.pendingQuantity) > 0));
const lineId = ref<string | null>(pending.value[0]?.requestLineId ?? null);
const line = computed(() => pending.value.find(item => item.requestLineId === lineId.value));
const choices = ref<IssueStock[]>([]);
const selected = ref<string | null>(null);
const quantity = ref('');
const page = ref(1);
const total = ref(0);
const size = 10;
const loading = ref(false);
const queryError = ref('');
const error = ref('');
const rows = ref<Array<IssueAllocation & { material: string; locationCode: string; unit: string }>>([]);
const key = (row: IssueStock) => row.batchId + ':' + row.locationId;

watch(pending, items => {
  if (!items.some(item => item.requestLineId === lineId.value)) {
    lineId.value = items[0]?.requestLineId ?? null;
    page.value = 1;
  }
});

watch([lineId, page, () => props.order.request.version], async ([id, currentPage], _previous, onCleanup) => {
  if (!id) return;
  const abort = new AbortController();
  onCleanup(() => abort.abort());
  loading.value = true;
  queryError.value = '';
  choices.value = [];
  selected.value = null;
  const result = await fetchIssueStock(props.order.request.materialRequestId, { requestLineId: id, page: currentPage, size }, abort.signal);
  if (abort.signal.aborted) return;
  choices.value = result.data?.items ?? [];
  total.value = result.data?.total ?? 0;
  selected.value = choices.value[0] ? key(choices.value[0]) : null;
  if (result.error) queryError.value = result.error.response?.data?.message || '读取可发批次失败。';
  loading.value = false;
}, { immediate: true });

function add() {
  const current = line.value;
  const stock = choices.value.find(item => key(item) === selected.value);
  const amount = quantity.value.trim();
  if (!current || !stock || !isPositiveWarehouseQuantity(amount)) {
    error.value = '请选择实际发料批次，并填写大于零且最多三位小数的数量。';
    return;
  }
  rows.value.push({ requestLineId: current.requestLineId, batchId: stock.batchId, locationId: stock.locationId, quantity: amount,
    material: current.specification.materialCode, locationCode: stock.locationCode, unit: current.specification.unit });
  quantity.value = '';
  error.value = '';
}
</script>

<template>
  <NForm :disabled="busy" @submit.prevent="add">
    <NAlert v-if="error || queryError" type="error" class="mb-12px">{{ error || queryError }}</NAlert>
    <NFormItem label="领料明细">
      <NSelect v-model:value="lineId" :options="pending.map(item => ({ value: item.requestLineId,
        label: item.specification.materialCode + ' · ' + specificationLabel(item.specification) + ' · 待发 '
          + item.pendingQuantity + ' ' + item.specification.unit }))" @update:value="page = 1" />
    </NFormItem>
    <NFormItem label="批次与库位（先入库的排在前面）">
      <NSelect id="issue-stock-choice" v-model:value="selected" :loading="loading" :options="choices.map(item => ({
        value: key(item), label: item.locationCode + ' · ' + item.batchId.slice(0, 8).toUpperCase()
          + ' · 可发 ' + item.availableQuantity + ' ' + (line?.specification.unit ?? '') + ' · ' + warehouseTime(item.firstStockedAt)
      }))" placeholder="暂无匹配的可发库存" />
    </NFormItem>
    <NPagination v-if="total > size" v-model:page="page" :item-count="total" :page-size="size" class="mb-12px" />
    <div class="flex items-center gap-12px">
      <NFormItem label="实际发料量">
        <NInput v-model:value="quantity" :input-props="{ inputmode: 'decimal', 'aria-label': '实际发料量' }" />
      </NFormItem>
      <NButton attr-type="submit" :disabled="!selected || loading || rows.length >= 100">添加分配</NButton>
    </div>
    <NTable v-if="rows.length" size="small" class="my-12px">
      <thead><tr><th>物料</th><th>批次</th><th>库位</th><th>实际数量</th><th>操作</th></tr></thead>
      <tbody><tr v-for="(row, index) in rows" :key="index">
        <td>{{ row.material }}</td><td>{{ row.batchId.slice(0, 8).toUpperCase() }}</td>
        <td>{{ row.locationCode }}</td><td>{{ row.quantity }} {{ row.unit }}</td>
        <td><NButton text :disabled="busy" @click="rows.splice(index, 1)">移除</NButton></td>
      </tr></tbody>
    </NTable>
    <div class="flex justify-end gap-8px">
      <NButton :disabled="busy" @click="emit('close')">返回</NButton>
      <NButton type="primary" :loading="busy" :disabled="!rows.length || Boolean(quantity.trim())" @click="emit('confirm',
        rows.map(({ requestLineId, batchId, locationId, quantity: actual }) => ({ requestLineId, batchId, locationId, quantity: actual })))">
        确认实际发料
      </NButton>
    </div>
  </NForm>
</template>
