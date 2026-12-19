<script setup lang="ts">
import { computed, h, onUnmounted, reactive, ref } from 'vue';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { purchaseBuyer } from '@/constants/access';
import { createSupplier, fetchSuppliers, updateSupplier } from '@/service/api/purchase';
import type { Supplier, SupplierFilters, SupplierInput } from '@/service/api/purchase';
import { useAuthStore } from '@/store/modules/auth';

const auth = useAuthStore();
const canEdit = computed(() => auth.userInfo.roles.includes(purchaseBuyer));
const pageSize = 20;
const rows = ref<Supplier[]>([]);
const page = ref(1);
const total = ref(0);
const keyword = ref('');
const type = ref('');
const status = ref<string | null>(null);
let filters: SupplierFilters = {};
let pendingList: AbortController | undefined;
const pending = ref(false);
const listError = ref('');
const open = ref(false);
const saving = ref(false);
const selected = ref<Supplier>();
const active = ref(true);
const formError = ref('');
const fieldErrors = ref<Partial<Record<keyof SupplierInput, string>>>({});
const form = reactive<SupplierInput>({
  code: '', name: '', type: '', creditGrade: '', contactName: '', phone: '', address: '', note: ''
});
const fields: { key: keyof SupplierInput; label: string; limit: number; required?: boolean }[] = [
  { key: 'code', label: '供应商编码', limit: 32, required: true },
  { key: 'name', label: '供应商名称', limit: 120, required: true },
  { key: 'type', label: '供应商类型', limit: 40, required: true },
  { key: 'creditGrade', label: '信用等级', limit: 16 },
  { key: 'contactName', label: '联系人', limit: 80 },
  { key: 'phone', label: '联系电话', limit: 40 },
  { key: 'address', label: '地址', limit: 240 },
  { key: 'note', label: '备注', limit: 500 }
];
const statusOptions = [{ label: '启用', value: 'active' }, { label: '停用', value: 'inactive' }];
const drawerTitle = computed(() => {
  if (!selected.value) return '新增供应商';
  return canEdit.value ? '编辑供应商' : '供应商详情';
});

const columns: DataTableColumns<Supplier> = [
  {
    title: '编码', key: 'code', width: 150,
    render: row => h(NButton, { text: true, type: 'primary', onClick: () => openSupplier(row) }, () => row.code)
  },
  { title: '供应商名称', key: 'name', minWidth: 180, ellipsis: { tooltip: true } },
  { title: '类型', key: 'type', width: 130, ellipsis: { tooltip: true } },
  { title: '信用等级', key: 'creditGrade', width: 96, render: row => row.creditGrade || '—' },
  { title: '联系人', key: 'contactName', width: 105, render: row => row.contactName || '—' },
  { title: '联系电话', key: 'phone', width: 150, render: row => row.phone || '—' },
  {
    title: '状态', key: 'active', width: 82,
    render: row => h(NTag, { size: 'small', bordered: false, type: row.active ? 'success' : 'default' },
      () => row.active ? '启用' : '停用')
  }
];

async function loadList() {
  pendingList?.abort();
  const controller = new AbortController();
  pendingList = controller;
  pending.value = true;
  listError.value = '';
  const response = await fetchSuppliers({ ...filters, page: page.value, size: pageSize }, controller.signal);
  if (pendingList !== controller) return;
  pending.value = false;
  if (response.error) {
    rows.value = [];
    total.value = 0;
    listError.value = response.error.response?.data?.message || '读取供应商档案失败，请重试。';
    return;
  }
  const lastPage = Math.max(1, Math.ceil(response.data.total / pageSize));
  if (page.value > lastPage) {
    changePage(lastPage);
    return;
  }
  rows.value = response.data.items;
  total.value = response.data.total;
}

function changePage(value: number) {
  page.value = value;
  void loadList();
}

function search() {
  filters = {
    keyword: keyword.value.trim() || undefined,
    type: type.value.trim() || undefined,
    active: status.value === null ? undefined : status.value === 'active'
  };
  changePage(1);
}

function resetFilters() {
  keyword.value = '';
  type.value = '';
  status.value = null;
  search();
}

function openSupplier(supplier?: Supplier) {
  selected.value = supplier;
  for (const field of fields) form[field.key] = supplier?.[field.key] ?? '';
  active.value = supplier?.active ?? true;
  formError.value = '';
  fieldErrors.value = {};
  open.value = true;
}

async function save() {
  if (saving.value || !canEdit.value) return;
  fieldErrors.value = {};
  formError.value = '';
  for (const field of fields) {
    if (field.required && !form[field.key].trim()) fieldErrors.value[field.key] = '请填写此字段';
  }
  if (Object.keys(fieldErrors.value).length) return;

  saving.value = true;
  const current = selected.value;
  try {
    const result = current
      ? await updateSupplier(current.supplierId, { ...form, active: active.value, version: current.version })
      : await createSupplier({ ...form });
    if (result.error) {
      const error = result.error.response?.data;
      fieldErrors.value = error?.fields ?? {};
      formError.value = error?.message || '保存未确认，请检查档案后重试。';
      if (error?.code === 'SUPPLIER_VERSION_CONFLICT') void loadList();
      return;
    }
    open.value = false;
    void loadList();
  } finally {
    saving.value = false;
  }
}

void loadList();
onUnmounted(() => {
  pendingList?.abort();
  pendingList = undefined;
});
</script>

<template>
  <section class="min-w-0">
    <NCard title="供应商管理" class="min-w-0">
      <template #header-extra>
        <NButton v-if="canEdit" type="primary" @click="openSupplier()">新增供应商</NButton>
      </template>

      <NForm class="mb-16px grid gap-12px sm:grid-cols-2 lg:grid-cols-[minmax(0,1.4fr)_minmax(0,1fr)_150px_auto] lg:items-end"
        :show-feedback="false" @submit.prevent="search">
        <NFormItem label="编码或名称" label-for="supplier-keyword">
          <NInput v-model:value="keyword" :maxlength="120" clearable :input-props="{ id: 'supplier-keyword' }" />
        </NFormItem>
        <NFormItem label="供应商类型" label-for="supplier-filter-type">
          <NInput v-model:value="type" :maxlength="40" clearable :input-props="{ id: 'supplier-filter-type' }" />
        </NFormItem>
        <NFormItem label="状态">
          <NSelect v-model:value="status" :options="statusOptions" clearable placeholder="全部状态" aria-label="供应商状态" />
        </NFormItem>
        <NSpace>
          <NButton type="primary" attr-type="submit">查询</NButton>
          <NButton @click="resetFilters">重置</NButton>
        </NSpace>
      </NForm>

      <NAlert v-if="listError" type="error" role="alert" class="mb-12px">
        {{ listError }} <NButton text type="primary" @click="loadList">重试</NButton>
      </NAlert>
      <NDataTable :columns="columns" :data="rows" :loading="pending" :row-key="row => row.supplierId" :scroll-x="900">
        <template #empty><NEmpty description="暂无符合条件的供应商" /></template>
      </NDataTable>
      <div class="mt-16px flex flex-wrap items-center justify-between gap-12px">
        <span class="text-13px text-gray-500">共 {{ total }} 家供应商</span>
        <NPagination :page="page" :page-size="pageSize" :item-count="total" :page-slot="5" @update:page="changePage" />
      </div>
    </NCard>

    <NDrawer v-model:show="open" :width="480" :style="{ maxWidth: '100vw' }" :mask-closable="!saving" :close-on-esc="!saving">
      <NDrawerContent :title="drawerTitle" :closable="!saving">
        <NForm v-if="canEdit" id="supplier-form" :disabled="saving" @submit.prevent="save">
          <NFormItem v-for="field in fields" :key="field.key" :label="field.label" :path="field.key"
            :label-for="'supplier-' + field.key" :required="field.required" :feedback="fieldErrors[field.key]"
            :validation-status="fieldErrors[field.key] ? 'error' : undefined">
            <NInput v-model:value="form[field.key]" :type="field.key === 'note' ? 'textarea' : 'text'"
              :maxlength="field.limit" :input-props="{ id: 'supplier-' + field.key }" />
          </NFormItem>
          <NFormItem v-if="selected" label="启用状态">
            <NSwitch v-model:value="active" aria-label="启用供应商">
              <template #checked>启用</template>
              <template #unchecked>停用</template>
            </NSwitch>
          </NFormItem>
          <NAlert v-if="formError" type="error" role="alert">{{ formError }}</NAlert>
        </NForm>
        <NDescriptions v-else-if="selected" :column="1" label-placement="left" bordered>
          <NDescriptionsItem v-for="field in fields" :key="field.key" :label="field.label">
            <span class="break-words">{{ selected[field.key] || '—' }}</span>
          </NDescriptionsItem>
          <NDescriptionsItem label="启用状态">{{ selected.active ? '启用' : '停用' }}</NDescriptionsItem>
        </NDescriptions>
        <template #footer>
          <NSpace>
            <NButton :disabled="saving" @click="open = false">{{ canEdit ? '取消' : '关闭' }}</NButton>
            <NButton v-if="canEdit" type="primary" attr-type="submit" form="supplier-form" :loading="saving">保存</NButton>
          </NSpace>
        </template>
      </NDrawerContent>
    </NDrawer>
  </section>
</template>
