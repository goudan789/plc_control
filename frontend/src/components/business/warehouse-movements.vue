<script setup lang="ts">
import type { StockMovement } from '@/service/api/warehouse';
import { warehouseTime } from '@/views/warehouse-shared';

defineProps<{ items: StockMovement[]; inspectReceipt?: boolean }>();
const emit = defineEmits<{ receipt: [receiptId: string] }>();
</script>

<template>
  <div class="overflow-x-auto">
    <NTable size="small" :single-line="false">
      <thead>
        <tr>
          <th scope="col">入库时间</th>
          <th scope="col">物料</th>
          <th scope="col">磅单号</th>
          <th scope="col">库位</th>
          <th scope="col">变动数量</th>
          <th scope="col">变动后余额</th>
          <th scope="col">操作人</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="movement in items" :key="movement.movementId">
          <td class="whitespace-nowrap">{{ warehouseTime(movement.occurredAt) }}</td>
          <td>{{ movement.specification.materialName }}</td>
          <td>
            <NButton v-if="inspectReceipt" text type="primary" @click="emit('receipt', movement.receiptId)">{{ movement.deliveryNo }}</NButton>
            <template v-else>{{ movement.deliveryNo }}</template>
          </td>
          <td class="whitespace-nowrap">{{ movement.locationCode }} · {{ movement.locationName }}</td>
          <td class="whitespace-nowrap">{{ movement.quantity }} {{ movement.specification.unit }}</td>
          <td class="whitespace-nowrap">{{ movement.balanceAfter }} {{ movement.specification.unit }}</td>
          <td>{{ movement.actorName }}</td>
        </tr>
      </tbody>
    </NTable>
  </div>
</template>
