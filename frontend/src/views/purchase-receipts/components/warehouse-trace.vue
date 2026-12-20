<script setup lang="ts">
import { ref, watch } from 'vue';
import { fetchReceiptInbounds } from '@/service/api/warehouse';
import type { InboundDetail } from '@/service/api/warehouse';
import WarehouseMovements from '@/components/business/warehouse-movements.vue';

const props = defineProps<{ receiptId: string; receiptVersion: number }>();
const documents = ref<InboundDetail[]>([]);
const page = ref(1);
const size = 10;
const total = ref(0);
const loading = ref(false);
const error = ref('');

watch(() => props.receiptId, () => { page.value = 1; });
watch([() => props.receiptId, () => props.receiptVersion, page], async ([id, _version, currentPage], _previous, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  loading.value = true;
  documents.value = [];
  error.value = '';
  const result = await fetchReceiptInbounds(id, { page: currentPage, size }, controller.signal);
  if (controller.signal.aborted) return;
  loading.value = false;
  if (result.data) {
    documents.value = result.data.items;
    total.value = result.data.total;
  } else error.value = result.error?.response?.data?.message || '读取仓库入库记录失败。';
}, { immediate: true });
</script>

<template>
  <section class="mt-16px space-y-8px" aria-label="仓库入库记录">
    <h3 class="m-0 text-base font-semibold">仓库入库记录</h3>
    <NAlert v-if="error" type="error">{{ error }}</NAlert>
    <NSpin :show="loading">
      <WarehouseMovements v-if="documents.length" :items="documents.flatMap(doc => doc.movements)" />
      <p v-else-if="!loading && !error" class="m-0 text-sm text-gray-500">暂无已确认入库。</p>
    </NSpin>
    <NPagination v-if="total > size" v-model:page="page" :item-count="total" :page-size="size" />
  </section>
</template>
