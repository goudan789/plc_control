<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref } from 'vue';
import { useRoute } from 'vue-router';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { purchaseBuyer } from '@/constants/access';
import {
  activatePurchaseContract, createPurchaseContract, fetchPurchaseContract, fetchPurchaseContracts, fetchPurchasePlan,
  fetchPurchasePlans, fetchSuppliers, updatePurchaseContract
} from '@/service/api/purchase';
import type {
  ContractDetail, ContractDraftInput, ContractFilters, ContractHeader, PurchaseContractStatus, PurchasePlanLineInput
} from '@/service/api/purchase';
import { useAuthStore } from '@/store/modules/auth';

type Option = { label: string; value: string };
type PlanOption = Option & { available: string; unit: string };
type EditorAllocation = { key: string; planLineId: string | null; quantity: string; coilCount: number | null };
type EditorLine = { key: string; contractLineId?: string; quantity: string; allocations: EditorAllocation[] };

const auth = useAuthStore();
const route = useRoute();
const canEdit = computed(() => auth.userInfo.roles.includes(purchaseBuyer));
const labels: Record<PurchaseContractStatus, string> = { DRAFT: '草稿', ACTIVE: '执行中' };
const statuses = Object.entries(labels).map(([value, label]) => ({ value, label }));
const page = ref(1);
const total = ref(0);
const pageSize = 20;
const rows = ref<ContractHeader[]>([]);
const keyword = ref('');
const status = ref<PurchaseContractStatus | null>(null);
const linkedPlan = ref(typeof route.query.planId === 'string' ? route.query.planId : undefined);
let filters: ContractFilters = { planId: linkedPlan.value };
const isLoading = ref(false);
const listError = ref('');
let listRequest: AbortController | undefined;

const drawer = ref(false);
const detail = ref<ContractDetail>();
const newDraft = ref(false);
const opening = ref(false);
const action = ref<'save' | 'activate'>();
const issue = ref('');
const notice = ref('');
const fields = ref<Record<string, string>>({});
let detailRequest: AbortController | undefined;
let activationAttempt: { id: string; version: number; requestId: string } | undefined;
const emptyAllocation = (): EditorAllocation => ({ key: crypto.randomUUID(), planLineId: null, quantity: '', coilCount: null });
const emptyLine = (): EditorLine => ({ key: crypto.randomUUID(), quantity: '', allocations: [emptyAllocation()] });
const form = ref({ number: '', supplierId: null as string | null, signedOn: '', lines: [emptyLine()] });
const saved = ref('');
const editing = computed(() => canEdit.value && (newDraft.value || detail.value?.status === 'DRAFT'));
const changed = computed(() => JSON.stringify(payload()) !== saved.value);
const title = computed(() => detail.value ? `采购合同 ${detail.value.number}` : newDraft.value ? '新增采购合同' : '采购合同详情');

const supplierResults = ref<Option[]>([]);
const selectedSuppliers = ref<Option[]>([]);
const supplierOptions = computed(() => mergeOptions(selectedSuppliers.value, supplierResults.value));
const planResults = ref<PlanOption[]>([]);
const selectedPlans = ref<PlanOption[]>([]);
const planOptions = computed(() => mergeOptions(selectedPlans.value, planResults.value));
const supplierLoading = ref(false);
const planLoading = ref(false);
const optionsError = ref('');
let supplierRequest: AbortController | undefined;
let planRequest: AbortController | undefined;

const columns: DataTableColumns<ContractHeader> = [
  {
    title: '合同编号', key: 'number', width: 190,
    render: row => h(NButton, { text: true, type: 'primary', onClick: () => void openDetail(row.contractId) }, () => row.number)
  },
  { title: '供应商', key: 'supplierName', minWidth: 170 },
  { title: '签约日期', key: 'signedOn', width: 130 },
  {
    title: '状态', key: 'status', width: 95,
    render: row => h(NTag, { bordered: false, size: 'small', type: row.status === 'ACTIVE' ? 'success' : 'default' },
      () => labels[row.status])
  }
];

function mergeOptions<T extends Option>(current: T[], latest: T[]) {
  return [...new Map([...current, ...latest].map(option => [option.value, option])).values()];
}

function specificationText(specification: Pick<PurchasePlanLineInput, 'materialCode' | 'material' | 'grade' | 'widthMm' |
  'thicknessMm' | 'widthToleranceMm' | 'thicknessToleranceMm'>) {
  return [specification.materialCode, specification.material, specification.grade,
    specification.widthMm && `宽 ${specification.widthMm} mm`,
    specification.thicknessMm && `厚 ${specification.thicknessMm} mm`,
    specification.widthToleranceMm && `宽公差 ±${specification.widthToleranceMm} mm`,
    specification.thicknessToleranceMm && `厚公差 ±${specification.thicknessToleranceMm} mm`].filter(Boolean).join(' · ');
}

function payload(): ContractDraftInput {
  return {
    number: form.value.number, supplierId: form.value.supplierId ?? '', signedOn: form.value.signedOn,
    lines: form.value.lines.map(line => ({
      contractLineId: line.contractLineId,
      quantity: line.quantity,
      allocations: line.allocations.map(part => ({
        planLineId: part.planLineId ?? '', quantity: part.quantity, coilCount: part.coilCount ?? undefined
      }))
    }))
  };
}

async function loadList() {
  listRequest?.abort();
  const controller = new AbortController();
  listRequest = controller;
  isLoading.value = true;
  listError.value = '';
  const result = await fetchPurchaseContracts({ ...filters, page: page.value, size: pageSize }, controller.signal);
  if (listRequest !== controller) return;
  isLoading.value = false;
  if (result.error) {
    listError.value = result.error.response?.data?.message || '读取采购合同失败，请重试。';
    return;
  }
  const lastPage = Math.max(1, Math.ceil(result.data.total / pageSize));
  if (page.value > lastPage) {
    changePage(lastPage);
    return;
  }
  rows.value = result.data.items;
  total.value = result.data.total;
}

function changePage(value: number) {
  page.value = value;
  void loadList();
}

function search() {
  filters = { keyword: keyword.value.trim() || undefined, status: status.value ?? undefined, planId: linkedPlan.value };
  changePage(1);
}

async function searchSuppliers(term: string) {
  supplierRequest?.abort();
  const controller = new AbortController();
  supplierRequest = controller;
  supplierLoading.value = true;
  optionsError.value = '';
  const result = await fetchSuppliers({ active: true, keyword: term.trim() || undefined, page: 1, size: 20 }, controller.signal);
  if (supplierRequest !== controller) return;
  supplierLoading.value = false;
  if (result.error) {
    optionsError.value = '供应商查询失败，可以重新搜索。';
    return;
  }
  supplierResults.value = result.data.items.map(row => ({ label: `${row.code} · ${row.name}`, value: row.supplierId }));
}

async function searchPlanLines(term: string) {
  planRequest?.abort();
  const controller = new AbortController();
  planRequest = controller;
  planLoading.value = true;
  optionsError.value = '';
  const result = await fetchPurchasePlans(
    { status: 'APPROVED', keyword: term.trim() || undefined, page: 1, size: 8 }, controller.signal
  );
  if (planRequest !== controller) return;
  if (result.error) {
    planLoading.value = false;
    optionsError.value = '计划查询失败，可以重新搜索。';
    return;
  }
  const details = await Promise.all(result.data.items.map(row => fetchPurchasePlan(row.planId, controller.signal)));
  if (planRequest !== controller) return;
  planLoading.value = false;
  planResults.value = details.flatMap(response => {
    if (response.error) return [];
    const plan = response.data;
    const available = new Map(plan.lineCommitments.map(line => [line.planLineId, line.availableQuantity]));
    return plan.lines.map(line => ({
      label: `${plan.number} · ${line.materialName} · ${specificationText(line)} · ${plan.department}`,
      value: line.planLineId, unit: line.unit, available: available.get(line.planLineId) ?? line.quantity
    }));
  });
  if (details.some(response => response.error)) optionsError.value = '部分计划明细读取失败，可以重新搜索。';
}

function choosePlan(part: EditorAllocation, id: string | null) {
  part.planLineId = id;
  const option = planOptions.value.find(item => item.value === id);
  if (option) selectedPlans.value = mergeOptions(selectedPlans.value, [option]);
}

function selectSupplier(id: string | null) {
  form.value.supplierId = id;
  const option = supplierOptions.value.find(item => item.value === id);
  if (option) selectedSuppliers.value = [option];
}

function availablePlan(id: string | null) {
  const option = planOptions.value.find(item => item.value === id);
  return option ? `计划可签约余量 ${option.available} ${option.unit}` : '';
}

function resetMessages() {
  issue.value = '';
  notice.value = '';
  fields.value = {};
}

function setDetail(contract: ContractDetail) {
  detail.value = contract;
  newDraft.value = false;
  selectedSuppliers.value = [{ label: `${contract.supplierCode} · ${contract.supplierName}`, value: contract.supplierId }];
  selectedPlans.value = mergeOptions([], contract.lines.flatMap(line => line.allocations.map(part => ({
    label: `${part.planNumber} · ${line.product.materialName} · ${specificationText(line.product.specification)} · ${part.department}`,
    value: part.planLineId, available: part.availableQuantity, unit: line.product.specification.unit
  }))));
  form.value = {
    number: contract.number, supplierId: contract.supplierId, signedOn: contract.signedOn,
    lines: contract.lines.map(line => ({
      key: line.contractLineId, contractLineId: line.contractLineId, quantity: line.quantity,
      allocations: line.allocations.map(part => ({
        key: part.planLineId, planLineId: part.planLineId, quantity: part.quantity, coilCount: part.coilCount
      }))
    }))
  };
  saved.value = JSON.stringify(payload());
}

function openNew() {
  detailRequest?.abort();
  detailRequest = undefined;
  detail.value = undefined;
  newDraft.value = true;
  opening.value = false;
  selectedPlans.value = [];
  selectedSuppliers.value = [];
  form.value = { number: '', supplierId: null, signedOn: '', lines: [emptyLine()] };
  resetMessages();
  drawer.value = true;
  void searchSuppliers('');
  void searchPlanLines('');
}

async function openDetail(id: string) {
  detailRequest?.abort();
  const controller = new AbortController();
  detailRequest = controller;
  opening.value = true;
  detail.value = undefined;
  newDraft.value = false;
  resetMessages();
  drawer.value = true;
  const result = await fetchPurchaseContract(id, controller.signal);
  if (detailRequest !== controller) return;
  opening.value = false;
  if (result.error) {
    issue.value = result.error.response?.data?.message || '读取合同详情失败。';
    return;
  }
  setDetail(result.data);
}

async function save() {
  if (action.value || !editing.value) return;
  resetMessages();
  action.value = 'save';
  const original = detail.value;
  try {
    const data = payload();
    const result = original ? await updatePurchaseContract(original.contractId, { ...data, version: original.version })
      : await createPurchaseContract(data);
    if (result.error) {
      const problem = result.error.response?.data;
      fields.value = problem?.fields ?? {};
      issue.value = problem?.message || '保存结果未确认，请按合同编号核对列表。';
      return;
    }
    setDetail(result.data);
    notice.value = '合同草稿已保存';
    void loadList();
  } finally {
    action.value = undefined;
  }
}

async function activate() {
  const current = detail.value;
  if (!current || action.value || changed.value || current.status !== 'DRAFT') return;
  resetMessages();
  const previous = activationAttempt?.id === current.contractId && activationAttempt.version === current.version
    ? activationAttempt : undefined;
  const attempt = previous ?? { id: current.contractId, version: current.version, requestId: crypto.randomUUID() };
  activationAttempt = attempt;
  action.value = 'activate';
  try {
    const result = await activatePurchaseContract(current.contractId, { version: current.version, requestId: attempt.requestId });
    if (result.error) {
      const problem = result.error.response?.data;
      if (problem?.code === 'PURCHASE_CONTRACT_STATE_CONFLICT' || problem?.code === 'PURCHASE_PLAN_QUANTITY_CONFLICT') {
        await openDetail(current.contractId);
        if (detail.value) issue.value = problem.message || '状态已变化，请核对当前合同和计划余量。';
        void loadList();
      } else {
        issue.value = problem?.message || '签约结果未确认，可用同一请求重试。';
      }
      return;
    }
    activationAttempt = undefined;
    if (previous) await openDetail(current.contractId);
    else setDetail(result.data);
    if (detail.value) notice.value = '合同已生效';
    void loadList();
  } finally {
    action.value = undefined;
  }
}

onMounted(() => {
  void loadList();
  if (typeof route.query.id === 'string') void openDetail(route.query.id);
});
onUnmounted(() => {
  listRequest?.abort();
  detailRequest?.abort();
  supplierRequest?.abort();
  planRequest?.abort();
  listRequest = detailRequest = supplierRequest = planRequest = undefined;
});
</script>

<template>
  <section class="min-w-0">
    <NCard title="采购合同">
      <template #header-extra>
        <NButton v-if="canEdit" type="primary" @click="openNew">新增采购合同</NButton>
      </template>
      <NForm class="mb-16px grid gap-12px sm:grid-cols-[minmax(0,1fr)_150px_auto] sm:items-end"
        :show-feedback="false" @submit.prevent="search">
        <NFormItem label="合同编号或供应商" label-for="contract-keyword">
          <NInput v-model:value="keyword" clearable :input-props="{ id: 'contract-keyword' }" />
        </NFormItem>
        <NFormItem label="状态">
          <NSelect v-model:value="status" :options="statuses" clearable placeholder="全部状态" />
        </NFormItem>
        <NSpace>
          <NButton type="primary" attr-type="submit">查询</NButton>
          <NButton @click="keyword = ''; status = null; linkedPlan = undefined; search()">重置</NButton>
        </NSpace>
      </NForm>
      <NTag v-if="linkedPlan" closable class="mb-12px" @close="linkedPlan = undefined; search()">指定采购计划</NTag>
      <NAlert v-if="listError" type="error" role="alert" class="mb-12px">{{ listError }}</NAlert>
      <NDataTable :columns="columns" :data="rows" :loading="isLoading" :row-key="row => row.contractId" :scroll-x="670">
        <template #empty><NEmpty description="暂无符合条件的合同" /></template>
      </NDataTable>
      <div class="mt-16px flex items-center justify-between gap-10px">
        <span class="text-13px">共 {{ total }} 份合同</span>
        <NPagination :page="page" :page-size="pageSize" :item-count="total" :page-slot="5" @update:page="changePage" />
      </div>
    </NCard>

    <NDrawer v-model:show="drawer" :width="850" :style="{ maxWidth: '100vw' }" :mask-closable="!action" :close-on-esc="!action">
      <NDrawerContent :title="title" :closable="!action">
        <NSpin v-if="opening" />
        <NAlert v-if="issue" type="error" role="alert" class="mb-12px">{{ issue }}</NAlert>
        <NAlert v-if="notice" type="info" role="status" class="mb-12px">{{ notice }}</NAlert>
        <NForm v-if="editing && !opening" id="contract-draft" :disabled="Boolean(action)" @submit.prevent="save">
          <div class="grid gap-x-16px sm:grid-cols-2">
            <NFormItem label="合同编号" label-for="contract-number" required :feedback="fields.number"
              :validation-status="fields.number ? 'error' : undefined">
              <NInput v-model:value="form.number" :maxlength="32" :input-props="{ id: 'contract-number' }" />
            </NFormItem>
            <NFormItem label="签约日期" label-for="contract-signed-on" required :feedback="fields.signedOn"
              :validation-status="fields.signedOn ? 'error' : undefined">
              <input id="contract-signed-on" v-model="form.signedOn" type="date" :disabled="Boolean(action)"
                class="h-34px w-full border border-solid border-gray-300 rounded-4px bg-transparent px-10px" />
            </NFormItem>
          </div>
          <NFormItem label="供应商" label-for="contract-supplier" required :feedback="fields.supplierId"
            :validation-status="fields.supplierId ? 'error' : undefined">
            <NSelect id="contract-supplier" :value="form.supplierId" :options="supplierOptions" :loading="supplierLoading" filterable remote clearable
              placeholder="输入供应商编码或名称" @search="searchSuppliers" @update:value="selectSupplier" />
          </NFormItem>
          <NAlert v-if="optionsError" type="warning" class="mb-10px">{{ optionsError }}</NAlert>
          <div class="mb-10px flex items-center justify-between">
            <h3 class="font-600">合同明细</h3>
            <NButton :disabled="Boolean(action) || form.lines.length >= 100" @click="form.lines.push(emptyLine())">添加合同明细</NButton>
          </div>
          <NCard v-for="(line, i) in form.lines" :key="line.key" size="small" class="mb-12px" :title="'明细 ' + (i + 1)">
            <template #header-extra>
              <NButton text :disabled="Boolean(action) || form.lines.length === 1" @click="form.lines.splice(i, 1)">移除明细</NButton>
            </template>
            <NFormItem label="签约数量" :label-for="`contract-line-${i}-quantity`" required :feedback="fields[`lines[${i}].quantity`]"
              :validation-status="fields[`lines[${i}].quantity`] ? 'error' : undefined">
              <NInput v-model:value="line.quantity" :maxlength="16" :input-props="{ id: `contract-line-${i}-quantity` }" />
            </NFormItem>
            <div v-for="(part, j) in line.allocations" :key="part.key" class="mb-10px">
              <NFormItem label="已通过的采购计划明细" required :feedback="fields[`lines[${i}].allocations[${j}].planLineId`]"
                :validation-status="fields[`lines[${i}].allocations[${j}].planLineId`] ? 'error' : undefined">
                <NSelect :id="`contract-plan-${i}-${j}`" :value="part.planLineId" :options="planOptions" :loading="planLoading" filterable remote clearable
                  placeholder="输入采购计划号查找明细" @search="searchPlanLines" @update:value="id => choosePlan(part, id)" />
              </NFormItem>
              <p v-if="part.planLineId" class="mb-8px text-13px">{{ availablePlan(part.planLineId) }}</p>
              <div class="grid gap-x-12px sm:grid-cols-[1fr_1fr_auto] sm:items-center">
                <NFormItem label="分配数量" :label-for="`contract-part-${i}-${j}-quantity`" required
                  :feedback="fields[`lines[${i}].allocations[${j}].quantity`]"
                  :validation-status="fields[`lines[${i}].allocations[${j}].quantity`] ? 'error' : undefined">
                  <NInput v-model:value="part.quantity" :maxlength="16"
                    :input-props="{ id: `contract-part-${i}-${j}-quantity` }" />
                </NFormItem>
                <NFormItem label="卷数（选填）" :feedback="fields[`lines[${i}].allocations[${j}].coilCount`]"
                  :validation-status="fields[`lines[${i}].allocations[${j}].coilCount`] ? 'error' : undefined">
                  <NInputNumber v-model:value="part.coilCount" :min="1" :max="2147483647" :precision="0" class="w-full" />
                </NFormItem>
                <NButton text :disabled="Boolean(action) || line.allocations.length === 1"
                  @click="line.allocations.splice(j, 1)">移除分配</NButton>
              </div>
            </div>
            <NButton size="small" :disabled="Boolean(action) || line.allocations.length >= 100"
              @click="line.allocations.push(emptyAllocation())">新增计划分配</NButton>
          </NCard>
        </NForm>
        <template v-else-if="detail && !opening">
          <NDescriptions :column="1" bordered class="mb-16px">
            <NDescriptionsItem label="供应商">{{ detail.supplierName }}</NDescriptionsItem>
            <NDescriptionsItem label="签约日期">{{ detail.signedOn }}</NDescriptionsItem>
            <NDescriptionsItem label="状态">{{ labels[detail.status] }}</NDescriptionsItem>
          </NDescriptions>
          <NCard v-for="line in detail.lines" :key="line.contractLineId" size="small" class="mb-12px"
            :title="`${line.product.materialName} · ${line.quantity} ${line.product.specification.unit}`">
            <p class="mb-8px">{{ specificationText(line.product.specification) }}</p>
            <ul class="grid gap-8px">
              <li v-for="part in line.allocations" :key="part.planLineId" class="flex flex-wrap items-center gap-10px">
                <RouterLink class="text-primary" :to="{ path: '/purchase-plans', query: { id: part.planId } }">{{ part.planNumber }}</RouterLink>
                <span>{{ part.department }} · 分配 {{ part.quantity }} {{ line.product.specification.unit }}</span>
                <span>计划余量 {{ part.availableQuantity }} {{ line.product.specification.unit }}</span>
                <span v-if="part.coilCount">{{ part.coilCount }} 卷</span>
              </li>
            </ul>
          </NCard>
        </template>
        <template #footer>
          <NSpace>
            <NButton :disabled="Boolean(action)" @click="drawer = false">关闭</NButton>
            <NButton v-if="editing && !opening" attr-type="submit" form="contract-draft" :loading="action === 'save'"
              :disabled="Boolean(action) && action !== 'save'">保存草稿</NButton>
            <NPopconfirm v-if="editing && detail" positive-text="确认生效" negative-text="取消" @positive-click="activate">
              <template #trigger>
                <NButton type="primary" :loading="action === 'activate'" :disabled="changed || Boolean(action)">确认签约</NButton>
              </template>
              确认生效后占用计划余量，并锁定合同数量、规格与分配。
            </NPopconfirm>
          </NSpace>
        </template>
      </NDrawerContent>
    </NDrawer>
  </section>
</template>
