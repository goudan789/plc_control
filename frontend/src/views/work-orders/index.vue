<script setup lang="ts">
import { computed, h, ref, watch, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import AlertEvidence from '@/components/common/alert-evidence.vue';
import { useAppStore } from '@/store/modules/app';
import { useAuthStore } from '@/store/modules/auth';
import { claimWorkOrder, closeWorkOrder, fetchWorkOrder, fetchWorkOrders, releaseWorkOrder } from '@/service/api/workshop';
import type { WorkOrder, WorkOrderDetail, WorkOrderStatus } from '@/service/api/workshop';

const route = useRoute();
const router = useRouter();
const app = useAppStore();
const auth = useAuthStore();
const isRepairer = computed(() => auth.userInfo.roles.includes('REPAIR'));
const isDuty = computed(() => auth.userInfo.roles.includes('DUTY'));
const mineOnly = ref(false);
const resolution = ref('');
const resolutionVersion = ref<number>();
const releaseReason = ref('');
const releaseVersion = ref<number>();
const showRelease = computed(() => releaseVersion.value !== undefined);
const releaseReasonLength = computed(() => Array.from(releaseReason.value.trim()).length);
const actionError = ref('');
type ActionKind = 'claim' | 'close' | 'release';
const action = ref<{ kind: ActionKind; orderId: string }>();
let mounted = true;
const eventLabels: Record<string, string> = { CREATED: '创建工单', CLAIMED: '认领工单', RELEASED: '退回待认领', CLOSED: '结单' };
const rows = ref<WorkOrder[]>([]);
const page = ref(1);
const pageSize = 20;
const resolutionLength = computed(() => Array.from(resolution.value.trim()).length);
const total = ref(0);
const status = ref<WorkOrderStatus | undefined>();
const loading = ref(true);
const listError = ref('');
const detail = ref<WorkOrderDetail>();
const detailAction = computed(() => action.value?.orderId === detail.value?.workOrderId ? action.value?.kind : undefined);
const ownsDetail = computed(() => Boolean(detail.value?.assigneeId && detail.value.assigneeId === auth.userInfo.userId));
const detailError = ref('');
const showDetail = ref(false);
let listRequest: AbortController | undefined;
let detailRequest: AbortController | undefined;

const labels: Record<WorkOrderStatus, string> = { UNASSIGNED: '待认领', IN_PROGRESS: '处理中', CLOSED: '已结单' };
const alertTypes: Record<WorkOrder['alertType'], string> = {
  HOST_HEARTBEAT_LOST: '主机失联', COLLECTOR_HEARTBEAT_LOST: '采集程序失联', DATA_STALE: '数据停更'
};
const statuses = Object.entries(labels).map(([value, label]) => ({ value, label }));
const formatter = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' });
const timestamp = (value: string) => formatter.format(new Date(value));

function open(id: string) {
  void router.push({ query: { id } });
}
const columns: DataTableColumns<WorkOrder> = [
  {
    title: '工单编号', key: 'workOrderNumber',
    render: row => h(NButton, { text: true, type: 'primary', onClick: () => open(row.workOrderId) }, () => row.workOrderNumber)
  },
  { title: '告警类型', key: 'alertType', render: row => alertTypes[row.alertType] },
  { title: '状态', key: 'status', render: row => h(NTag, { size: 'small' }, () => labels[row.status]) },
  { title: '认领人', key: 'assigneeName', render: row => row.assigneeName || '待认领' },
  { title: '建单时间（北京时间）', key: 'createdAt', render: row => timestamp(row.createdAt) }
];

async function loadList() {
  listRequest?.abort();
  const controller = new AbortController();
  listRequest = controller;
  listError.value = '';
  loading.value = true;
  const response = await fetchWorkOrders({
    page: page.value, status: status.value ?? undefined, assigneeId: mineOnly.value ? auth.userInfo.userId : undefined
  }, controller.signal);
  if (listRequest !== controller) return;
  loading.value = false;
  if (response.error) {
    listError.value = '工单读取失败，请重试。';
    return;
  }
  const lastPage = Math.max(1, Math.ceil(response.data.total / pageSize));
  if (page.value > lastPage) {
    page.value = lastPage;
    return;
  }
  rows.value = response.data.items;
  total.value = response.data.total;
}

async function loadDetail() {
  detailRequest?.abort();
  detailRequest = undefined;
  detail.value = undefined;
  detailError.value = '';
  const id = route.query.id;
  showDetail.value = typeof id === 'string' && id.length > 0;
  if (typeof id !== 'string' || !id) return;
  const controller = new AbortController();
  detailRequest = controller;
  const response = await fetchWorkOrder(id, controller.signal);
  if (detailRequest !== controller) return;
  if (response.error) {
    detailError.value = response.error.response?.data?.message || '工单详情读取失败。';
    return;
  }
  const version = response.data.version;
  if ((releaseVersion.value !== undefined && releaseVersion.value !== version)
      || (resolutionVersion.value !== undefined && resolutionVersion.value !== version)) {
    clearDrafts();
    actionError.value ||= '工单版本已变化，请核对当前认领人后重新操作。';
  }
  detail.value = response.data;
}

function beginRelease(version: number) {
  releaseReason.value = '';
  releaseVersion.value = version;
  actionError.value = '';
}

function cancelRelease() {
  releaseVersion.value = undefined;
  releaseReason.value = '';
}

function updateResolution(value: string) {
  resolution.value = value;
  resolutionVersion.value = value ? detail.value?.version : undefined;
}

function clearDrafts() {
  updateResolution('');
  cancelRelease();
}

async function submit(kind: ActionKind) {
  const order = detail.value;
  if (!order || action.value) return;
  const version = kind === 'release' ? releaseVersion.value
    : kind === 'close' ? resolutionVersion.value : order.version;
  if (version === undefined || version !== order.version) return;
  action.value = { kind, orderId: order.workOrderId };
  actionError.value = '';
  try {
    const send = {
      claim: () => claimWorkOrder(order.workOrderId, version),
      close: () => closeWorkOrder(order.workOrderId, version, resolution.value.trim()),
      release: () => releaseWorkOrder(order.workOrderId, version, releaseReason.value.trim())
    };
    const response = await send[kind]();
    if (!mounted) return;
    void loadList();
    if (route.query.id !== order.workOrderId) return;
    if (response.error) {
      actionError.value = response.error.response?.data?.message || '操作结果未确认，请查看当前工单后再决定。';
    } else {
      clearDrafts();
    }
    await loadDetail();
  } finally {
    action.value = undefined;
  }
}

function close(visible: boolean) {
  if (!visible) void router.replace({ query: {} });
}

watch([page, status, mineOnly], loadList, { immediate: true });
watch(() => route.query.id, () => {
  clearDrafts();
  actionError.value = '';
  void loadDetail();
}, { immediate: true });
onUnmounted(() => {
  mounted = false;
  listRequest?.abort();
  listRequest = undefined;
  detailRequest?.abort();
  detailRequest = undefined;
});
</script>

<template>
  <NCard title="工单列表" :bordered="false" size="small" class="card-wrapper">
    <div class="mb-16px flex flex-wrap items-center gap-12px">
      <NSelect v-model:value="status" class="max-w-180px" clearable placeholder="全部状态" :options="statuses"
        aria-label="工单状态" @update:value="page = 1" />
      <NCheckbox v-if="isRepairer" v-model:checked="mineOnly" @update:checked="page = 1">我的工单</NCheckbox>
      <NButton secondary @click="loadList">刷新</NButton>
    </div>
    <NAlert v-if="listError" type="error" role="alert">{{ listError }}</NAlert>
    <div v-else-if="loading" role="status" class="py-24px text-center">正在读取工单…</div>
    <NEmpty v-else-if="!rows.length" class="py-24px" description="暂无工单" />
    <NList v-else-if="app.isMobile" bordered>
      <NListItem v-for="item in rows" :key="item.workOrderId">
        <div class="flex items-center justify-between">
          <NButton text type="primary" @click="open(item.workOrderId)">{{ item.workOrderNumber }}</NButton>
          <NTag size="small">{{ labels[item.status] }}</NTag>
        </div>
        <div>{{ alertTypes[item.alertType] }} · {{ timestamp(item.createdAt) }}</div>
        <div v-if="item.assigneeName">认领人 {{ item.assigneeName }}</div>
      </NListItem>
    </NList>
    <NDataTable v-else :columns="columns" :data="rows" :pagination="false" :row-key="row => row.workOrderId" />
    <NPagination v-if="total > pageSize" v-model:page="page" class="mt-12px" :page-size="pageSize" :item-count="total" />

    <NDrawer :show="showDetail" :width="app.isMobile ? '100%' : 520" placement="right" @update:show="close">
      <NDrawerContent title="工单详情" closable>
        <NAlert v-if="detailError" type="error" role="alert">{{ detailError }} <NButton text @click="loadDetail">重试</NButton></NAlert>
        <div v-else-if="!detail" role="status">正在读取工单详情…</div>
        <template v-else>
          <div class="mb-12px flex items-center justify-between">
            <h2 class="text-20px font-600">{{ detail.workOrderNumber }}</h2>
            <NTag>{{ labels[detail.status] }}</NTag>
          </div>
          <div class="mb-12px flex flex-wrap items-center justify-between gap-8px">
            <span v-if="detail.assigneeName">认领人 {{ detail.assigneeName }}</span>
            <div class="flex gap-8px">
              <NButton size="small" secondary :disabled="Boolean(action)" @click="loadDetail">刷新详情</NButton>
              <NButton v-if="isRepairer && detail.status === 'UNASSIGNED'" size="small" type="primary"
                :loading="detailAction === 'claim'" :disabled="Boolean(action)" @click="submit('claim')">认领工单</NButton>
              <NButton v-if="isDuty && detail.status === 'IN_PROGRESS' && !showRelease" size="small" type="warning"
                secondary :disabled="Boolean(action)" @click="beginRelease(detail.version)">退回待认领</NButton>
            </div>
          </div>
          <NAlert v-if="actionError" type="warning" role="alert" class="mb-12px">{{ actionError }}</NAlert>
          <NForm v-if="isDuty && detail.status === 'IN_PROGRESS' && showRelease" class="mb-16px" @submit.prevent="submit('release')">
            <NFormItem label="退回原因" label-for="work-order-release-reason">
              <NInput v-model:value="releaseReason" type="textarea" :maxlength="400"
                :input-props="{ id: 'work-order-release-reason', 'aria-describedby': 'work-order-release-length' }"
                :disabled="Boolean(action)" />
            </NFormItem>
            <p id="work-order-release-length" class="mb-8px text-12px">{{ releaseReasonLength }} / 200</p>
            <NSpace>
              <NButton :disabled="Boolean(action)" @click="cancelRelease(); actionError = ''">取消</NButton>
              <NButton type="warning" attr-type="submit" :loading="detailAction === 'release'"
                :disabled="!releaseReasonLength || releaseReasonLength > 200 || Boolean(action)">确认退回</NButton>
            </NSpace>
          </NForm>
          <template v-if="isRepairer && ownsDetail && detail.status === 'IN_PROGRESS'">
            <NForm v-if="detail.alertRecoveredAt" class="mb-16px" @submit.prevent="submit('close')">
              <NFormItem label="处理结果" label-for="work-order-resolution">
                <NInput :value="resolution" type="textarea" :maxlength="2000" @update:value="updateResolution"
                  :input-props="{ id: 'work-order-resolution', 'aria-describedby': 'work-order-resolution-length' }"
                  :disabled="Boolean(action)" />
              </NFormItem>
              <p id="work-order-resolution-length" class="mb-8px text-12px">{{ resolutionLength }} / 1000</p>
              <NButton type="primary" attr-type="submit" :loading="detailAction === 'close'"
                :disabled="!resolutionLength || resolutionLength > 1000 || Boolean(action)">确认结单</NButton>
            </NForm>
            <NAlert v-else type="info" class="mb-12px">关联告警尚未恢复。恢复后可以填写处理结果并结单。</NAlert>
          </template>
          <section class="mb-16px">
            <h3 class="mb-6px font-600">处理记录</h3>
            <NList bordered>
              <NListItem v-for="(event, index) in detail.events" :key="index">
                <strong>{{ eventLabels[event.action] || event.action }}</strong>
                <div>{{ event.actorName }} · {{ timestamp(event.occurredAt) }}</div>
                <div v-if="event.fromStatus">{{ labels[event.fromStatus] }} → {{ labels[event.toStatus] }}</div>
                <p v-if="event.detail" class="break-words whitespace-pre-wrap">{{ event.detail }}</p>
              </NListItem>
            </NList>
          </section>
          <h3 class="mb-6px font-600">原告警 · {{ alertTypes[detail.alertType] }}</h3>
          <AlertEvidence :alert="detail.alert" />
        </template>
      </NDrawerContent>
    </NDrawer>
  </NCard>
</template>
