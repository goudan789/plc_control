<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { fetchPendingReceipt, fetchPendingReceipts } from '@/service/api/warehouse';
import type { PendingReceipt, PendingReceiptHeader, PendingReceiptNote } from '@/service/api/warehouse';

const show = defineModel<boolean>('show', { required: true });
const props = defineProps<{ existing: PendingReceiptNote[] }>();
const emit = defineEmits<{ add: [note: PendingReceiptNote] }>();
const search = ref('');
const candidates = ref<PendingReceiptHeader[]>([]);
const receiptId = ref<string | null>(null);
const lineId = ref<string | null>(null);
const receipt = ref<PendingReceipt>();
const quantity = ref('');
const note = ref('');
const listLoading = ref(false);
const sourceLoading = ref(false);
const listError = ref('');
const sourceError = ref('');
const problem = ref('');

const receiptOptions = computed(() => candidates.value.map(row => ({
  value: row.receiptId, label: row.deliveryNo + ' · ' + row.contractNumber
})));
const lines = computed(() => (receipt.value?.lines ?? []).filter(row => Number(row.remainingQuantity) > 0));
const lineOptions = computed(() => lines.value.map(row => ({
  value: row.contractLineId,
  label: row.specification.materialName + ' · ' + row.specification.materialCode + ' · 待入库 ' + row.remainingQuantity + ' ' + row.specification.unit,
  disabled: props.existing.some(item => item.receiptId === receiptId.value && item.contractLineId === row.contractLineId)
})));

watch(show, open => {
  if (!open) return;
  search.value = '';
  receiptId.value = null;
  lineId.value = null;
  note.value = '';
  quantity.value = '';
  problem.value = '';
});

watch([show, search], async ([open, keyword], _previous, onCleanup) => {
  if (!open) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  listLoading.value = true;
  listError.value = '';
  const result = await fetchPendingReceipts({ page: 1, size: 20, deliveryNo: keyword.trim() || undefined }, controller.signal);
  if (controller.signal.aborted) return;
  candidates.value = result.data?.items ?? [];
  listLoading.value = false;
  if (result.error) listError.value = '查询待入库磅单失败，请重新搜索。';
});

watch([show, receiptId], async ([open, id], _previous, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  receipt.value = undefined;
  lineId.value = null;
  sourceLoading.value = false;
  sourceError.value = '';
  if (!open || !id) return;
  sourceLoading.value = true;
  const result = await fetchPendingReceipt(id, controller.signal);
  if (controller.signal.aborted) return;
  receipt.value = result.data ?? undefined;
  sourceLoading.value = false;
  if (result.error) sourceError.value = '读取磅单明细失败，请重新选择磅单。';
});

function add() {
  problem.value = '';
  const source = receipt.value?.receipt;
  const line = lines.value.find(row => row.contractLineId === lineId.value);
  if (!source || !line) {
    problem.value = '请选择待入库磅单及明细。';
    return;
  }
  if (props.existing.some(item => item.receiptId === source.receiptId && item.contractLineId === line.contractLineId)) {
    problem.value = '该磅单明细已有备注。';
    return;
  }
  const amount = quantity.value.trim();
  if (!/^[0-9]{1,12}(\.[0-9]{1,3})?$/.test(amount) || Number(amount) <= 0 || Number(amount) > Number(line.remainingQuantity)) {
    problem.value = '请输入大于零、最多三位小数且不超过待入库余量的数量。';
    return;
  }
  if (!note.value.trim()) {
    problem.value = '请填写现场备注。';
    return;
  }
  emit('add', {
    receiptId: source.receiptId, contractLineId: line.contractLineId, deliveryNo: source.deliveryNo,
    materialName: line.specification.materialName, unit: line.specification.unit, quantity: amount, note: note.value.trim()
  });
  show.value = false;
}
</script>

<template>
  <NModal v-model:show="show" preset="card" title="添加待入库备注" class="max-w-[min(550px,calc(100vw-32px))]">
    <NAlert v-if="problem || listError || sourceError" type="error" class="mb-12px">{{ problem || listError || sourceError }}</NAlert>
    <NForm @submit.prevent="add">
      <NFormItem id="count-note-receipt" label="待入库磅单">
        <NSelect v-model:value="receiptId" :options="receiptOptions" :loading="listLoading" filterable remote clearable
          placeholder="搜索磅单号" @search="value => search = value" />
      </NFormItem>
      <NFormItem id="count-note-line" label="到货明细">
        <NSelect v-model:value="lineId" :options="lineOptions" :disabled="!receipt" :loading="sourceLoading" placeholder="请选择到货明细" />
      </NFormItem>
      <NFormItem label="现场待入库数量">
        <NInput v-model:value="quantity" inputmode="decimal" :input-props="{ 'aria-label': '现场待入库数量' }" />
      </NFormItem>
      <NFormItem label="现场备注">
        <NInput v-model:value="note" type="textarea" :maxlength="200" :input-props="{ 'aria-label': '现场备注' }" />
      </NFormItem>
      <div class="flex justify-end">
        <NButton type="primary" attr-type="submit">添加备注</NButton>
      </div>
    </NForm>
  </NModal>
</template>
