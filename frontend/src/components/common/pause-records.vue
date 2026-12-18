<script setup lang="ts">
import type { MonitoringPause } from '@/service/api/workshop';

defineProps<{ records: MonitoringPause[]; labels?: Record<string, string> }>();
const formatter = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'short' });
const stamp = (iso: string) => formatter.format(new Date(iso));
</script>

<template>
  <NList bordered>
    <NListItem v-for="pause in records" :key="pause.pauseId">
      <div class="flex items-center justify-between gap-8px">
        <strong>{{ labels?.[pause.subjectId] || (pause.subjectType === 'HOST' ? '主机暂停' : '程序暂停') }}</strong>
        <NTag size="small" :type="pause.status === 'ACTIVE' ? 'warning' : 'default'">{{ pause.status === 'ACTIVE' ? '生效中' : '已结束' }}</NTag>
      </div>
      <div class="whitespace-pre-wrap break-words">{{ pause.reason }}</div>
      <div class="text-12px opacity-75">开始 {{ stamp(pause.startedAt) }} · 计划结束 {{ stamp(pause.endsAt) }}</div>
      <div v-if="pause.actualEndedAt" class="text-12px opacity-75">
        实际结束 {{ stamp(pause.actualEndedAt) }}{{ pause.endedBy ? ' · 提前结束' : ' · 自动到期' }}
      </div>
      <div v-if="pause.endReason">结束备注 {{ pause.endReason }}</div>
    </NListItem>
  </NList>
</template>
