<script setup lang="ts">
import type { StockMovement } from '@/service/api/warehouse';
import { computed } from 'vue';
import { RouterLink } from 'vue-router';
import { warehouseTime } from '@/views/warehouse-shared';

const props = defineProps<{ items: StockMovement[]; inspectSource?: boolean }>();
const emit = defineEmits<{ receipt: [receiptId: string, sourceVersion: number | null]; transfer: [transferId: string]; opening: [openingId: string] }>();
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
            <template v-if="movement.sourceType === 'PURCHASE_INBOUND' || movement.sourceType === 'INBOUND_REVERSAL'">
              <div class="flex flex-wrap items-center gap-x-8px">
                <RouterLink v-if="inspectSource" class="text-primary"
                  :to="{ path: '/warehouse-inbounds', query: { id: movement.sourceId } }">
                  {{ movement.sourceType === 'INBOUND_REVERSAL' ? '入库冲销' : '采购入库' }}
                </RouterLink>
                <span v-else>{{ movement.sourceType === 'INBOUND_REVERSAL' ? '入库冲销' : '采购入库' }}</span>
                <NButton v-if="inspectSource && movement.receiptId" text type="primary"
                  @click="emit('receipt', movement.receiptId, movement.sourceVersion)">
                  {{ movement.deliveryNo }}
                </NButton>
                <span v-else-if="movement.deliveryNo">{{ movement.deliveryNo }}</span>
              </div>
            </template>
            <RouterLink v-else-if="movement.sourceType === 'MATERIAL_ISSUE' && inspectSource" class="text-primary"
              :to="{ path: '/warehouse-material-requests', query: { issue: movement.sourceId, movement: movement.movementId } }">
              发料记录
            </RouterLink>
            <RouterLink v-else-if="movement.sourceType === 'MATERIAL_RETURN' && inspectSource" class="text-primary"
              :to="{ path: '/warehouse-material-requests', query: { materialReturn: movement.sourceId, movement: movement.movementId } }">
              退料记录
            </RouterLink>
            <RouterLink v-else-if="movement.sourceType === 'MATERIAL_ISSUE_REVERSAL' && inspectSource" class="text-primary"
              :to="{ path: '/warehouse-material-requests', query: { correction: movement.sourceId, movement: movement.movementId } }">
              发料更正
            </RouterLink>
            <template v-else-if="movement.sourceType === 'TRANSFER'">
              <NButton v-if="inspectSource" text type="primary" @click="emit('transfer', movement.sourceId)">
                移库{{ Number(movement.quantity) < 0 ? '出库' : '入库' }} · {{ movement.sourceId.slice(0, 8).toUpperCase() }}
              </NButton>
              <RouterLink v-else-if="movement.originCountId" class="text-primary"
                :to="{ path: '/warehouse-counts', query: { id: movement.originCountId } }">
                {{ movement.originCountNumber }}
              </RouterLink>
              <span v-else-if="movement.openingId">期初 · {{ movement.sourceNote }}</span>
              <span v-else>{{ movement.deliveryNo ?? '—' }}</span>
            </template>
            <template v-else-if="movement.countNumber">
              <RouterLink v-if="inspectSource" class="text-primary" :to="{ path: '/warehouse-counts', query: { id: movement.sourceId } }">
                {{ movement.countNumber }}
              </RouterLink>
              <span v-else>{{ movement.countNumber }}</span>
            </template>
            <NButton v-else-if="inspectSource && movement.receiptId" text type="primary"
              @click="emit('receipt', movement.receiptId, movement.sourceVersion)">
              {{ movement.deliveryNo }}
            </NButton>
            <NButton v-else-if="inspectSource && movement.openingId" text type="primary" @click="emit('opening', movement.openingId)">
              期初 · {{ movement.openingId.slice(0, 8).toUpperCase() }}
            </NButton>
            <span v-else-if="movement.openingId">期初 · {{ movement.sourceNote }}</span>
            <template v-else>{{ movement.deliveryNo ?? '—' }}</template>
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
