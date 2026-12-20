<script setup lang="ts">
import { computed } from 'vue';
import { contractStatusLabels } from '@/constants/purchase';
import type { ContractDetail } from '@/service/api/purchase';
import { formatReceiptQuantity as amount } from '../format-quantity';

const props = defineProps<{ contract: ContractDetail }>();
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
  <section aria-label="合同到货进度">
    <div class="delivery-board">
      <header class="board-header">
        <div class="min-w-0">
          <div class="contract-heading">
            <h2>{{ contract.number }}</h2>
            <span class="contract-status" :class="{ 'is-active': contract.status === 'ACTIVE' }">
              {{ contractStatusLabels[contract.status] }}
            </span>
          </div>
          <p class="supplier-name">{{ contract.supplierName }}</p>
        </div>
        <RouterLink class="contract-link" :to="{ path: '/purchase-contracts', query: { id: contract.contractId } }">
          查看合同 <span aria-hidden="true">↗</span>
        </RouterLink>
      </header>

      <div v-for="progress in receiptBars" :key="progress.unit" class="weight-panel">
        <div class="readout">
          <div>
            <p class="measurement-label">正式到货</p>
            <p class="weight-reading">
              <strong>{{ amount(progress.acceptedQuantity) }}</strong>
              <span>/ {{ amount(progress.signedQuantity) }} {{ progress.unit }}</span>
            </p>
          </div>
          <div class="weight-summary">
            <strong class="completion" :class="{ 'is-excess': progress.ratio > 1 }">{{ percentage.format(progress.ratio) }}</strong>
            <p>{{ contract.status === 'CLOSED' ? '差额' : '待到' }} {{ amount(progress.outstandingQuantity) }} {{ progress.unit }}</p>
            <p v-if="progress.excessQuantity !== '0.000'" class="is-excess">超收 {{ amount(progress.excessQuantity) }} {{ progress.unit }}</p>
          </div>
        </div>
        <div class="progress-track">
          <NProgress type="line" :percentage="barValue(progress.ratio)" :height="11" :border-radius="2" :fill-border-radius="2"
            :show-indicator="false" rail-color="#2a4054" :color="progress.ratio > 1 ? '#ffbe73' : '#57d9d2'"
            :aria-label="'正式到货进度 ' + progress.unit" />
        </div>
        <div class="progress-scale" aria-hidden="true">
          <span>0</span><span>25%</span><span>50%</span><span>75%</span><span>100%</span>
        </div>
      </div>

      <div v-if="coils.ratio !== null" class="coil-panel">
        <p>实收卷数 <strong>{{ amount(coils.received ?? 0) }}</strong> / {{ amount(coils.signed ?? 0) }} 卷</p>
        <NProgress type="line" :percentage="barValue(coils.ratio)" :height="6" :border-radius="2" :fill-border-radius="2"
          :show-indicator="false" rail-color="#2a4054" :color="coils.ratio > 1 ? '#ffbe73' : '#82aefb'" aria-label="实收卷数进度" />
        <strong :class="{ 'is-excess': coils.ratio > 1 }">{{ percentage.format(coils.ratio) }}</strong>
      </div>
      <p v-else-if="coils.signed !== null || coils.received !== null" class="coil-note">
        <span v-if="coils.received !== null">已登记实收 {{ amount(coils.received) }} 卷</span>
        <span v-if="coils.signed !== null">签约 {{ amount(coils.signed) }} 卷</span>
        <span v-if="!coils.complete">实收卷数统计不全</span>
      </p>
    </div>

    <NCollapse class="contract-lines">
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

<style scoped>
.delivery-board {
  --board-muted: #a6bbcd;
  --board-line: #30485b;
  --board-accent: #82e9e3;
  padding: clamp(16px, 3vw, 26px);
  color: #eef8ff;
  border: 1px solid #2b455b;
  border-radius: 10px;
  background: linear-gradient(105deg, #13283a 40%, #19344a);
}

.board-header, .contract-heading, .readout {
  display: flex;
  align-items: flex-start;
  gap: 10px;
}

.board-header, .readout {
  justify-content: space-between;
}

.contract-heading {
  align-items: center;
  flex-wrap: wrap;
}

.contract-heading h2 {
  font-size: 17px;
  font-weight: 650;
  overflow-wrap: anywhere;
}

.supplier-name, .measurement-label, .weight-summary p, .coil-note {
  color: var(--board-muted);
  font-size: 13px;
}

.supplier-name {
  margin-top: 4px;
}

.contract-status {
  padding: 1px 7px;
  border: 1px solid var(--board-line);
  border-radius: 4px;
  color: var(--board-muted);
  font-size: 12px;
}

.contract-status.is-active {
  color: var(--board-accent);
  border-color: #39716e;
  background: #21494b;
}

.contract-link {
  flex-shrink: 0;
  color: #b0e5f8;
  font-size: 13px;
  text-underline-offset: 3px;
}

.contract-link:hover { text-decoration: underline; }

.weight-panel {
  border-top: 1px solid var(--board-line);
  margin-top: 14px;
  padding-top: 14px;
}

.weight-reading, .completion, .progress-scale, .coil-panel {
  font-variant-numeric: tabular-nums;
}

.weight-reading {
  display: flex;
  flex-wrap: wrap;
  align-items: baseline;
  gap: 3px 8px;
  margin: 1px 0 12px;
}

.weight-reading strong {
  font-size: clamp(26px, 4vw, 48px);
  font-weight: 670;
  letter-spacing: -0.05em;
  line-height: 1.15;
  overflow-wrap: anywhere;
}

.weight-reading span {
  color: var(--board-muted);
  font-size: clamp(12px, 2vw, 16px);
}

.weight-summary {
  flex: 0 0 auto;
  text-align: right;
}

.completion {
  display: block;
  color: var(--board-accent);
  font-size: clamp(20px, 3vw, 30px);
  font-weight: 650;
  line-height: 1.15;
}

.weight-summary p { margin-top: 3px; }
.is-excess { color: #ffbe73 !important; }

.progress-track { position: relative; }

.progress-track::after {
  position: absolute;
  inset: 0;
  background: repeating-linear-gradient(to right, transparent 0, transparent calc(25% - 1px), #11293c 25%);
  content: '';
  pointer-events: none;
}

.progress-scale {
  display: flex;
  justify-content: space-between;
  margin-top: 4px;
  color: var(--board-muted);
  font-size: 11px;
}

.coil-panel, .coil-note {
  border-top: 1px solid var(--board-line);
  margin-top: 12px;
  padding-top: 12px;
}

.coil-panel {
  display: grid;
  grid-template-columns: minmax(125px, auto) 1fr auto;
  align-items: center;
  gap: 12px;
  color: var(--board-muted);
  font-size: 13px;
}

.coil-panel strong { color: #eef8ff; }
.coil-note { display: flex; flex-wrap: wrap; gap: 4px 12px; }
.contract-lines { margin-top: 12px; }

@media (max-width: 530px) {
  .readout { flex-wrap: wrap; gap: 2px 10px; }
  .weight-summary { flex: 1 1 auto; margin-bottom: 8px; }
  .coil-panel { grid-template-columns: 1fr auto; gap: 6px 10px; }
  .coil-panel :deep(.n-progress) { grid-area: 2 / 1 / 3 / -1; }
}
</style>
