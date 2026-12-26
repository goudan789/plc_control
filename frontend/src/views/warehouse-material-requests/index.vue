<script setup lang="ts">
import { computed, h, onMounted, ref, watch } from 'vue';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { RouterLink, useRoute } from 'vue-router';
import { confirmMaterialIssue, fetchMaterialRequestByIssue } from '@/service/api/warehouse';
import type { IssueAllocation } from '@/service/api/warehouse';
import { cancelMaterialRequest, fetchMaterialRequest, fetchMaterialRequests, fetchRequestDepartments, fetchRequestStock, submitMaterialRequest } from '@/service/api/warehouse';
import type { MaterialRequest, MaterialRequestDetail, MaterialRequestDraft, MaterialRequestStatus, RegisteredMaterial } from '@/service/api/warehouse';
import { useAuthStore } from '@/store/modules/auth';
import { requestIds, specificationLabel, warehouseTime } from '../warehouse-shared';
import RequestForm from './request-form.vue';
import IssueForm from './issue-form.vue';

const auth = useAuthStore();
const route = useRoute();
const canIssue = auth.userInfo.roles.includes('WAREHOUSE_KEEPER');
const statusLabels: Record<MaterialRequestStatus, string> = {
  PENDING_ISSUE: '待发料', PARTIALLY_ISSUED: '部分已发', COMPLETED: '全部完成', CANCELLED: '已撤销'
};
const historyLabels = { SUBMITTED: '提交申请', ISSUED: '确认发料', CANCELLED: '撤销申请' } as const;
const statusOptions = Object.entries(statusLabels).map(([value, label]) => ({ value, label }));
const departments = ref<string[]>([]);
const canSubmit = ref(false);
const departmentChoices = computed(() => departments.value.map(value => ({ label: value, value })));
const scopeError = ref('');
const tab = ref<'requests' | 'stock'>('requests');
const search = ref({ keyword: '', department: null as string | null, status: null as MaterialRequestStatus | null });
const filters = ref({ ...search.value });
const stockKeyword = ref('');
const appliedStockKeyword = ref('');
const page = ref(1);
const size = 20;
const total = ref(0);
const loading = ref(false);
const listError = ref('');
const requests = ref<MaterialRequest[]>([]);
const stock = ref<RegisteredMaterial[]>([]);
const refresh = ref(0);
const creating = ref(false);
const initialMaterial = ref<RegisteredMaterial>();
const createError = ref('');
const saving = ref(false);
const selectedId = ref<string>();
const detail = ref<MaterialRequestDetail>();
const detailLoading = ref(false);
const detailError = ref('');
const cancellation = ref<MaterialRequest>();
const cancelling = ref(false);
const reason = ref('');
const cancelError = ref('');
const ids = requestIds();
const issuing = ref<MaterialRequestDetail>();
const issueBusy = ref(false);
const issueError = ref('');

watch(() => route.query.issue, async (id, _previous, onCleanup) => {
  if (!canIssue || typeof id !== 'string') return;
  const abort = new AbortController();
  onCleanup(() => abort.abort());
  const result = await fetchMaterialRequestByIssue(id, abort.signal);
  if (abort.signal.aborted) return;
  if (result.data) selectedId.value = result.data.request.materialRequestId;
  else scopeError.value = result.error?.response?.data?.message || '读取关联发料单失败。';
}, { immediate: true });

async function postIssue(allocations: IssueAllocation[]) {
  const order = issuing.value?.request;
  if (!order || issueBusy.value) return;
  const input = { version: order.version, allocations };
  const action = 'issue-' + order.materialRequestId;
  issueBusy.value = true;
  issueError.value = '';
  try {
    const result = await confirmMaterialIssue(order.materialRequestId, { ...input, requestId: ids.for(action, input) });
    if (result.data) {
      ids.acknowledge(action, input);
      detail.value = result.data;
      issuing.value = undefined;
      refresh.value++;
      const latest = await fetchMaterialRequest(order.materialRequestId, new AbortController().signal);
      if (selectedId.value === order.materialRequestId && latest.data) detail.value = latest.data;
    } else {
      const failure = result.error?.response?.data;
      issueError.value = failure?.message || '未收到发料结果，可按原内容重试。';
      if (failure?.remainingQuantity != null) issueError.value += '。当前余量 ' + failure.remainingQuantity;
      if (failure?.code === 'VERSION_CONFLICT') {
        const latest = await fetchMaterialRequest(order.materialRequestId, new AbortController().signal);
        if (selectedId.value === order.materialRequestId && latest.data) {
          detail.value = latest.data;
          refresh.value++;
          if (['PENDING_ISSUE', 'PARTIALLY_ISSUED'].includes(latest.data.request.status)) {
            issuing.value = latest.data;
            issueError.value = '已更新领料单，请核对最新待发量后重新确认。';
          } else {
            issuing.value = undefined;
          }
        }
      }
    }
  } finally {
    issueBusy.value = false;
  }
}

onMounted(async () => {
  const result = await fetchRequestDepartments();
  if (result.data) {
    departments.value = result.data.departments;
    canSubmit.value = result.data.canSubmit;
  } else {
    scopeError.value = result.error?.response?.data?.message || '读取领料车间权限失败。';
  }
});

function changeTab(next: 'requests' | 'stock') {
  tab.value = next;
  page.value = 1;
}

function applyRequests() {
  page.value = 1;
  filters.value = { ...search.value };
}

function applyStock() {
  page.value = 1;
  appliedStockKeyword.value = stockKeyword.value.trim();
}

watch([tab, page, filters, appliedStockKeyword, refresh], async ([mode, currentPage, current, stockSearch], _previous, onCleanup) => {
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  loading.value = true;
  listError.value = '';
  if (mode === 'requests') {
    const result = await fetchMaterialRequests({ page: currentPage, size, keyword: current.keyword.trim() || undefined,
      department: current.department ?? undefined, status: current.status ?? undefined }, controller.signal);
    if (controller.signal.aborted) return;
    requests.value = result.data?.items ?? [];
    total.value = result.data?.total ?? 0;
    if (result.error) listError.value = result.error.response?.data?.message || '读取领料单失败。';
  } else {
    const result = await fetchRequestStock({ page: currentPage, size, keyword: stockSearch || undefined }, controller.signal);
    if (controller.signal.aborted) return;
    stock.value = result.data?.items ?? [];
    total.value = result.data?.total ?? 0;
    if (result.error) listError.value = result.error.response?.data?.message || '读取可发库存失败。';
  }
  loading.value = false;
}, { immediate: true });

watch(selectedId, async (id, _previous, onCleanup) => {
  if (!id) return;
  const controller = new AbortController();
  onCleanup(() => controller.abort());
  detail.value = undefined;
  detailLoading.value = true;
  detailError.value = '';
  const result = await fetchMaterialRequest(id, controller.signal);
  if (controller.signal.aborted) return;
  detail.value = result.data ?? undefined;
  detailLoading.value = false;
  if (result.error) detailError.value = result.error.response?.data?.message || '读取领料单失败。';
});

function showCreate(material?: RegisteredMaterial) {
  initialMaterial.value = material;
  createError.value = '';
  creating.value = true;
}

async function submit(draft: MaterialRequestDraft) {
  if (saving.value) return;
  createError.value = '';
  saving.value = true;
  try {
    const result = await submitMaterialRequest({ ...draft, requestId: ids.for('submit', draft) });
    if (result.data) {
      ids.acknowledge('submit', draft);
      creating.value = false;
      changeTab('requests');
      refresh.value++;
      selectedId.value = result.data.request.materialRequestId;
    } else {
      createError.value = result.error?.response?.data?.message || '未收到申请结果，可按原内容重试。';
    }
  } finally {
    saving.value = false;
  }
}

function askCancel() {
  if (!detail.value?.canCancel) return;
  cancellation.value = detail.value.request;
  reason.value = '';
  cancelError.value = '';
}

async function confirmCancel() {
  const current = cancellation.value;
  const explanation = reason.value.trim();
  if (cancelling.value || !current || !explanation) return;
  if (selectedId.value !== current.materialRequestId || detail.value?.request.version !== current.version) {
    cancelError.value = '当前领料单已切换或更新，请重新打开撤单。';
    return;
  }
  const input = { version: current.version, reason: explanation };
  cancelError.value = '';
  cancelling.value = true;
  try {
    const result = await cancelMaterialRequest(current.materialRequestId, { ...input, requestId: ids.for(current.materialRequestId, input) });
    if (result.data) {
      ids.acknowledge(current.materialRequestId, input);
      detail.value = result.data;
      cancellation.value = undefined;
      refresh.value++;
    } else {
      cancelError.value = result.error?.response?.data?.message || '未收到撤单结果，可按原内容重试。';
    }
  } finally {
    cancelling.value = false;
  }
}

const requestColumns: DataTableColumns<MaterialRequest> = [
  { title: '领料单号', key: 'number', minWidth: 105, render: row =>
    h(NButton, { text: true, type: 'primary', onClick: () => selectedId.value = row.materialRequestId }, () => row.number) },
  { title: '车间', key: 'department', minWidth: 110 },
  { title: '用途', key: 'purpose', minWidth: 190, ellipsis: { tooltip: true } },
  { title: '生产工单号', key: 'productionOrderNo', minWidth: 135, render: row => row.productionOrderNo ?? '—' },
  { title: '申请人', key: 'requestedByName', minWidth: 95 },
  { title: '申请时间', key: 'requestedAt', minWidth: 145, render: row => warehouseTime(row.requestedAt) },
  { title: '状态', key: 'status', width: 95, render: row =>
    h(NTag, { type: row.status === 'PENDING_ISSUE' ? 'warning' : 'default', size: 'small' }, () => statusLabels[row.status]) }
];

const stockColumns = computed<DataTableColumns<RegisteredMaterial>>(() => [
  { title: '物料', key: 'material', minWidth: 195, render: row => row.specification.materialCode + ' · ' + row.specification.materialName },
  { title: '规格', key: 'specification', minWidth: 190, render: row => specificationLabel(row.specification) },
  { title: '可发量', key: 'availableQuantity', width: 120, render: row => row.availableQuantity + ' ' + row.specification.unit },
  ...(canSubmit.value ? [{ title: '操作', key: 'action', width: 100, render: (row: RegisteredMaterial) =>
    h(NButton, { text: true, type: 'primary', onClick: () => showCreate(row) }, () => '申请领料') }] : [])
]);
</script>

<template>
  <NCard title="领料申请">
    <template #header-extra>
      <NButton v-if="canSubmit" type="primary" @click="showCreate()">新增领料申请</NButton>
    </template>
    <NTabs type="line" :value="tab" @update:value="changeTab">
      <NTab name="requests">领料单</NTab>
      <NTab name="stock">可发库存</NTab>
    </NTabs>
    <NAlert v-if="scopeError || listError" type="error" class="mt-16px">{{ scopeError || listError }}</NAlert>
    <template v-if="tab === 'requests'">
      <NForm inline class="mt-16px flex-wrap" :show-feedback="false" @submit.prevent="applyRequests">
        <NFormItem label="领料单号、用途或工单号">
          <NInput v-model:value="search.keyword" clearable :input-props="{ 'aria-label': '搜索领料单' }" />
        </NFormItem>
        <NFormItem v-if="departments.length > 1" label="车间">
          <NSelect v-model:value="search.department" class="min-w-150px" clearable :options="departmentChoices" />
        </NFormItem>
        <NFormItem label="状态"><NSelect v-model:value="search.status" class="min-w-130px" clearable :options="statusOptions" /></NFormItem>
        <NFormItem><NButton type="primary" attr-type="submit">查询</NButton></NFormItem>
      </NForm>
      <NDataTable class="mt-16px" :columns="requestColumns" :data="requests" :loading="loading" :scroll-x="875" />
    </template>
    <template v-else>
      <NForm inline class="mt-16px flex-wrap" :show-feedback="false" @submit.prevent="applyStock">
        <NFormItem label="物料编码或名称">
          <NInput v-model:value="stockKeyword" clearable :input-props="{ 'aria-label': '搜索可发库存' }" />
        </NFormItem>
        <NFormItem><NButton type="primary" attr-type="submit">查询</NButton></NFormItem>
      </NForm>
      <NDataTable class="mt-16px" :columns="stockColumns" :data="stock" :loading="loading" :scroll-x="605" />
    </template>
    <div class="mt-16px flex items-center justify-between gap-8px">
      <span class="text-sm">共 {{ total }} 条</span>
      <NPagination v-model:page="page" :item-count="total" :page-size="size" />
    </div>
  </NCard>

  <NModal :show="creating" preset="card" title="新增领料申请" class="max-w-[min(740px,calc(100vw-32px))]"
    :closable="!saving" :mask-closable="!saving" :close-on-esc="!saving" @update:show="show => { if (!show && !saving) creating = false; }">
    <NAlert v-if="createError" type="error" class="mb-16px">{{ createError }}</NAlert>
    <RequestForm v-if="creating" :departments="departments" :initial-material="initialMaterial" :busy="saving"
      @submit="submit" @close="creating = false" />
  </NModal>

  <NDrawer :show="Boolean(selectedId)" width="min(850px, 100vw)" :mask-closable="!cancelling && !issueBusy" :close-on-esc="!cancelling && !issueBusy"
    @update:show="show => { if (!show && !cancelling && !issueBusy) { selectedId = undefined; cancellation = undefined; } }">
    <NDrawerContent title="领料单详情" :closable="!cancelling && !issueBusy">
      <NAlert v-if="detailError" type="error">{{ detailError }}</NAlert>
      <NSpin :show="detailLoading">
        <template v-if="detail">
          <NDescriptions bordered size="small" :column="2" class="mb-16px">
            <NDescriptionsItem label="领料单号">{{ detail.request.number }}</NDescriptionsItem>
            <NDescriptionsItem label="状态">{{ statusLabels[detail.request.status] }}</NDescriptionsItem>
            <NDescriptionsItem label="领料车间">{{ detail.request.department }}</NDescriptionsItem>
            <NDescriptionsItem label="生产工单号">{{ detail.request.productionOrderNo ?? '—' }}</NDescriptionsItem>
            <NDescriptionsItem label="用途" :span="2">{{ detail.request.purpose }}</NDescriptionsItem>
            <NDescriptionsItem label="申请人">{{ detail.request.requestedByName }}</NDescriptionsItem>
            <NDescriptionsItem label="申请时间">{{ warehouseTime(detail.request.requestedAt) }}</NDescriptionsItem>
          </NDescriptions>
          <div class="overflow-x-auto">
            <NTable size="small" class="min-w-580px">
              <thead><tr><th>物料</th><th>规格</th><th>单位</th><th>申请量</th><th>已发量</th><th>待发量</th></tr></thead>
              <tbody>
                <tr v-for="line in detail.lines" :key="line.requestLineId">
                  <td>{{ line.specification.materialCode }} · {{ line.specification.materialName }}</td>
                  <td>{{ specificationLabel(line.specification) }}</td>
                  <td>{{ line.specification.unit }}</td><td>{{ line.requestedQuantity }}</td>
                  <td>{{ line.issuedQuantity }}</td><td>{{ line.pendingQuantity }}</td>
                </tr>
              </tbody>
            </NTable>
          </div>
          <h3 v-if="detail.issues.length" class="mb-12px mt-20px text-base font-medium">发料记录</h3>
          <NCollapse v-if="detail.issues.length" :default-expanded-names="typeof route.query.issue === 'string' ? [route.query.issue] : []">
            <NCollapseItem v-for="issue in detail.issues" :key="issue.issueId" :name="issue.issueId"
              :title="issue.number + ' · ' + issue.actorName + ' · ' + warehouseTime(issue.occurredAt)">
              <div class="overflow-x-auto">
                <NTable size="small" class="min-w-500px">
                  <thead><tr><th>物料</th><th>批次</th><th>库位</th><th>发料量</th><th>流水号</th></tr></thead>
                  <tbody><tr v-for="item in issue.allocations" :key="item.allocationId"
                    :class="{ 'font-semibold': route.query.movement === item.movementId }">
                    <td>{{ detail.lines.find(line => line.requestLineId === item.requestLineId)?.specification.materialCode }}</td>
                    <td>{{ item.batchId.slice(0, 8).toUpperCase() }}</td><td>{{ item.locationCode }}</td>
                    <td>{{ item.quantity }} {{ detail.lines.find(line => line.requestLineId === item.requestLineId)?.specification.unit }}</td>
                    <td>
                      <RouterLink v-if="canIssue" class="text-primary" :to="{ path: '/warehouse-stocks',
                        query: { batch: item.batchId, location: item.locationId, issue: issue.issueId, movement: item.movementId } }">
                        {{ item.movementId }}
                      </RouterLink>
                      <span v-else>{{ item.movementId }}</span>
                    </td>
                  </tr></tbody>
                </NTable>
              </div>
            </NCollapseItem>
          </NCollapse>
          <h3 class="mb-12px mt-20px text-base font-medium">操作记录</h3>
          <NTimeline>
            <NTimelineItem v-for="record in detail.history" :key="record.action + record.occurredAt"
              :title="historyLabels[record.action]" :time="warehouseTime(record.occurredAt)"
              :content="record.actorName + (record.reason ? ' · ' + record.reason : '')" />
          </NTimeline>
          <div v-if="detail.canCancel" class="mt-16px flex justify-end">
            <NButton secondary type="error" @click="askCancel">撤销申请</NButton>
          </div>
          <div v-if="canIssue && ['PENDING_ISSUE', 'PARTIALLY_ISSUED'].includes(detail.request.status)" class="mt-16px flex justify-end">
            <NButton type="primary" @click="issueError = ''; issuing = detail">登记实际发料</NButton>
          </div>
        </template>
      </NSpin>
    </NDrawerContent>
  </NDrawer>
  <NModal :show="Boolean(issuing)" title="登记实际发料" preset="card" class="max-w-[min(710px,calc(100vw-32px))]"
    :closable="!issueBusy" :mask-closable="!issueBusy" :close-on-esc="!issueBusy"
    @update:show="show => { if (!show && !issueBusy) issuing = undefined; }">
    <NAlert v-if="issueError" type="error" class="mb-12px">{{ issueError }}</NAlert>
    <IssueForm v-if="issuing" :order="issuing" :busy="issueBusy" @confirm="postIssue" @close="issuing = undefined" />
  </NModal>

  <NModal :show="Boolean(cancellation)" preset="card" title="撤销领料申请" class="max-w-[min(500px,calc(100vw-32px))]"
    :closable="!cancelling" :mask-closable="!cancelling" :close-on-esc="!cancelling"
    @update:show="show => { if (!show && !cancelling) cancellation = undefined; }">
    <NAlert v-if="cancelError" type="error" class="mb-16px">{{ cancelError }}</NAlert>
    <NForm :disabled="cancelling" @submit.prevent="confirmCancel">
      <NFormItem label="撤销原因" required>
        <NInput v-model:value="reason" type="textarea" :maxlength="500" :input-props="{ 'aria-label': '撤销原因' }" />
      </NFormItem>
      <div class="flex justify-end gap-8px">
        <NButton :disabled="cancelling" @click="cancellation = undefined">返回</NButton>
        <NButton type="error" attr-type="submit" :loading="cancelling" :disabled="!reason.trim()">确认撤单</NButton>
      </div>
    </NForm>
  </NModal>
</template>
