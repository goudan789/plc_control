<script setup lang="ts">
import { computed, ref } from 'vue';
import type { MaterialRequestLine, MaterialReturnInput, PostedMaterialIssue } from '@/service/api/warehouse';
import { isPositiveWarehouseQuantity } from '../warehouse-shared';

const props = defineProps<{ issue: PostedMaterialIssue; lines: MaterialRequestLine[]; busy: boolean }>();
const emit = defineEmits<{ confirm: [input: { reason: string; lines: MaterialReturnInput[] }]; close: [] }>();
const quantities = ref<Record<string, string>>({});
const reason = ref('');
const error = ref('');
const allocations = computed(() => props.issue.allocations.map(allocation => ({
  ...allocation,
  specification: props.lines.find(line => line.requestLineId === allocation.requestLineId)?.specification
})));
const hasReturnableStock = computed(() => allocations.value.some(row => Number(row.returnableQuantity) > 0));

function confirm() {
  const lines: MaterialReturnInput[] = [];
  for (const allocation of allocations.value) {
    const quantity = quantities.value[allocation.allocationId]?.trim();
    if (!quantity) continue;
    if (!isPositiveWarehouseQuantity(quantity) || Number(quantity) > Number(allocation.returnableQuantity)) {
      error.value = '实际退料量须大于零，最多三位小数，并且不得超过该分配的可退量。';
      return;
    }
    lines.push({ issueAllocationId: allocation.allocationId, quantity });
  }
  const explanation = reason.value.trim();
  if (!lines.length || !explanation) {
    error.value = '请填写至少一条实际退料量及退料原因。';
    return;
  }
  error.value = '';
  emit('confirm', { reason: explanation, lines });
}
</script>

<template>
  <NForm :disabled="busy" @submit.prevent="confirm">
    <NAlert v-if="error" type="error" class="mb-12px">{{ error }}</NAlert>
    <p class="mb-12px text-sm">原发料单 {{ issue.number }}。填写各分配的实际退料量，实物退回原批次和原库位。</p>
    <div class="mb-16px overflow-x-auto">
      <NTable size="small" class="min-w-720px">
        <thead><tr><th>物料</th><th>原批次</th><th>原库位</th><th>原发料流水</th><th>已发</th><th>已退</th><th>可退</th><th>实际退料量</th></tr></thead>
        <tbody>
          <tr v-for="(row, index) in allocations" :key="row.allocationId">
            <td>{{ row.specification?.materialCode }}</td>
            <td>{{ row.batchId.slice(0, 8).toUpperCase() }}</td>
            <td>{{ row.locationCode }}</td>
            <td :title="row.movementId">{{ row.movementId.slice(0, 8).toUpperCase() }}</td>
            <td>{{ row.quantity }} {{ row.specification?.unit }}</td>
            <td>{{ row.returnedQuantity }} {{ row.specification?.unit }}</td>
            <td>{{ row.returnableQuantity }} {{ row.specification?.unit }}</td>
            <td>
              <NInput v-model:value="quantities[row.allocationId]" class="w-110px"
                :disabled="busy || (Number(row.returnableQuantity) <= 0 && !quantities[row.allocationId])"
                :input-props="{ inputmode: 'decimal', 'aria-label': '实际退料量 ' + (index + 1) }" />
            </td>
          </tr>
        </tbody>
      </NTable>
    </div>
    <NFormItem label="退料原因" required>
      <NInput v-model:value="reason" type="textarea" :maxlength="500" :input-props="{ 'aria-label': '退料原因' }" />
    </NFormItem>
    <div class="flex justify-end gap-8px">
      <NButton :disabled="busy" @click="emit('close')">返回</NButton>
      <NButton type="primary" attr-type="submit" :loading="busy" :disabled="!hasReturnableStock">确认实际退料</NButton>
    </div>
  </NForm>
</template>
