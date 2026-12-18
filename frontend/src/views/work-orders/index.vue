<script setup lang="ts">
import { h, ref, watch, onUnmounted } from 'vue';
import { useRoute, useRouter } from 'vue-router';
import { NButton, NTag } from 'naive-ui';
import type { DataTableColumns } from 'naive-ui';
import AlertEvidence from '@/components/common/alert-evidence.vue';
import { useAppStore } from '@/store/modules/app';
import { fetchWorkOrder, fetchWorkOrders } from '@/service/api/workshop';
import type { WorkOrder, WorkOrderDetail, WorkOrderStatus } from '@/service/api/workshop';

const route = useRoute();
const router = useRouter();
const app = useAppStore();
const rows = ref<WorkOrder[]>([]);
const page = ref(1);
const total = ref(0);
const status = ref<WorkOrderStatus | undefined>();
const loading = ref(true);
const listError = ref('');
const detail = ref<WorkOrderDetail>();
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
  { title: '建单时间（北京时间）', key: 'createdAt', render: row => timestamp(row.createdAt) }
];

async function loadList() {
  listRequest?.abort();
  const controller = new AbortController();
  listRequest = controller;
  listError.value = '';
  loading.value = true;
  const response = await fetchWorkOrders(page.value, status.value ?? undefined, controller.signal);
  if (listRequest !== controller) return;
  loading.value = false;
  if (response.error) {
    listError.value = '工单读取失败，请重试。';
    return;
  }
  rows.value = response.data.items;
  total.value = response.data.total;
}

async function loadDetail() {
  detailRequest?.abort();
  detail.value = undefined;
  detailError.value = '';
  const id = route.query.id;
  showDetail.value = typeof id === 'string' && id.length > 0;
  if (typeof id !== 'string' || !id) return;
  const controller = new AbortController();
  detailRequest = controller;
  const response = await fetchWorkOrder(id, controller.signal);
  if (detailRequest !== controller) return;
  if (response.error) detailError.value = response.error.response?.data?.message || '工单详情读取失败。';
  else detail.value = response.data;
}

function close(visible: boolean) {
  if (!visible) void router.replace({ query: {} });
}

watch([page, status], loadList, { immediate: true });
watch(() => route.query.id, loadDetail, { immediate: true });
onUnmounted(() => {
  listRequest?.abort();
  listRequest = undefined;
  detailRequest?.abort();
  detailRequest = undefined;
});
</script>

<template>
  <NCard title="工单列表" :bordered="false" size="small" class="card-wrapper">
    <div class="mb-16px flex items-center gap-12px">
      <NSelect v-model:value="status" class="max-w-180px" clearable placeholder="全部状态" :options="statuses"
        aria-label="工单状态" @update:value="page = 1" />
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
      </NListItem>
    </NList>
    <NDataTable v-else :columns="columns" :data="rows" :pagination="false" :row-key="row => row.workOrderId" />
    <NPagination v-if="total > 20" v-model:page="page" class="mt-12px" :page-size="20" :item-count="total" />

    <NDrawer :show="showDetail" :width="app.isMobile ? '100%' : 520" placement="right" @update:show="close">
      <NDrawerContent title="工单详情" closable>
        <NAlert v-if="detailError" type="error" role="alert">{{ detailError }} <NButton text @click="loadDetail">重试</NButton></NAlert>
        <div v-else-if="!detail" role="status">正在读取工单详情…</div>
        <template v-else>
          <div class="mb-12px flex items-center justify-between">
            <h2 class="text-20px font-600">{{ detail.workOrderNumber }}</h2>
            <NTag>{{ labels[detail.status] }}</NTag>
          </div>
          <section class="mb-16px">
            <h3 class="mb-6px font-600">处理记录</h3>
            <NList bordered>
              <NListItem v-for="(event, index) in detail.events" :key="index">
                <strong>{{ event.action === 'CREATED' ? '创建工单' : event.action }}</strong>
                <div>{{ event.actorName }} · {{ timestamp(event.occurredAt) }}</div>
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
