<script setup lang="ts">
import { computed, ref, watch } from 'vue';
import { fetchRegisteredSpecifications } from '@/service/api/warehouse';
import type { MaterialSpecification, OpeningDraft, WarehouseLocation } from '@/service/api/warehouse';
import { specificationLabel } from '../warehouse-shared';

defineProps<{ locations: WarehouseLocation[]; saving: boolean }>();
const emit = defineEmits<{ save: [input: OpeningDraft]; cancel: [] }>();
const locationId = ref<string | null>(null);
const quantity = ref('');
const sourceNote = ref('');
const error = ref('');
const mode = ref<'new' | 'existing'>('new');
const form = ref({
  materialCode: '', materialName: '', unit: 'T', material: '', grade: '',
  widthMm: '', thicknessMm: '', widthToleranceMm: '', thicknessToleranceMm: ''
});
const keyword = ref('');
const matches = ref<Array<{ specificationId: string; specification: MaterialSpecification }>>([]);
const selected = ref<(typeof matches.value)[number]>();
const options = computed(() => {
  const choices = selected.value && !matches.value.some(row => row.specificationId === selected.value?.specificationId)
    ? [selected.value, ...matches.value] : matches.value;
  return choices.map(({ specificationId, specification }) => ({ value: specificationId,
    label: specification.materialCode + ' · ' + specification.materialName + ' · ' + specificationLabel(specification) }));
});
const specLoading = ref(false);
const specError = ref('');
const decimal = /^[0-9]{1,12}(\.[0-9]{1,3})?$/;

watch([mode, keyword], async ([choice, search], _previous, onCleanup) => {
  if (choice !== 'existing') return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  specLoading.value = true;
  specError.value = '';
  const result = await fetchRegisteredSpecifications(search.trim(), controller.signal);
  if (controller.signal.aborted) return;
  specLoading.value = false;
  matches.value = result.data?.items ?? [];
  if (result.error) specError.value = '读取物料规格失败，请重新搜索。';
});

function save() {
  const amount = quantity.value.trim();
  if (!locationId.value || !sourceNote.value.trim()) {
    error.value = '请选择库位并填写批次来源。';
    return;
  }
  if (!decimal.test(amount) || Number(amount) <= 0) {
    error.value = '期初数量须大于零，且最多三位小数。';
    return;
  }
  const common = { locationId: locationId.value, quantity: amount, sourceNote: sourceNote.value.trim() };
  if (mode.value === 'existing') {
    if (!selected.value) {
      error.value = '请选择已有物料规格。';
      return;
    }
    error.value = '';
    emit('save', { ...common, specificationId: selected.value.specificationId });
    return;
  }
  const { materialCode, materialName, unit, material, grade, widthMm, thicknessMm, widthToleranceMm, thicknessToleranceMm } = form.value;
  if (!materialCode.trim() || !materialName.trim() || !unit.trim()) {
    error.value = '请填写物料编码、名称和单位。';
    return;
  }
  const dimensions = [widthMm, thicknessMm, widthToleranceMm, thicknessToleranceMm].map(value => value.trim());
  if (dimensions.some(value => value && !decimal.test(value)) || dimensions.slice(0, 2).some(value => value && Number(value) === 0)) {
    error.value = '请核对尺寸和公差，宽度和厚度须大于零。';
    return;
  }
  error.value = '';
  emit('save', { ...common, specification: {
    materialCode: materialCode.trim(), materialName: materialName.trim(), unit: unit.trim(),
    material: material.trim() || null, grade: grade.trim() || null, widthMm: dimensions[0] || null,
    thicknessMm: dimensions[1] || null, widthToleranceMm: dimensions[2] || null, thicknessToleranceMm: dimensions[3] || null
  } });
}
</script>

<template>
  <NForm :disabled="saving" @submit.prevent="save">
    <NAlert v-if="error" type="error" class="mb-16px">{{ error }}</NAlert>
    <NFormItem label="物料规格">
      <NRadioGroup v-model:value="mode">
        <NRadioButton value="new">登记新规格</NRadioButton>
        <NRadioButton value="existing">选择已有规格</NRadioButton>
      </NRadioGroup>
    </NFormItem>
    <NFormItem v-if="mode === 'existing'" label="已有规格" required>
      <NSelect id="opening-specification" :value="selected?.specificationId ?? null" :options="options" :loading="specLoading"
        filterable remote clearable placeholder="按物料编码或名称搜索" @search="keyword = $event"
        @update:value="id => selected = matches.find(row => row.specificationId === id)" />
    </NFormItem>
    <NAlert v-if="mode === 'existing' && specError" type="error" class="mb-16px">{{ specError }}</NAlert>
    <div v-if="mode === 'new'" class="grid gap-x-12px sm:grid-cols-2">
      <NFormItem label="物料编码" required>
        <NInput v-model:value="form.materialCode" :maxlength="64" :input-props="{ 'aria-label': '期初物料编码' }" />
      </NFormItem>
      <NFormItem label="物料名称" required>
        <NInput v-model:value="form.materialName" :maxlength="120" :input-props="{ 'aria-label': '期初物料名称' }" />
      </NFormItem>
      <NFormItem label="单位" required><NInput v-model:value="form.unit" :maxlength="20" :input-props="{ 'aria-label': '单位' }" /></NFormItem>
      <NFormItem label="材质"><NInput v-model:value="form.material" :maxlength="80" /></NFormItem>
      <NFormItem label="牌号"><NInput v-model:value="form.grade" :maxlength="80" /></NFormItem>
      <NFormItem label="宽度（mm）"><NInput v-model:value="form.widthMm" inputmode="decimal" /></NFormItem>
      <NFormItem label="厚度（mm）"><NInput v-model:value="form.thicknessMm" inputmode="decimal" /></NFormItem>
      <NFormItem label="宽公差（mm）"><NInput v-model:value="form.widthToleranceMm" inputmode="decimal" /></NFormItem>
      <NFormItem label="厚公差（mm）"><NInput v-model:value="form.thicknessToleranceMm" inputmode="decimal" /></NFormItem>
    </div>
    <NFormItem label="库位" required>
      <NSelect id="opening-location" v-model:value="locationId" filterable placeholder="选择实物所在库位"
        :options="locations.map(row => ({ value: row.locationId, label: row.code + ' · ' + row.name + (row.frozen ? '（盘点冻结）' : '') }))" />
    </NFormItem>
    <NFormItem :label="'期初数量（' + ((mode === 'existing' ? selected?.specification.unit : form.unit) || '单位') + '）'" required>
      <NInput v-model:value="quantity" inputmode="decimal" :input-props="{ 'aria-label': '期初数量' }" />
    </NFormItem>
    <NFormItem label="批次来源" required>
      <NInput v-model:value="sourceNote" type="textarea" :maxlength="500" placeholder="旧台账号、实物标签或清点说明"
        :input-props="{ 'aria-label': '期初批次来源' }" />
    </NFormItem>
    <div class="flex justify-end gap-8px">
      <NButton :disabled="saving" @click="emit('cancel')">返回</NButton>
      <NButton type="primary" attr-type="submit" :loading="saving">保存期初草稿</NButton>
    </div>
  </NForm>
</template>
