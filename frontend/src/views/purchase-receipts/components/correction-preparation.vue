<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { fetchReceiptPreparation, saveReceiptPreparation } from '@/service/api/purchase';
import type { ReceiptPreparationProgress } from '@/service/api/purchase';
import { requestIds, warehouseTime } from '../../warehouse-shared';

const props = defineProps<{ receiptId: string; version: number; canPrepare: boolean; disabled: boolean }>();
const emit = defineEmits<{ progress: [ReceiptPreparationProgress | undefined]; busy: [boolean] }>();
const ids = requestIds();
const progress = ref<ReceiptPreparationProgress>();
const mode = ref<'start' | 'cancel'>();
const cancellingId = ref<string>();
const reason = ref('');
const error = ref('');
const loading = ref(false);
const saving = ref(false);
const refresh = ref(0);
const active = computed(() => progress.value?.preparation?.status === 'ACTIVE');
const statuses = { ACTIVE: '更正准备中', CANCELLED: '已取消准备', COMPLETED: '已撤销原正式版本' } as const;

function apply(value: ReceiptPreparationProgress | undefined) {
  progress.value = value;
  emit('progress', value);
}

watch([() => props.receiptId, () => props.version], () => {
  mode.value = undefined;
  ids.clear();
  apply(undefined);
});

watch([() => props.receiptId, () => props.version, refresh], async ([id], _, onCleanup) => {
  const abort = new AbortController();
  onCleanup(() => abort.abort());
  loading.value = true;
  error.value = '';
  const result = await fetchReceiptPreparation(id, abort.signal);
  if (abort.signal.aborted) return;
  loading.value = false;
  if (result.data) apply(result.data);
  else error.value = result.error?.response?.data?.message || '无法读取仓库处理进度。';
}, { immediate: true });

function open(next: 'start' | 'cancel') {
  cancellingId.value = next === 'cancel' ? progress.value?.preparation?.preparationId : undefined;
  mode.value = next;
  reason.value = '';
  error.value = '';
}

async function save() {
  if (!mode.value || props.disabled || saving.value || !reason.value.trim()) return;
  const { receiptId, version } = props;
  const operation = mode.value;
  const input = { version, reason: reason.value.trim(), preparationId: cancellingId.value };
  const key = operation + '-' + receiptId;
  saving.value = true;
  emit('busy', true);
  error.value = '';
  try {
    const result = await saveReceiptPreparation(receiptId, { ...input, requestId: ids.for(key, input) }, operation === 'cancel');
    if (props.receiptId !== receiptId || props.version !== version) return;
    if (result.data) {
      apply(result.data);
      ids.acknowledge(key, input);
      mode.value = undefined;
      refresh.value++;
    } else {
      error.value = result.error?.response?.data?.message || '操作结果未确认，可用相同原因重试。';
    }
  } finally {
    saving.value = false;
    emit('busy', false);
  }
}
</script>

<template>
  <section class="mt-16px space-y-8px" aria-label="正式到货更正准备">
    <div class="flex flex-wrap items-center justify-between gap-8px">
      <h3 class="m-0 text-base font-semibold">正式到货更正准备</h3>
      <div class="flex flex-wrap gap-8px">
        <NButton size="small" :loading="loading" :disabled="saving" @click="refresh++">刷新仓库进度</NButton>
        <NButton v-if="canPrepare && progress && !active" size="small" type="warning" secondary :disabled="disabled || saving"
          @click="open('start')">发起更正准备</NButton>
        <NButton v-if="canPrepare && active && !progress?.preparation?.reversalStarted" size="small" secondary :disabled="disabled || saving"
          @click="open('cancel')">取消更正准备</NButton>
      </div>
    </div>
    <NAlert v-if="error && !mode" type="error">{{ error }}</NAlert>
    <NAlert v-if="active" type="warning">
      更正准备中。相关批次暂停新入库和发料，仓管可继续办理实际退料、移回原库位和冲销。
      <span v-if="progress?.preparation?.reversalStarted">已发生入库冲销，须继续更正。</span>
    </NAlert>
    <template v-if="progress">
      <p v-if="canPrepare && (active || progress.confirmedInbounds || progress.reversedInbounds)" class="m-0 text-sm">
        正式版本 {{ progress.sourceVersion }} · 待冲销 {{ progress.confirmedInbounds }} 张 · 已冲销 {{ progress.reversedInbounds }} 张
      </p>
      <NAlert v-if="canPrepare && !active && (progress.confirmedInbounds || progress.reversedInbounds)" type="info">
        该磅单曾办理入库，请先发起更正准备再撤销原正式到货。
      </NAlert>
      <div v-if="progress.blockedLines.length" class="overflow-x-auto">
        <NTable size="small" class="min-w-640px">
          <thead><tr><th>入库单</th><th>原批次 / 库位</th><th>应冲销</th><th>原位账面</th><th>缺口</th><th>未退料</th><th>冻结</th></tr></thead>
          <tbody>
            <tr v-for="line in progress.blockedLines" :key="line.inboundId + line.batchId + line.locationId">
              <td>{{ line.inboundId.slice(0, 8).toUpperCase() }}</td>
              <td>{{ line.batchId.slice(0, 8).toUpperCase() }} / {{ line.locationCode }}</td>
              <td>{{ line.requiredQuantity }} {{ line.unit }}</td><td>{{ line.onHandQuantity }}</td>
              <td>{{ line.shortageQuantity }}</td><td>{{ line.unreturnedQuantity }}</td><td>{{ line.frozen ? '盘点中' : '—' }}</td>
            </tr>
          </tbody>
        </NTable>
      </div>
      <NAlert v-if="progress.remainingStock.length" type="warning">
        原批次仍有余额，请仓管盘点核实原因并按审核结果调整。
        <span v-for="row in progress.remainingStock" :key="row.batchId + row.locationId" class="mr-8px">
          {{ row.batchId.slice(0, 8).toUpperCase() }} / {{ row.locationCode }} · {{ row.quantity }} {{ row.unit }}
        </span>
      </NAlert>
      <ul v-if="progress.history.length" class="my-0 space-y-6px pl-18px text-sm">
        <li v-for="entry in progress.history" :key="entry.preparationId">
          版本 {{ entry.sourceVersion }} · {{ statuses[entry.status] }} · {{ entry.startedBy }} · {{ warehouseTime(entry.startedAt) }} · {{ entry.reason }}
          <div v-if="entry.finishedBy">{{ entry.finishedBy }} · {{ warehouseTime(entry.finishedAt) }} · {{ entry.finishReason }}</div>
        </li>
      </ul>
    </template>
    <NModal :show="Boolean(mode)" preset="card" :title="mode === 'cancel' ? '取消更正准备' : '发起更正准备'"
      class="max-w-[min(460px,calc(100vw-32px))]" :closable="!saving" :mask-closable="!saving" :close-on-esc="!saving"
      @update:show="show => { if (!show && !saving) mode = undefined; }">
      <NAlert v-if="error" type="error" class="mb-12px">{{ error }}</NAlert>
      <NForm :disabled="saving" @submit.prevent="save">
        <NFormItem label="办理原因" required>
          <NInput v-model:value="reason" type="textarea" :maxlength="200" :input-props="{ 'aria-label': '办理原因' }" />
        </NFormItem>
        <div class="flex justify-end gap-8px">
          <NButton :disabled="saving" @click="mode = undefined">返回</NButton>
          <NButton type="primary" attr-type="submit" :disabled="!reason.trim()" :loading="saving">
            {{ mode === 'cancel' ? '确认取消准备' : '确认发起准备' }}
          </NButton>
        </div>
      </NForm>
    </NModal>
  </section>
</template>
