<script setup lang="ts">
import { computed, h, onMounted, onUnmounted, ref, watch } from 'vue';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import { useRoute, useRouter } from 'vue-router';
import { purchaseBuyer, purchaseReviewer } from '@/constants/access';
import { contractStatusLabels } from '@/constants/purchase';
import {
  createPurchasePlan, fetchPurchasePlan, fetchPurchasePlans, reviewPurchasePlan, submitPurchasePlan, updatePurchasePlan
} from '@/service/api/purchase';
import type {
  PurchasePlanDecision, PurchasePlanDetail, PurchasePlanDraft, PurchasePlanFilters, PurchasePlanHeader, PurchasePlanLine,
  PurchasePlanLineInput, PurchasePlanStatus
} from '@/service/api/purchase';
import { useAuthStore } from '@/store/modules/auth';

const props = defineProps<{ reviewEntry?: boolean }>();
const auth = useAuthStore();
const route = useRoute();
const router = useRouter();
const planPagePath = props.reviewEntry ? '/purchase-reviews' : '/purchase-plans';
const isBuyer = computed(() => auth.userInfo.roles.includes(purchaseBuyer));
const isReviewer = computed(() => auth.userInfo.roles.includes(purchaseReviewer));
const pageSize = 20;
const page = ref(1);
const total = ref(0);
const rows = ref<PurchasePlanHeader[]>([]);
const loading = ref(false);
const listError = ref('');
const keyword = ref('');
const departmentFilter = ref('');
const statusLabels: Record<PurchasePlanStatus, string> = { DRAFT: '草稿', PENDING_REVIEW: '待审核', APPROVED: '已通过', REJECTED: '已驳回' };
const statusTypes = { DRAFT: 'default', PENDING_REVIEW: 'warning', APPROVED: 'success', REJECTED: 'error' } as const;
const statusOptions = Object.entries(statusLabels).map(([value, label]) => ({ value, label }));
const defaultStatus = props.reviewEntry || (!isBuyer.value && isReviewer.value) ? 'PENDING_REVIEW' : null;
const status = ref<PurchasePlanStatus | null>(defaultStatus);
let filters: PurchasePlanFilters = { status: status.value ?? undefined };
let listRequest: AbortController | undefined;
let detailRequest: AbortController | undefined;
let submitAttempt: { id: string; version: number; requestId: string } | undefined;
let reviewAttempt: { id: string; version: number; requestId: string; decision: PurchasePlanDecision; reason?: string } | undefined;
let drawerVersion = 0;
let mounted = true;

type EditorLine = PurchasePlanLineInput & { key: string };
const emptyLine = (): EditorLine => ({ key: crypto.randomUUID(), materialCode: '', materialName: '', unit: 'T', quantity: '' });
const form = ref({ department: '', purpose: '', neededOn: '', lines: [emptyLine()] });
const detail = ref<PurchasePlanDetail>();
const drawer = ref(false);
const newDraft = ref(false);
const createUnconfirmed = ref(false);
const detailLoading = ref(false);
const action = ref<'save' | 'submit' | PurchasePlanDecision>();
const issue = ref('');
const notice = ref('');
const reviewReason = ref('');
const fieldErrors = ref<Record<string, string>>({});
const savedDraft = ref('');
const editing = computed(() => !props.reviewEntry && isBuyer.value &&
  (newDraft.value || detail.value?.status === 'DRAFT' || detail.value?.status === 'REJECTED'));
const lastSubmission = computed(() => detail.value?.submissions.at(-1));
const viewingOwnSubmission = computed(() => isReviewer.value && detail.value?.status === 'PENDING_REVIEW'
  && lastSubmission.value?.submittedBy === auth.userInfo.userId);
const canReview = computed(() => isReviewer.value && detail.value?.status === 'PENDING_REVIEW'
  && !!lastSubmission.value && !viewingOwnSubmission.value);
const lastReview = computed(() => detail.value?.reviews.at(-1));
const rounds = computed(() => {
  const reviews = new Map(detail.value?.reviews.map(review => [review.submittedVersion, review]));
  return detail.value?.submissions.map((submission, index) => ({
    submission, round: index + 1, review: reviews.get(submission.snapshot.plan.version)
  })) ?? [];
});
const detailLines = computed(() => detail.value?.lines ?? []);
const signingLines = computed(() => {
  const commitments = new Map(detail.value?.lineCommitments.map(item => [item.planLineId, item]));
  return detailLines.value.flatMap(line => {
    const commitment = commitments.get(line.planLineId);
    return commitment ? [{ line, commitment }] : [];
  });
});
const lineHeading = computed(() => {
  if (detail.value?.status === 'PENDING_REVIEW') return '本次提交明细';
  if (detail.value?.status === 'APPROVED') return '通过的物料明细';
  return '物料明细';
});
const openTitle = computed(() => detail.value ? `采购计划 ${detail.value.number}` : newDraft.value ? '新增采购计划' : '采购计划详情');
const changed = computed(() => JSON.stringify(payload()) !== savedDraft.value);
const time = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' });

const columns: DataTableColumns<PurchasePlanHeader> = [
  {
    title: '计划号', key: 'number', width: 250,
    render: plan => h(NButton, { text: true, type: 'primary', onClick: () => openPlan(plan.planId) }, () => plan.number)
  },
  { title: '需求车间', key: 'department', minWidth: 150, ellipsis: { tooltip: true } },
  { title: '用途', key: 'purpose', minWidth: 175, ellipsis: { tooltip: true } },
  { title: '需求日期', key: 'neededOn', width: 125 },
  {
    title: '状态', key: 'status', width: 90,
    render: plan => h(NTag, { size: 'small', bordered: false, type: statusTypes[plan.status] },
      () => statusLabels[plan.status])
  }
];
const lineColumns: DataTableColumns<PurchasePlanLine> = [
  { title: '物料编码', key: 'materialCode', width: 140 },
  { title: '物料名称', key: 'materialName', minWidth: 155 },
  { title: '单位', key: 'unit', width: 70 },
  { title: '需求数量', key: 'quantity', width: 105 },
  {
    title: '材质与规格', key: 'specification', minWidth: 170,
    render: row => [
      row.material, row.grade,
      row.widthMm && `宽 ${row.widthMm} mm`,
      row.widthToleranceMm && `宽公差 ±${row.widthToleranceMm} mm`,
      row.thicknessMm && `厚 ${row.thicknessMm} mm`,
      row.thicknessToleranceMm && `厚公差 ±${row.thicknessToleranceMm} mm`
    ].filter(Boolean).join(' · ') || '—'
  }
];
const lineFields = [
  { key: 'materialCode', label: '物料编码', limit: 64 },
  { key: 'materialName', label: '物料名称', limit: 120 },
  { key: 'unit', label: '计量单位', limit: 20 },
  { key: 'quantity', label: '需求数量', limit: 16 }
] as const;
const specs = [
  { key: 'material', label: '材质', limit: 80 },
  { key: 'grade', label: '牌号', limit: 80 },
  { key: 'widthMm', label: '宽度（mm）', limit: 16 },
  { key: 'thicknessMm', label: '厚度（mm）', limit: 16 },
  { key: 'widthToleranceMm', label: '宽公差（mm）', limit: 16 },
  { key: 'thicknessToleranceMm', label: '厚公差（mm）', limit: 16 }
] as const;

function payload(): PurchasePlanDraft {
  return {
    department: form.value.department,
    purpose: form.value.purpose,
    neededOn: form.value.neededOn,
    lines: form.value.lines.map(({ key: _, ...line }) => ({
      ...line,
      widthMm: line.widthMm || null,
      thicknessMm: line.thicknessMm || null,
      widthToleranceMm: line.widthToleranceMm || null,
      thicknessToleranceMm: line.thicknessToleranceMm || null
    }))
  };
}

async function loadList() {
  listRequest?.abort();
  const controller = new AbortController();
  listRequest = controller;
  loading.value = true;
  listError.value = '';
  const response = await fetchPurchasePlans({ ...filters, page: page.value, size: pageSize }, controller.signal);
  if (listRequest !== controller) return;
  loading.value = false;
  if (response.error) {
    rows.value = [];
    total.value = 0;
    listError.value = response.error.response?.data?.message || '读取采购计划失败，请重试。';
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
  filters = { keyword: keyword.value.trim() || undefined, department: departmentFilter.value.trim() || undefined,
    status: status.value ?? undefined };
  changePage(1);
}

function resetFilters() {
  keyword.value = '';
  departmentFilter.value = '';
  status.value = defaultStatus;
  search();
}

function setDetail(plan: PurchasePlanDetail) {
  newDraft.value = false;
  createUnconfirmed.value = false;
  detail.value = plan;
  form.value = {
    department: plan.department,
    purpose: plan.purpose,
    neededOn: plan.neededOn,
    lines: plan.lines.map(line => ({ ...line, key: line.planLineId }))
  };
  savedDraft.value = JSON.stringify(payload());
}

function clearMessages() {
  fieldErrors.value = {};
  issue.value = '';
  notice.value = '';
}

function resetDrawerRequest() {
  drawerVersion++;
  action.value = undefined;
  detailRequest?.abort();
  detailRequest = undefined;
}

function showNew() {
  resetDrawerRequest();
  detailLoading.value = false;
  detail.value = undefined;
  newDraft.value = true;
  createUnconfirmed.value = false;
  form.value = { department: '', purpose: '', neededOn: '', lines: [emptyLine()] };
  reviewReason.value = '';
  clearMessages();
  drawer.value = true;
}

async function showPlan(id: string) {
  resetDrawerRequest();
  const controller = new AbortController();
  detailRequest = controller;
  clearMessages();
  reviewReason.value = '';
  detail.value = undefined;
  newDraft.value = false;
  detailLoading.value = true;
  drawer.value = true;
  const response = await fetchPurchasePlan(id, controller.signal);
  if (detailRequest !== controller) return false;
  detailLoading.value = false;
  if (response.error) {
    issue.value = response.error.response?.data?.message || '读取计划详情失败，请重试。';
    return false;
  }
  setDetail(response.data);
  return true;
}

function openPlan(id: string) {
  if (route.query.id === id) void showPlan(id);
  else void router.push({ query: { ...route.query, id } });
}

async function save() {
  if (action.value || !editing.value || createUnconfirmed.value) return;
  clearMessages();
  action.value = 'save';
  const version = drawerVersion;
  try {
    const current = detail.value;
    const data = payload();
    const result = current ? await updatePurchasePlan(current.planId, { ...data, version: current.version })
      : await createPurchasePlan(data);
    if (version !== drawerVersion) {
      if (mounted && !result.error) void loadList();
      return;
    }
    if (result.error) {
      fieldErrors.value = result.error.response?.data?.fields ?? {};
      const statusCode = result.error.response?.status;
      if (!current && (!statusCode || statusCode >= 500)) {
        createUnconfirmed.value = true;
        issue.value = '新计划保存结果未确认，请关闭窗口并在列表核对。';
        keyword.value = data.purpose.trim().slice(0, 120);
        departmentFilter.value = data.department.trim();
        status.value = 'DRAFT';
        search();
      } else {
        issue.value = result.error.response?.data?.message || '保存未确认，请核对草稿版本。';
      }
      return;
    }
    setDetail(result.data);
    void loadList();
  } finally {
    if (version === drawerVersion) action.value = undefined;
  }
}

async function submit() {
  const current = detail.value;
  if (action.value || !current || !editing.value || changed.value) return;
  clearMessages();
  action.value = 'submit';
  const previous = submitAttempt?.id === current.planId && submitAttempt.version === current.version ? submitAttempt : undefined;
  const attempt = previous ?? { id: current.planId, version: current.version, requestId: crypto.randomUUID() };
  submitAttempt = attempt;
  const version = drawerVersion;
  try {
    const result = await submitPurchasePlan(current.planId, { version: current.version, requestId: attempt.requestId });
    if (version !== drawerVersion) {
      if (mounted && !result.error) void loadList();
      return;
    }
    if (result.error) {
      issue.value = result.error.response?.data?.message || '提交未确认，可用同一请求重试。';
      return;
    }
    submitAttempt = undefined;
    if (previous) {
      if (await showPlan(current.planId)) notice.value = '原提交请求已确认，已刷新当前状态。';
    } else {
      setDetail(result.data);
    }
    if (mounted) void loadList();
  } finally {
    if (version === drawerVersion) action.value = undefined;
  }
}

async function review(decision: PurchasePlanDecision) {
  const current = detail.value;
  if (action.value || !current || !canReview.value) return;
  clearMessages();
  const reason = reviewReason.value.trim() || undefined;
  if (decision === 'REJECT' && !reason) {
    fieldErrors.value = { reason: '驳回时请填写审核意见' };
    return;
  }
  const previous = reviewAttempt?.id === current.planId && reviewAttempt.version === current.version &&
    reviewAttempt.decision === decision && reviewAttempt.reason === reason ? reviewAttempt : undefined;
  const attempt = previous ?? { id: current.planId, version: current.version, requestId: crypto.randomUUID(), decision, reason };
  reviewAttempt = attempt;
  action.value = decision;
  const version = drawerVersion;
  try {
    const result = await reviewPurchasePlan(current.planId, {
      version: current.version, requestId: attempt.requestId, decision, reason
    });
    if (version !== drawerVersion) {
      if (mounted && !result.error) void loadList();
      return;
    }
    if (result.error) {
      const problem = result.error.response?.data;
      if (problem?.code === 'PURCHASE_PLAN_STATE_CONFLICT') {
        if (await showPlan(current.planId)) notice.value = '计划状态或版本已变化，已刷新详情。';
        if (mounted) void loadList();
      } else {
        fieldErrors.value = problem?.fields ?? {};
        issue.value = problem?.message || '审核结果未确认，可用同一请求重试。';
      }
      return;
    }
    reviewReason.value = '';
    reviewAttempt = undefined;
    if (previous) {
      if (await showPlan(current.planId)) notice.value = '原审核请求已确认，已刷新当前状态。';
    } else {
      setDetail(result.data);
      notice.value = decision === 'APPROVE' ? '采购计划已通过' : '采购计划已驳回';
    }
    if (mounted) void loadList();
  } finally {
    if (version === drawerVersion) action.value = undefined;
  }
}

onMounted(loadList);
watch([() => route.path, () => route.query.id], ([path, id], previous) => {
  if (path !== planPagePath) return;
  if (typeof id === 'string') void showPlan(id);
  else if (typeof previous?.[1] === 'string' && !newDraft.value) {
    resetDrawerRequest();
    drawer.value = false;
  }
}, { immediate: true });
watch(drawer, show => {
  if (!show) resetDrawerRequest();
  if (!show && route.path === planPagePath && typeof route.query.id === 'string') {
    void router.replace({ query: { ...route.query, id: undefined } });
  }
});
onUnmounted(() => {
  mounted = false;
  resetDrawerRequest();
  listRequest?.abort();
  listRequest = undefined;
  detailRequest = undefined;
});
</script>

<template>
  <section class="min-w-0">
    <NCard :title="props.reviewEntry ? '采购审核' : '采购计划'" class="min-w-0">
      <template #header-extra>
        <NButton v-if="isBuyer && !props.reviewEntry" type="primary" @click="showNew">新增采购计划</NButton>
      </template>
      <NForm class="mb-16px grid gap-12px sm:grid-cols-2 lg:grid-cols-[minmax(0,1.4fr)_minmax(0,1fr)_150px_auto] lg:items-end"
        :show-feedback="false" @submit.prevent="search">
        <NFormItem label="计划号或用途" label-for="plan-keyword">
          <NInput v-model:value="keyword" :maxlength="120" clearable :input-props="{ id: 'plan-keyword' }" />
        </NFormItem>
        <NFormItem label="需求车间" label-for="plan-department-filter">
          <NInput v-model:value="departmentFilter" :maxlength="120" clearable :input-props="{ id: 'plan-department-filter' }" />
        </NFormItem>
        <NFormItem label="状态">
          <NSelect v-model:value="status" :options="statusOptions" clearable placeholder="全部状态" aria-label="计划状态" />
        </NFormItem>
        <NSpace>
          <NButton type="primary" attr-type="submit">查询</NButton>
          <NButton @click="resetFilters">重置</NButton>
        </NSpace>
      </NForm>
      <NAlert v-if="listError" type="error" role="alert" class="mb-12px">
        {{ listError }} <NButton text type="primary" @click="loadList">重试</NButton>
      </NAlert>
      <NDataTable :columns="columns" :data="rows" :loading="loading" :row-key="row => row.planId" :scroll-x="790">
        <template #empty><NEmpty description="暂无符合条件的采购计划" /></template>
      </NDataTable>
      <div class="mt-16px flex flex-wrap items-center justify-between gap-12px">
        <span class="text-13px">共 {{ total }} 张计划</span>
        <NPagination :page="page" :page-size="pageSize" :item-count="total" :page-slot="5" @update:page="changePage" />
      </div>
    </NCard>

    <NDrawer v-model:show="drawer" :width="760" :style="{ maxWidth: '100vw' }" :mask-closable="!action" :close-on-esc="!action">
      <NDrawerContent :title="openTitle" :closable="!action">
        <NSpin v-if="detailLoading" />
        <NAlert v-if="issue" type="error" role="alert" class="mb-12px">{{ issue }}</NAlert>
        <NAlert v-if="notice" type="info" role="status" class="mb-12px">{{ notice }}</NAlert>
        <NAlert v-if="detail?.status === 'REJECTED' && lastReview?.reason" type="warning" title="驳回原因" class="mb-12px">
          {{ lastReview.reason }}
        </NAlert>
        <NForm v-if="editing && !detailLoading" id="plan-draft" :disabled="Boolean(action)"
          @submit.prevent="save">
          <div class="grid gap-x-14px sm:grid-cols-2">
            <NFormItem label="需求车间" label-for="plan-department" required :feedback="fieldErrors.department"
              :validation-status="fieldErrors.department ? 'error' : undefined">
              <NInput v-model:value="form.department" :maxlength="120" :input-props="{ id: 'plan-department' }" />
            </NFormItem>
            <NFormItem label="需求日期" label-for="plan-needed-on" required :feedback="fieldErrors.neededOn"
              :validation-status="fieldErrors.neededOn ? 'error' : undefined">
              <input id="plan-needed-on" v-model="form.neededOn" type="date" :disabled="Boolean(action)"
                class="h-34px w-full border border-solid border-gray-300 rounded-4px bg-transparent px-10px" />
            </NFormItem>
          </div>
          <NFormItem label="用途" label-for="plan-purpose" required :feedback="fieldErrors.purpose"
            :validation-status="fieldErrors.purpose ? 'error' : undefined">
            <NInput v-model:value="form.purpose" type="textarea" :rows="2" :maxlength="500" :input-props="{ id: 'plan-purpose' }" />
          </NFormItem>
          <div class="mb-12px flex items-center justify-between">
            <h3 class="font-600">物料明细</h3>
            <NButton :disabled="Boolean(action) || form.lines.length >= 100" @click="form.lines.push(emptyLine())">添加物料</NButton>
          </div>
          <NAlert v-if="fieldErrors.lines" type="error" class="mb-10px">{{ fieldErrors.lines }}</NAlert>
          <NCard v-for="(line, index) in form.lines" :key="line.key" size="small" class="mb-10px" :title="'物料 ' + (index + 1)">
            <template #header-extra>
              <NButton size="small" text :disabled="Boolean(action) || form.lines.length === 1" @click="form.lines.splice(index, 1)">
                移除
              </NButton>
            </template>
            <div class="grid grid-cols-2 gap-x-12px">
              <NFormItem v-for="field in lineFields" :key="field.key" :label="field.label" required
                :label-for="`plan-line-${index}-${field.key}`" :feedback="fieldErrors[`lines[${index}].${field.key}`]"
                :validation-status="fieldErrors[`lines[${index}].${field.key}`] ? 'error' : undefined">
                <NInput v-model:value="line[field.key]" :maxlength="field.limit"
                  :input-props="{ id: `plan-line-${index}-${field.key}` }" />
              </NFormItem>
            </div>
            <details :open="specs.some(field => Boolean(line[field.key] || fieldErrors[`lines[${index}].${field.key}`])) || undefined">
              <summary class="mb-8px cursor-pointer text-13px">材质与规格</summary>
              <div class="grid grid-cols-2 gap-x-12px">
                <NFormItem v-for="field in specs" :key="field.key" :label="field.label"
                  :label-for="`plan-line-${index}-${field.key}`" :feedback="fieldErrors[`lines[${index}].${field.key}`]"
                  :validation-status="fieldErrors[`lines[${index}].${field.key}`] ? 'error' : undefined">
                  <NInput :value="line[field.key] ?? ''" :maxlength="field.limit"
                    :input-props="{ id: `plan-line-${index}-${field.key}` }"
                    @update:value="value => line[field.key] = value" />
                </NFormItem>
              </div>
            </details>
          </NCard>
        </NForm>
        <template v-else-if="detail && !detailLoading">
          <NDescriptions :column="1" label-placement="left" bordered class="mb-16px">
            <NDescriptionsItem label="状态">{{ statusLabels[detail.status] }}</NDescriptionsItem>
            <NDescriptionsItem label="需求车间">{{ detail.department }}</NDescriptionsItem>
            <NDescriptionsItem label="用途">{{ detail.purpose }}</NDescriptionsItem>
            <NDescriptionsItem label="需求日期">{{ detail.neededOn }}</NDescriptionsItem>
            <NDescriptionsItem v-if="lastSubmission" label="最近提交人">
              {{ lastSubmission.submittedByName ?? lastSubmission.submittedBy }}
            </NDescriptionsItem>
            <NDescriptionsItem v-if="lastSubmission" label="最近提交时间（北京时间）">
              {{ time.format(new Date(lastSubmission.submittedAt)) }}
            </NDescriptionsItem>
          </NDescriptions>
          <h3 class="mb-10px font-600">{{ lineHeading }}</h3>
          <NDataTable :columns="lineColumns" :data="detailLines" :row-key="row => row.planLineId" :scroll-x="650" />
        </template>
        <NAlert v-if="viewingOwnSubmission" type="info" class="mt-16px">本轮由你提交，请由另一位审核员处理。</NAlert>
        <section v-if="detail?.status === 'APPROVED' && !detailLoading" class="mt-20px" aria-label="合同签约进度">
          <div class="mb-8px flex flex-wrap items-center justify-between gap-8px">
            <h3 class="font-600">合同签约进度</h3>
            <RouterLink class="text-primary" :to="{ path: '/purchase-contracts', query: { planId: detail.planId } }">
              查看关联采购合同
            </RouterLink>
          </div>
          <NCard v-for="{ line, commitment } in signingLines" :key="line.planLineId" size="small" class="mb-8px" :title="line.materialName">
            <p>需求 {{ commitment.demandQuantity }} · 执行中签约 {{ commitment.signedQuantity }} · 可签 {{ commitment.availableQuantity }} {{ line.unit }}</p>
            <p class="mt-4px">正式到货 {{ commitment.acceptedQuantity }} · 已签未到 {{ commitment.signedOutstandingQuantity }} {{ line.unit }}</p>
            <ul v-if="commitment.contracts.length" class="mt-8px grid gap-6px">
              <li v-for="link in commitment.contracts" :key="link.contractLineId" class="flex flex-wrap gap-8px">
                <RouterLink class="text-primary" :to="{ path: '/purchase-contracts', query: { id: link.contractId } }">
                  {{ link.contractNumber }}
                </RouterLink>
                <span>{{ link.supplierName }} · {{ contractStatusLabels[link.status] }} · 分配 {{ link.quantity }} {{ line.unit }}</span>
              </li>
            </ul>
            <RouterLink v-if="isBuyer && commitment.availableQuantity !== '0.000' && commitment.contracts.some(link => link.status === 'CLOSED')"
              class="mt-8px inline-block text-primary"
              :to="{ path: '/purchase-contracts', query: { planId: detail.planId, planLineId: line.planLineId } }">
              按余量补签合同
            </RouterLink>
          </NCard>
        </section>
        <section v-if="rounds.length && !detailLoading" class="mt-20px" aria-labelledby="purchase-review-history">
          <h3 id="purchase-review-history" class="mb-8px font-600">提交与审核历史</h3>
          <NCollapse>
            <NCollapseItem v-for="{ submission, round, review: entry } in rounds" :key="submission.snapshot.plan.version"
              :name="round" :title="`第 ${round} 轮 · ${entry ? (entry.decision === 'APPROVE' ? '已通过' : '已驳回') : '待审核'}`">
              <NDescriptions :column="1" label-placement="left" size="small" class="mb-12px">
                <NDescriptionsItem label="提交人">{{ submission.submittedByName ?? submission.submittedBy }}</NDescriptionsItem>
                <NDescriptionsItem label="提交时间（北京时间）">{{ time.format(new Date(submission.submittedAt)) }}</NDescriptionsItem>
                <NDescriptionsItem label="需求车间">{{ submission.snapshot.plan.department }}</NDescriptionsItem>
                <NDescriptionsItem label="用途">{{ submission.snapshot.plan.purpose }}</NDescriptionsItem>
                <NDescriptionsItem label="需求日期">{{ submission.snapshot.plan.neededOn }}</NDescriptionsItem>
                <NDescriptionsItem v-if="entry" label="审核人">{{ entry.reviewedByName ?? entry.reviewedBy }}</NDescriptionsItem>
                <NDescriptionsItem v-if="entry" label="审核时间（北京时间）">{{ time.format(new Date(entry.reviewedAt)) }}</NDescriptionsItem>
                <NDescriptionsItem v-if="entry?.reason" label="审核意见">{{ entry.reason }}</NDescriptionsItem>
              </NDescriptions>
              <NDataTable :columns="lineColumns" :data="submission.snapshot.lines" :row-key="row => row.planLineId" :scroll-x="650" />
            </NCollapseItem>
          </NCollapse>
        </section>
        <template #footer>
          <div class="w-full">
            <NFormItem v-if="canReview" label="审核意见（驳回必填）" label-for="plan-review-reason"
              :feedback="fieldErrors.reason" :validation-status="fieldErrors.reason ? 'error' : undefined">
              <NInput v-model:value="reviewReason" :input-props="{ id: 'plan-review-reason' }" :maxlength="200"
                :disabled="Boolean(action)" placeholder="填写审核意见" />
            </NFormItem>
            <NSpace justify="end">
              <NButton :disabled="Boolean(action)" @click="drawer = false">关闭</NButton>
              <NButton v-if="editing && !detailLoading" attr-type="submit" form="plan-draft" :loading="action === 'save'"
                :disabled="createUnconfirmed || (Boolean(action) && action !== 'save')">保存草稿</NButton>
              <NButton v-if="editing && detail" type="primary" :loading="action === 'submit'"
                :disabled="changed || (Boolean(action) && action !== 'submit')" @click="submit">提交审核</NButton>
              <NButton v-if="canReview" type="error" secondary :loading="action === 'REJECT'"
                :disabled="Boolean(action) && action !== 'REJECT'" @click="review('REJECT')">驳回计划</NButton>
              <NButton v-if="canReview" type="primary" :loading="action === 'APPROVE'"
                :disabled="Boolean(action) && action !== 'APPROVE'" @click="review('APPROVE')">通过审核</NButton>
            </NSpace>
          </div>
        </template>
      </NDrawerContent>
    </NDrawer>
  </section>
</template>
