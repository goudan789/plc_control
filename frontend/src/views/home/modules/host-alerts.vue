<script setup lang="ts">
import { ref, watch, onUnmounted } from 'vue';
import { fetchAlert, fetchHostAlerts } from '@/service/api/workshop';
import type { Collector, HostAlert, WorkshopHost } from '@/service/api/workshop';

const props = defineProps<{ host: WorkshopHost; collectors: Collector[] }>();
const page = ref(1);
const rows = ref<HostAlert[]>([]);
const total = ref(0);
const selectedId = ref('');
const detail = ref<HostAlert>();
const error = ref('');
const loading = ref(true);
const formatter = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' });
const stamp = (iso: string) => formatter.format(new Date(iso));
function duration(alert: HostAlert) {
  const end = alert.recoveredAt ? Date.parse(alert.recoveredAt) : Date.now();
  const seconds = Math.max(0, Math.floor((end - Date.parse(alert.detectedAt)) / 1000));
  return `${Math.floor(seconds / 3600)} 小时 ${Math.floor(seconds % 3600 / 60)} 分 ${seconds % 60} 秒`;
}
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
  detail.value = undefined;
  selectedId.value = selectedId.value === id ? '' : id;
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
        <NDescriptions v-if="detail && detail.alertId === alert.alertId" class="mt-8px" :column="1" bordered label-placement="top">
          <NDescriptionsItem label="告警编号">{{ detail.alertId }}</NDescriptionsItem>
          <NDescriptionsItem v-if="detail.triggerEvidence.lastHeartbeatAt" label="最后有效上报（北京时间）">{{ stamp(detail.triggerEvidence.lastHeartbeatAt) }}</NDescriptionsItem>
          <template v-if="detail.type === 'DATA_STALE'">
            <NDescriptionsItem v-if="detail.triggerEvidence.baselineAt" label="停更计时起点">{{ stamp(detail.triggerEvidence.baselineAt) }}</NDescriptionsItem>
            <NDescriptionsItem label="停更前最近实时采样">{{ detail.triggerEvidence.lastLiveSampledAt ? stamp(detail.triggerEvidence.lastLiveSampledAt) : '尚无实时样本' }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.triggerEvidence.lastLiveReceivedAt" label="停更前平台接收">{{ stamp(detail.triggerEvidence.lastLiveReceivedAt) }}</NDescriptionsItem>
          </template>
          <NDescriptionsItem label="平台发现时间">{{ stamp(detail.detectedAt) }}</NDescriptionsItem>
          <NDescriptionsItem label="持续时长">{{ duration(detail) }}</NDescriptionsItem>
          <template v-if="detail.type === 'DATA_STALE'">
            <NDescriptionsItem label="恢复样本">{{ detail.recoveryEvidence.sampledAt ? '序号 ' + detail.recoveryEvidence.sampleSeq + ' · ' + stamp(detail.recoveryEvidence.sampledAt) : '等待新实时样本' }}</NDescriptionsItem>
            <NDescriptionsItem v-if="detail.recoveryEvidence.receivedAt" label="恢复样本接收">{{ stamp(detail.recoveryEvidence.receivedAt) }}</NDescriptionsItem>
          </template>
          <NDescriptionsItem v-else label="恢复心跳">{{ detail.recoveryEvidence.heartbeatTimes?.map(stamp).join('、') || '尚无恢复证据' }}</NDescriptionsItem>
          <NDescriptionsItem label="确认恢复时间">{{ detail.recoveredAt ? stamp(detail.recoveredAt) : '等待恢复' }}</NDescriptionsItem>
        </NDescriptions>
      </NListItem>
    </NList>
    <NPagination v-if="total > 5" v-model:page="page" :page-size="5" :item-count="total" @update:page="selectedId = ''; detail = undefined" />
  </section>
</template>
