<script setup lang="ts">
import type { StockMovement } from '@/service/api/warehouse';
import { computed } from 'vue';
import { RouterLink } from 'vue-router';
import { warehouseTime } from '@/views/warehouse-shared';

const props = defineProps<{ items: StockMovement[]; inspectSource?: boolean }>();
const emit = defineEmits<{ receipt: [receiptId: string] }>();
const hasAdjustments = computed(() => props.items.some(item => item.reason));
</script>

<template>
  <div class="overflow-x-auto">
    <NTable size="small" :single-line="false">
      <thead>
        <tr>
          <th scope="col">记账时间</th>
          <th scope="col">物料</th>
          <th scope="col">来源</th>
          <th scope="col">库位</th>
          <th scope="col">变动数量</th>
          <th scope="col">变动后余额</th>
          <th scope="col">操作人</th>
          <th v-if="hasAdjustments" scope="col">调整原因</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="movement in items" :key="movement.movementId">
          <td class="whitespace-nowrap">{{ warehouseTime(movement.occurredAt) }}</td>
          <td>{{ movement.specification.materialName }}</td>
          <td>
            <RouterLink v-if="inspectSource && movement.countNumber" class="text-primary" :to="{ path: '/warehouse-counts', query: { id: movement.sourceId } }">
              {{ movement.countNumber }}
            </RouterLink>
            <NButton v-else-if="inspectSource && movement.receiptId" text type="primary" @click="emit('receipt', movement.receiptId)">
              {{ movement.deliveryNo }}
            </NButton>
            <template v-else>{{ movement.countNumber ?? movement.deliveryNo ?? '—' }}</template>
          </td>
          <td class="whitespace-nowrap">{{ movement.locationCode }} · {{ movement.locationName }}</td>
          <td class="whitespace-nowrap">{{ movement.quantity }} {{ movement.specification.unit }}</td>
          <td class="whitespace-nowrap">{{ movement.balanceAfter }} {{ movement.specification.unit }}</td>
          <td>{{ movement.actorName }}</td>
          <td v-if="hasAdjustments">{{ movement.reason ?? '—' }}</td>
        </tr>
      </tbody>
    </NTable>
  </div>
</template>
