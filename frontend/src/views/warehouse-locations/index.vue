<script setup lang="ts">
import { h, onMounted, ref } from 'vue';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { createLocation, fetchWarehouseLocations, renameLocation } from '@/service/api/warehouse';
import type { WarehouseLocation } from '@/service/api/warehouse';
import { requestIds } from '../warehouse-shared';

const rows = ref<WarehouseLocation[]>([]);
const busy = ref(false);
const saving = ref(false);
const page = ref(1);
const display = ref(false);
const current = ref<WarehouseLocation>();
const form = ref({ code: '', name: '' });
const error = ref('');
const problem = ref('');
const ids = requestIds();

function open(row?: WarehouseLocation) {
  current.value = row;
  form.value = { code: row?.code ?? '', name: row?.name ?? '' };
  problem.value = '';
  ids.clear();
  display.value = true;
}

const columns: DataTableColumns<WarehouseLocation> = [
  { title: '库位编码', key: 'code', minWidth: 150 },
  { title: '库位名称', key: 'name', minWidth: 170 },
  { title: '状态', key: 'frozen', width: 120, render: row =>
    h(NTag, { size: 'small', type: row.frozen ? 'warning' : 'success' }, () => row.frozen ? '盘点冻结' : '可用') },
  { title: '操作', key: 'edit', width: 100, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => open(row) }, () => '改名称') }
];

async function load() {
  busy.value = true;
  error.value = '';
  const result = await fetchWarehouseLocations();
  busy.value = false;
  if (result.data) rows.value = result.data;
  else error.value = result.error?.response?.data?.message || '读取库位失败。';
}

async function save() {
  const name = form.value.name.trim();
  const code = form.value.code.trim();
  if (!name || !code) {
    problem.value = '请填写库位编码和名称。';
    return;
  }
  problem.value = '';
  saving.value = true;
  const existing = current.value;
  const result = existing
    ? await renameLocation(existing.locationId, {
      name, version: existing.version, requestId: ids.for('rename', { name, version: existing.version })
    })
    : await createLocation({ code, name, requestId: ids.for('create', { code, name }) });
  saving.value = false;
  if (!result.data) {
    problem.value = result.error?.response?.data?.message || '保存库位失败。';
    return;
  }
  display.value = false;
  window.$message?.success('库位已保存');
  await load();
}

onMounted(load);
</script>

<template>
  <NCard title="库位管理">
    <template #header-extra><NButton type="primary" @click="open()">新增库位</NButton></template>
    <NAlert v-if="error" type="error" class="mb-12px">
      {{ error }} <NButton text type="primary" @click="load">重试</NButton>
    </NAlert>
    <NDataTable :columns="columns" :data="rows" :loading="busy" :scroll-x="550"
      :pagination="{ page, pageSize: 20, onChange: next => page = next }" />
  </NCard>
  <NModal v-model:show="display" preset="card" class="max-w-[min(420px,calc(100vw-32px))]"
    :title="current ? '修改库位名称' : '新增库位'" :closable="!saving" :mask-closable="!saving">
    <NAlert v-if="problem" type="error" class="mb-12px">{{ problem }}</NAlert>
    <NForm :disabled="saving" @submit.prevent="save">
      <NFormItem label="库位编码">
        <NInput v-model:value="form.code" :disabled="Boolean(current)" :maxlength="40" placeholder="例如 A01"
          :input-props="{ 'aria-label': '库位编码' }" />
      </NFormItem>
      <NFormItem label="库位名称">
        <NInput v-model:value="form.name" :maxlength="100" placeholder="例如 原料一区"
          :input-props="{ 'aria-label': '库位名称' }" />
      </NFormItem>
      <div class="flex justify-end"><NButton type="primary" attr-type="submit" :loading="saving">保存库位</NButton></div>
    </NForm>
  </NModal>
</template>
