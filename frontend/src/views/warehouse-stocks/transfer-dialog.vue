<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { createTransfer, fetchWarehouseLocations } from '@/service/api/warehouse';
import type { StockDetail, TransferDetail, WarehouseLocation } from '@/service/api/warehouse';
import { requestIds, specificationLabel } from '../warehouse-shared';

const props = defineProps<{ stock?: StockDetail }>();
const emit = defineEmits<{ close: []; saved: [transfer: TransferDetail] }>();
const ids = requestIds();
const locations = ref<WarehouseLocation[]>([]);
const loading = ref(false);
const saving = ref(false);
const loadError = ref('');
const error = ref('');
const target = ref<string | null>(null);
const amount = ref('');
const note = ref('');
const targets = computed(() => locations.value
  .filter(location => location.locationId !== props.stock?.locationId)
  .map(location => ({
    value: location.locationId,
    label: location.code + ' · ' + location.name + (location.frozen ? '（盘点冻结）' : ''),
    disabled: location.frozen
  })));

watch(() => props.stock, async (stock, _previous, onCleanup) => {
  if (!stock) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  locations.value = [];
  target.value = null;
  amount.value = '';
  note.value = '';
  error.value = '';
  loadError.value = '';
  loading.value = true;
  const result = await fetchWarehouseLocations(controller.signal);
  if (controller.signal.aborted) return;
  loading.value = false;
  if (result.data) locations.value = result.data;
  else loadError.value = '读取库位失败，请重新打开移库窗口。';
});

async function confirmTransfer() {
  const stock = props.stock;
  if (!stock || saving.value || !target.value) return;
  const quantity = amount.value.trim();
  if (!/^\d{1,12}(\.\d{1,3})?$/.test(quantity) || Number(quantity) <= 0) {
    error.value = '请输入大于零的数量，最多三位小数。';
    return;
  }
  const input = {
    batchId: stock.batchId, fromLocationId: stock.locationId, toLocationId: target.value,
    quantity, note: note.value.trim()
  };
  saving.value = true;
  error.value = '';
  try {
    const result = await createTransfer({ ...input, requestId: ids.for('transfer', input) });
    if (result.data) {
      ids.clear();
      emit('saved', result.data);
      return;
    }
    const failure = result.error?.response?.data;
    const remaining = failure?.remainingQuantity;
    error.value = remaining == null
      ? failure?.message || '未收到移库确认结果。可按原内容重试。'
      : '原库位余额不足，当前剩余 ' + remaining + ' ' + stock.specification.unit + '。';
  } finally {
    saving.value = false;
  }
}
</script>

<template>
  <NModal :show="Boolean(stock)" preset="card" title="库内移库"
    class="max-w-[min(520px,calc(100vw-32px))]" :closable="!saving" :mask-closable="!saving" :close-on-esc="!saving"
    @update:show="show => { if (!show && !saving) emit('close'); }">
    <template v-if="stock">
      <NDescriptions bordered size="small" :column="1" class="mb-16px">
        <NDescriptionsItem label="批次">
          {{ stock.specification.materialName }} · {{ stock.batchId.slice(0, 8).toUpperCase() }}
          <div class="text-sm">{{ specificationLabel(stock.specification) }}</div>
        </NDescriptionsItem>
        <NDescriptionsItem label="原库位">{{ stock.locationCode }} · {{ stock.locationName }}</NDescriptionsItem>
        <NDescriptionsItem label="原库位账面量">{{ stock.onHandQuantity }} {{ stock.specification.unit }}</NDescriptionsItem>
      </NDescriptions>
      <NForm :disabled="saving" @submit.prevent="confirmTransfer">
        <NFormItem label="目标库位" path="toLocationId" required>
          <NSelect id="transfer-target-location" v-model:value="target" filterable
            :options="targets" :loading="loading" placeholder="请选择目标库位" />
        </NFormItem>
        <NFormItem :label="'移库数量（' + stock.specification.unit + '）'" required>
          <NInput v-model:value="amount" placeholder="输入实际搬运数量" :input-props="{ inputmode: 'decimal', 'aria-label': '移库数量' }" />
        </NFormItem>
        <NFormItem label="备注">
          <NInput v-model:value="note" type="textarea" :maxlength="500" :input-props="{ 'aria-label': '移库备注' }" />
        </NFormItem>
        <NAlert v-if="loadError || error" type="error" class="mb-12px">{{ loadError || error }}</NAlert>
        <div class="flex justify-end gap-8px">
          <NButton :disabled="saving" @click="emit('close')">取消</NButton>
          <NButton type="primary" attr-type="submit" :loading="saving" :disabled="!target || !amount.trim()">确认移库</NButton>
        </div>
      </NForm>
    </template>
  </NModal>
</template>
