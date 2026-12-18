<script setup lang="ts">
import PauseRecords from './pause-records.vue';
import type { HostAlert } from '@/service/api/workshop';

defineProps<{ alert: HostAlert }>();

const formatter = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' });
const stamp = (iso: string) => formatter.format(new Date(iso));

function duration(alert: HostAlert) {
  const end = alert.recoveredAt ? Date.parse(alert.recoveredAt) : Date.now();
  const seconds = Math.max(0, Math.floor((end - Date.parse(alert.detectedAt)) / 1000));
  return `${Math.floor(seconds / 3600)} 小时 ${Math.floor(seconds % 3600 / 60)} 分 ${seconds % 60} 秒`;
}
</script>

<template>
  <NDescriptions :column="1" bordered label-placement="top">
    <NDescriptionsItem label="告警编号">{{ alert.alertId }}</NDescriptionsItem>
    <NDescriptionsItem v-if="alert.triggerEvidence.lastHeartbeatAt" label="最后有效上报（北京时间）">{{ stamp(alert.triggerEvidence.lastHeartbeatAt) }}</NDescriptionsItem>
    <template v-if="alert.type === 'DATA_STALE'">
      <NDescriptionsItem v-if="alert.triggerEvidence.baselineAt" label="停更计时起点">{{ stamp(alert.triggerEvidence.baselineAt) }}</NDescriptionsItem>
      <NDescriptionsItem label="停更前最近实时采样">{{ alert.triggerEvidence.lastLiveSampledAt ? stamp(alert.triggerEvidence.lastLiveSampledAt) : '尚无实时样本' }}</NDescriptionsItem>
      <NDescriptionsItem v-if="alert.triggerEvidence.lastLiveReceivedAt" label="停更前平台接收">{{ stamp(alert.triggerEvidence.lastLiveReceivedAt) }}</NDescriptionsItem>
    </template>
    <NDescriptionsItem label="平台发现时间">{{ stamp(alert.detectedAt) }}</NDescriptionsItem>
    <NDescriptionsItem label="持续时长">{{ duration(alert) }}</NDescriptionsItem>
    <template v-if="alert.type === 'DATA_STALE'">
      <NDescriptionsItem label="恢复样本">{{ alert.recoveryEvidence.sampledAt ? '序号 ' + alert.recoveryEvidence.sampleSeq + ' · ' + stamp(alert.recoveryEvidence.sampledAt) : '等待新实时样本' }}</NDescriptionsItem>
      <NDescriptionsItem v-if="alert.recoveryEvidence.receivedAt" label="恢复样本接收">{{ stamp(alert.recoveryEvidence.receivedAt) }}</NDescriptionsItem>
    </template>
    <NDescriptionsItem v-else label="恢复心跳">{{ alert.recoveryEvidence.heartbeatTimes?.map(stamp).join('、') || '尚无恢复证据' }}</NDescriptionsItem>
    <NDescriptionsItem label="确认恢复时间">{{ alert.recoveredAt ? stamp(alert.recoveredAt) : '等待恢复' }}</NDescriptionsItem>
  </NDescriptions>
  <NCollapse v-if="alert.pauses?.length" class="mt-8px">
    <NCollapseItem title="告警期间的监控暂停" name="alert-pauses">
      <PauseRecords :records="alert.pauses" />
    </NCollapseItem>
  </NCollapse>
</template>
