<script setup lang="ts">
import { ref, watch } from 'vue';
import { fetchRequestStock } from '@/service/api/warehouse';
import type { MaterialRequestDraft, RegisteredMaterial } from '@/service/api/warehouse';
import { specificationLabel } from '../warehouse-shared';

const props = defineProps<{ departments: string[]; initialMaterial?: RegisteredMaterial; busy: boolean }>();
const emit = defineEmits<{ submit: [draft: MaterialRequestDraft]; close: [] }>();
const department = ref<string | null>(props.departments.length === 1 ? props.departments[0] ?? null : null);
const purpose = ref('');
const orderNumber = ref('');
const newLine = (material?: RegisteredMaterial) => ({ key: crypto.randomUUID(), material, quantity: '' });
const lines = ref([newLine(props.initialMaterial)]);
const keyword = ref('');
const specificationPage = ref(1);
const specificationPageSize = 20;
const specificationTotal = ref(0);
const matches = ref<RegisteredMaterial[]>([]);
const error = ref('');
const searchError = ref('');
const searching = ref(false);

function updateKeyword(value: string) {
  specificationPage.value = 1;
  keyword.value = value;
}

watch([keyword, specificationPage], async ([value, page], _previous, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  searching.value = true;
  searchError.value = '';
  const result = await fetchRequestStock({ keyword: value.trim(), page, size: specificationPageSize }, controller.signal);
  if (controller.signal.aborted) return;
  matches.value = result.data?.items ?? [];
  specificationTotal.value = result.data?.total ?? 0;
  if (result.error) searchError.value = '读取物料规格失败，请重试。';
  searching.value = false;
}, { immediate: true });

function options(selected?: RegisteredMaterial) {
  const visible = selected && !matches.value.some(row => row.specificationId === selected.specificationId)
    ? [selected, ...matches.value] : matches.value;
  return visible.map(({ specificationId, specification, availableQuantity }) => ({
    value: specificationId,
    label: specification.materialCode + ' · ' + specification.materialName + ' · ' + specificationLabel(specification)
      + ' · 可发 ' + availableQuantity + ' ' + specification.unit
  }));
}

function submit() {
  const selectedDepartment = department.value;
  if (!selectedDepartment || !purpose.value.trim()) {
    error.value = '请选择领料车间并填写用途。';
    return;
  }
  const items: MaterialRequestDraft['lines'] = [];
  for (const [index, line] of lines.value.entries()) {
    const quantity = line.quantity.trim();
    if (!line.material || !/^\d{1,12}(\.\d{1,3})?$/.test(quantity) || Number(quantity) <= 0) {
      error.value = '第 ' + (index + 1) + ' 行请选择物料，申请数量须大于零且最多三位小数。';
      return;
    }
    items.push({ specificationId: line.material.specificationId, quantity });
  }
  error.value = '';
  emit('submit', { department: selectedDepartment, purpose: purpose.value.trim(),
    productionOrderNo: orderNumber.value.trim(), lines: items });
}
</script>

<template>
  <NForm :disabled="busy" @submit.prevent="submit">
    <NAlert v-if="error || searchError" type="error" class="mb-16px">{{ error || searchError }}</NAlert>
    <div class="grid gap-x-16px sm:grid-cols-2">
      <NFormItem label="领料车间" required>
        <NSelect id="material-request-department" v-model:value="department" :disabled="departments.length === 1"
          placeholder="选择领料车间" :options="departments.map(value => ({ label: value, value }))" />
      </NFormItem>
      <NFormItem label="生产工单号">
        <NInput v-model:value="orderNumber" clearable :maxlength="64" :input-props="{ 'aria-label': '生产工单号' }" />
      </NFormItem>
    </div>
    <NFormItem label="用途" required>
      <NInput v-model:value="purpose" type="textarea" :maxlength="500" :input-props="{ 'aria-label': '领料用途' }" />
    </NFormItem>
    <NFormItem label="搜索物料规格">
      <NInput :value="keyword" clearable placeholder="物料编码或名称" :input-props="{ 'aria-label': '搜索物料规格' }"
        @update:value="updateKeyword" />
    </NFormItem>
    <NPagination v-if="specificationTotal > specificationPageSize" v-model:page="specificationPage"
      class="mb-12px" :item-count="specificationTotal" :page-size="specificationPageSize" />
    <div v-for="(line, index) in lines" :key="line.key" class="mb-8px flex flex-wrap items-start gap-x-12px sm:flex-nowrap">
      <NFormItem :label="'物料规格 ' + (index + 1)" required class="min-w-220px flex-1">
        <NSelect :id="'material-request-spec-' + (index + 1)" :value="line.material?.specificationId ?? null"
          clearable placeholder="选择物料规格" :options="options(line.material)" :loading="searching"
          @update:value="id => { if (id !== line.material?.specificationId) line.material = matches.find(row => row.specificationId === id); }" />
      </NFormItem>
      <NFormItem :label="line.material ? '申请数量（' + line.material.specification.unit + '）' : '申请数量'" required class="w-140px">
        <NInput v-model:value="line.quantity" :input-props="{ inputmode: 'decimal', 'aria-label': '申请数量 ' + (index + 1) }" />
      </NFormItem>
      <NButton v-if="lines.length > 1" text class="mt-32px" :disabled="busy" @click="lines.splice(index, 1)">移除</NButton>
    </div>
    <NButton dashed :disabled="busy || lines.length >= 100" @click="lines.push(newLine())">添加物料</NButton>
    <div class="mt-20px flex justify-end gap-8px">
      <NButton :disabled="busy" @click="emit('close')">取消</NButton>
      <NButton type="primary" attr-type="submit" :loading="busy">提交领料申请</NButton>
    </div>
  </NForm>
</template>
