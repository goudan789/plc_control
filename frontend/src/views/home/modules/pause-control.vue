<script setup lang="ts">
import { computed, ref } from 'vue';
import { useAuthStore } from '@/store/modules/auth';
import { createMonitoringPause, endMonitoringPause } from '@/service/api/workshop';
import type { MonitoringPause } from '@/service/api/workshop';

const props = defineProps<{
  subjectType: MonitoringPause['subjectType'];
  subjectId: string;
  label: string;
  records: MonitoringPause[];
  effectiveIds: string[];
}>();
const emit = defineEmits<{ changed: [] }>();
const auth = useAuthStore();
const direct = computed(() => props.records.find(p => p.subjectId === props.subjectId && p.status === 'ACTIVE'));
const effective = computed(() => props.records.filter(p => props.effectiveIds.includes(p.pauseId)));
const mode = ref<'start' | 'end'>();
const endingId = ref('');
const reason = ref('');
const endsAt = ref<number | null>(null);
const saving = ref(false);
const error = ref('');
let submitted: { key: string; requestId: string } | undefined;

function open(action: 'start' | 'end') {
  reason.value = '';
  error.value = '';
  endsAt.value = Date.now() + 60 * 60 * 1000;
  endingId.value = direct.value?.pauseId ?? '';
  mode.value = action;
}

async function save() {
  if (saving.value || !mode.value) return;
  const note = reason.value.trim();
  error.value = '';
  const end = endsAt.value ? new Date(endsAt.value).toISOString() : '';
  const key = JSON.stringify([note, end]);
  const replaying = submitted?.key === key;
  if (mode.value === 'start' && (!note || !endsAt.value || (!replaying && endsAt.value <= Date.now()))) {
    error.value = '请填写暂停原因，并选择未来的结束时间。';
    return;
  }
  saving.value = true;
  try {
    let response;
    if (mode.value === 'start') {
      if (submitted?.key !== key) submitted = { key, requestId: crypto.randomUUID() };
      response = await createMonitoringPause({
        subjectType: props.subjectType, subjectId: props.subjectId, reason: note, endsAt: end, requestId: submitted.requestId
      });
    } else {
      response = await endMonitoringPause(endingId.value, note);
    }
    if (response.error) {
      error.value = response.error.response?.data?.message || '操作未确认，请重试。';
      emit('changed');
      return;
    }
    submitted = undefined;
    mode.value = undefined;
    emit('changed');
  } finally {
    saving.value = false;
  }
}

function close(visible: boolean) {
  if (!visible && !saving.value) mode.value = undefined;
}
</script>

<template>
  <div v-if="effective.length || auth.userInfo.roles.includes('DUTY')" class="mt-8px">
    <div v-for="pause in effective" :key="pause.pauseId" class="mb-4px text-13px break-words">
      {{ pause.subjectId === subjectId ? '直接暂停' : '继承主机暂停' }} · {{ pause.reason }}
    </div>
    <NButton v-if="auth.userInfo.roles.includes('DUTY')" size="small" secondary
      :aria-label="(direct ? '结束' : '暂停') + ' ' + label + ' 的监控'" @click="open(direct ? 'end' : 'start')">
      {{ direct ? '提前结束暂停' : '暂停监控' }}
    </NButton>
    <NModal :show="Boolean(mode)" preset="card" :title="mode === 'end' ? '提前结束暂停' : '暂停监控'"
      :style="{ width: 'min(460px, calc(100vw - 32px))' }" :mask-closable="false"
      :closable="!saving" :close-on-esc="!saving" @update:show="close">
      <NForm :disabled="saving" @submit.prevent="save">
        <p class="mb-12px font-600">{{ label }}</p>
        <NFormItem v-if="mode === 'start'" label="预计结束时间（本地时间）">
          <NDatePicker v-model:value="endsAt" class="w-full" type="datetime" />
        </NFormItem>
        <NFormItem :label="mode === 'end' ? '结束备注（选填）' : '暂停原因'">
          <NInput v-model:value="reason" type="textarea" :maxlength="200" show-count
            :input-props="{ 'aria-label': mode === 'end' ? '结束备注' : '暂停原因' }" />
        </NFormItem>
        <NAlert v-if="error" type="error" role="alert" class="mb-12px">{{ error }}</NAlert>
        <NSpace justify="end">
          <NButton :disabled="saving" @click="close(false)">取消</NButton>
          <NButton type="primary" attr-type="submit" :loading="saving">{{ mode === 'end' ? '确认结束' : '确认暂停' }}</NButton>
        </NSpace>
      </NForm>
    </NModal>
  </div>
</template>
