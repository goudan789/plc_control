<script setup lang="ts">
import { ref, watch, onUnmounted } from 'vue';
import { useRouter } from 'vue-router';
import AlertEvidence from '@/components/common/alert-evidence.vue';
import { useAuthStore } from '@/store/modules/auth';
import { createWorkOrder, fetchAlert, fetchHostAlerts } from '@/service/api/workshop';
import type { Collector, HostAlert, WorkshopHost } from '@/service/api/workshop';

const props = defineProps<{ host: WorkshopHost; collectors: Collector[] }>();
const auth = useAuthStore();
const router = useRouter();
const creating = ref(false);
const formAlertId = ref('');
const note = ref('');
const createError = ref('');
const page = ref(1);
const rows = ref<HostAlert[]>([]);
const total = ref(0);
const selectedId = ref('');
const detail = ref<HostAlert>();
const error = ref('');
const loading = ref(true);
const formatter = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' });
const stamp = (iso: string) => formatter.format(new Date(iso));
let current: AbortController | undefined;

async function refresh() {
  current?.abort();
  const controller = new AbortController();
  current = controller;
  error.value = '';
  const list = await fetchHostAlerts(props.host.hostId, page.value, controller.signal);
  if (current !== controller) return;
  loading.value = false;
  if (list.error) { error.value = '告警记录读取失败'; return; }
  rows.value = list.data.items;
  total.value = list.data.total;
  if (!selectedId.value) return;
  const response = await fetchAlert(selectedId.value, controller.signal);
  if (current !== controller) return;
  if (response.error) error.value = '告警详情读取失败';
  else detail.value = response.data;
}

watch([page, selectedId, () => props.host.state, () => props.host.recoveryHeartbeatCount,
  () => props.collectors.map(c => [c.collectorId, c.state, c.recoveryHeartbeatCount, ...c.activeAlertIds].join(':')).join(','),
  () => props.host.activeAlertIds.join(',')], refresh, { immediate: true });
onUnmounted(() => { current?.abort(); current = undefined; });

function select(id: string) {
  formAlertId.value = '';
  createError.value = '';
  detail.value = undefined;
  selectedId.value = selectedId.value === id ? '' : id;
}

function openOrder(id: string) {
  void router.push({ path: '/work-orders', query: { id } });
}

async function submit(alertId: string) {
  if (creating.value) return;
  creating.value = true;
  createError.value = '';
  try {
    const response = await createWorkOrder(alertId, note.value.trim());
    if (response.error) {
      createError.value = response.error.response?.data?.message || '工单提交失败，请重试。';
      return;
    }
    formAlertId.value = '';
    openOrder(response.data.workOrderId);
  } finally {
    creating.value = false;
  }
}
</script>

<template>
  <section class="mt-20px">
    <h3 class="mb-8px font-600">监控告警</h3>
    <div v-if="error" role="alert">{{ error }} <NButton text @click="refresh">重试</NButton></div>
    <div v-else-if="loading">正在读取告警…</div>
    <div v-else-if="!rows.length">暂无告警记录</div>
    <NList v-if="rows.length">
      <NListItem v-for="alert in rows" :key="alert.alertId">
        <NButton text type="primary" @click="select(alert.alertId)">
          {{ alert.subjectType === 'HOST' ? '主机' : props.collectors.find(c => c.collectorId === alert.subjectId)?.code || '采集程序' }} · {{ alert.type === 'DATA_STALE' ? '数据停更' : '心跳失联' }} · {{ stamp(alert.detectedAt) }} · {{ alert.status === 'ACTIVE' ? '活动告警' : '已恢复' }}
        </NButton>
        <div v-if="detail && detail.alertId === alert.alertId" class="mt-8px">
          <AlertEvidence :alert="detail" />
          <div class="mt-12px">
            <NButton v-if="detail.workOrderId" type="primary" secondary @click="openOrder(detail.workOrderId)">查看关联工单</NButton>
            <template v-else-if="auth.userInfo.roles.includes('DUTY')">
              <NButton v-if="formAlertId !== alert.alertId" type="primary" @click="formAlertId = alert.alertId; note = ''">从告警建单</NButton>
              <NForm v-else @submit.prevent="submit(alert.alertId)">
                <NFormItem label="建单备注（选填）" label-for="work-order-note">
                  <NInput v-model:value="note" type="textarea" :maxlength="200" show-count
                    :input-props="{ id: 'work-order-note' }" :disabled="creating" />
                </NFormItem>
                <NAlert v-if="createError" class="mb-8px" type="error" role="alert">{{ createError }}</NAlert>
                <NSpace justify="end">
                  <NButton :disabled="creating" @click="formAlertId = ''">取消</NButton>
                  <NButton type="primary" attr-type="submit" :loading="creating">确认建单</NButton>
                </NSpace>
              </NForm>
            </template>
          </div>
        </div>
      </NListItem>
    </NList>
    <NPagination v-if="total > 5" v-model:page="page" :page-size="5" :item-count="total" @update:page="selectedId = ''; detail = undefined" />
  </section>
</template>
