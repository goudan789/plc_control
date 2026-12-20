<script setup lang="ts">
import { computed } from 'vue';
import { contractStatusLabels } from '@/constants/purchase';
import type { ContractDetail } from '@/service/api/purchase';
import { useThemeStore } from '@/store/modules/theme';
import { formatReceiptQuantity as amount } from '../format-quantity';

const props = defineProps<{ contract: ContractDetail }>();
const theme = useThemeStore();
const percentage = new Intl.NumberFormat('zh-CN', { style: 'percent', maximumFractionDigits: 1 });

const receiptBars = computed(() => props.contract.receiptProgress.map(progress => {
  const signed = Number(progress.signedQuantity);
  const received = Number(progress.acceptedQuantity);
  return { ...progress, ratio: signed > 0 ? received / signed : 0 };
}));

const coils = computed(() => {
  const lines = props.contract.lines;
  const allocations = lines.flatMap(line => line.allocations);
  const signed = allocations.length && allocations.every(part => part.coilCount !== null)
    ? allocations.reduce((sum, part) => sum + (part.coilCount ?? 0), 0) : null;
  const received = lines.some(line => line.acceptedCoilCount !== null)
    ? lines.reduce((sum, line) => sum + (line.acceptedCoilCount ?? 0), 0) : null;
  const complete = lines.every(line => line.coilCountComplete);
  return {
    signed, received, complete,
    ratio: signed && complete ? (received ?? 0) / signed : null
  };
});

function barValue(ratio: number) {
  return Math.min(100, Math.round(ratio * 1000) / 10);
}
</script>

<template>
  <section class="border border-solid rounded-8px px-16px py-14px" aria-label="合同到货进度"
    :style="{ borderColor: 'var(--n-border-color)' }">
    <div class="mb-14px flex flex-wrap items-center justify-between gap-8px">
      <div class="flex flex-wrap items-center gap-8px">
        <h3 class="font-600">{{ contract.number }}</h3>
        <NTag size="small" :bordered="false" :type="contract.status === 'ACTIVE' ? 'success' : 'default'">
          {{ contractStatusLabels[contract.status] }}
        </NTag>
        <span class="text-13px">{{ contract.supplierName }}</span>
      </div>
      <RouterLink class="text-primary text-13px"
        :to="{ path: '/purchase-contracts', query: { id: contract.contractId } }">查看合同</RouterLink>
    </div>

    <div v-for="progress in receiptBars" :key="progress.unit" class="mb-12px">
      <div class="mb-4px flex flex-wrap items-baseline justify-between gap-x-12px gap-y-2px text-13px">
        <p>正式到货 <strong class="text-16px tabular-nums">{{ amount(progress.acceptedQuantity) }}</strong>
          / {{ amount(progress.signedQuantity) }} {{ progress.unit }}</p>
        <strong class="font-600 tabular-nums">{{ percentage.format(progress.ratio) }}</strong>
      </div>
      <NProgress type="line" :percentage="barValue(progress.ratio)" :height="10" :show-indicator="false"
        :color="progress.ratio > 1 ? '#c77720' : theme.themeColor" :aria-label="'正式到货进度 ' + progress.unit" />
      <p class="mt-5px flex flex-wrap gap-x-12px text-13px">
        <span>{{ contract.status === 'CLOSED' ? '差额' : '待到' }} {{ amount(progress.outstandingQuantity) }} {{ progress.unit }}</span>
        <span v-if="progress.excessQuantity !== '0.000'" class="text-warning">
          超收 {{ amount(progress.excessQuantity) }} {{ progress.unit }}
        </span>
      </p>
    </div>

    <div v-if="coils.signed !== null || coils.received !== null" class="mb-12px text-13px">
      <div v-if="coils.ratio !== null" class="mb-4px flex flex-wrap items-baseline justify-between gap-8px">
        <p>实收卷数 <strong class="text-16px tabular-nums">{{ amount(coils.received ?? 0) }}</strong> / {{ amount(coils.signed ?? 0) }} 卷</p>
        <strong class="font-600 tabular-nums">{{ percentage.format(coils.ratio) }}</strong>
      </div>
      <NProgress v-if="coils.ratio !== null" type="line" :percentage="barValue(coils.ratio)" :height="8" :show-indicator="false"
        :color="coils.ratio > 1 ? '#c77720' : '#388874'" aria-label="实收卷数进度" />
      <p v-else class="flex flex-wrap gap-x-12px">
        <span v-if="coils.received !== null">已登记实收 {{ amount(coils.received) }} 卷</span>
        <span v-if="coils.signed !== null">签约 {{ amount(coils.signed) }} 卷</span>
        <span v-if="!coils.complete">实收卷数统计不全</span>
      </p>
    </div>

    <NCollapse>
      <NCollapseItem title="查看合同明细" name="contract-lines">
        <div class="overflow-x-auto">
          <NTable size="small" :single-line="false" class="min-w-570px">
            <thead>
              <tr><th scope="col">物料</th><th scope="col">牌号</th><th scope="col">宽 / 厚（mm）</th><th scope="col">签约</th><th scope="col">正式到货</th></tr>
            </thead>
            <tbody>
              <tr v-for="line in contract.lines" :key="line.contractLineId">
                <th scope="row">{{ line.product.materialName }} · {{ line.product.specification.materialCode }}</th>
                <td>{{ line.product.specification.grade || '—' }}</td>
                <td>{{ line.product.specification.widthMm || '—' }} / {{ line.product.specification.thicknessMm || '—' }}</td>
                <td>{{ amount(line.quantity) }} {{ line.product.specification.unit }}</td>
                <td>{{ amount(line.acceptedQuantity) }} {{ line.product.specification.unit }}</td>
              </tr>
            </tbody>
          </NTable>
        </div>
      </NCollapseItem>
    </NCollapse>
  </section>
</template>
