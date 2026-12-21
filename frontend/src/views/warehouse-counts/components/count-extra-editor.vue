<script setup lang="ts">
import { ref, watch } from 'vue';
import type { CountExtraInput } from '@/service/api/warehouse';

const show = defineModel<boolean>('show', { required: true });
const emit = defineEmits<{ add: [line: CountExtraInput] }>();
const problem = ref('');
const empty = () => ({
  materialCode: '', materialName: '', unit: 'T', material: '', grade: '',
  widthMm: '', thicknessMm: '', widthToleranceMm: '', thicknessToleranceMm: '',
  quantity: '', reason: ''
});
const form = ref(empty());
const decimal = /^[0-9]{1,12}(\.[0-9]{1,3})?$/;

watch(show, open => {
  if (!open) return;
  form.value = empty();
  problem.value = '';
});

function add() {
  const { materialCode, materialName, unit, material, grade, widthMm, thicknessMm, widthToleranceMm, thicknessToleranceMm,
    quantity, reason } = form.value;
  const amount = quantity.trim();
  if (!materialCode.trim() || !materialName.trim() || !unit.trim() || !reason.trim()) {
    problem.value = '请填写物料编码、名称、单位和发现原因。';
    return;
  }
  if (!decimal.test(amount) || Number(amount) <= 0) {
    problem.value = '账外数量须大于零，且最多三位小数。';
    return;
  }
  const dimensions = [widthMm, thicknessMm, widthToleranceMm, thicknessToleranceMm].map(value => value.trim());
  if (dimensions.some(value => value && !decimal.test(value)) || dimensions.slice(0, 2).some(value => value && Number(value) === 0)) {
    problem.value = '请核对尺寸和公差，宽度和厚度须大于零。';
    return;
  }
  emit('add', {
    specification: {
      materialCode: materialCode.trim(), materialName: materialName.trim(), unit: unit.trim(),
      material: material.trim() || null, grade: grade.trim() || null,
      widthMm: dimensions[0] || null, thicknessMm: dimensions[1] || null,
      widthToleranceMm: dimensions[2] || null, thicknessToleranceMm: dimensions[3] || null
    },
    actualQuantity: amount,
    reason: reason.trim()
  });
  show.value = false;
}
</script>

<template>
  <NModal v-model:show="show" preset="card" title="登记账外实物" class="max-w-[min(600px,calc(100vw-32px))]">
    <NAlert v-if="problem" type="error" class="mb-12px">{{ problem }}</NAlert>
    <NForm @submit.prevent="add">
      <div class="grid gap-x-12px sm:grid-cols-2">
        <NFormItem label="物料编码">
          <NInput v-model:value="form.materialCode" :maxlength="64" :input-props="{ 'aria-label': '账外物料编码' }" />
        </NFormItem>
        <NFormItem label="物料名称">
          <NInput v-model:value="form.materialName" :maxlength="120" :input-props="{ 'aria-label': '账外物料名称' }" />
        </NFormItem>
        <NFormItem label="实盘数量">
          <NInput v-model:value="form.quantity" inputmode="decimal" :input-props="{ 'aria-label': '账外实盘数量' }" />
        </NFormItem>
        <NFormItem label="单位">
          <NInput v-model:value="form.unit" :maxlength="20" :input-props="{ 'aria-label': '账外物料单位' }" />
        </NFormItem>
        <NFormItem label="材质"><NInput v-model:value="form.material" :maxlength="80" /></NFormItem>
        <NFormItem label="牌号"><NInput v-model:value="form.grade" :maxlength="80" /></NFormItem>
        <NFormItem label="宽度（mm）"><NInput v-model:value="form.widthMm" inputmode="decimal" /></NFormItem>
        <NFormItem label="厚度（mm）"><NInput v-model:value="form.thicknessMm" inputmode="decimal" /></NFormItem>
        <NFormItem label="宽公差（mm）"><NInput v-model:value="form.widthToleranceMm" inputmode="decimal" /></NFormItem>
        <NFormItem label="厚公差（mm）"><NInput v-model:value="form.thicknessToleranceMm" inputmode="decimal" /></NFormItem>
      </div>
      <NFormItem label="发现原因">
        <NInput v-model:value="form.reason" type="textarea" :maxlength="200" :input-props="{ 'aria-label': '账外实物发现原因' }" />
      </NFormItem>
      <div class="flex justify-end">
        <NButton type="primary" attr-type="submit">添加账外实物</NButton>
      </div>
    </NForm>
  </NModal>
</template>
