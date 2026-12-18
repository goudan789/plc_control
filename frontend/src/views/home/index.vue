<script setup lang="ts">
import { computed, h, nextTick, onMounted, onUnmounted, reactive, ref, watch } from 'vue';
import { NButton, NTag } from 'naive-ui';
import PauseRecords from '@/components/common/pause-records.vue';
import PauseControl from './modules/pause-control.vue';
import HostAlerts from './modules/host-alerts.vue';
import type { DataTableColumns } from 'naive-ui';
import { fetchHost, fetchHosts, registerCollector, registerHost, rotateIngestCredential } from '@/service/api/workshop';
import type { Collector, HostInput, MonitoringPause, WorkshopHost } from '@/service/api/workshop';
import { useAppStore } from '@/store/modules/app';
import { useAuthStore } from '@/store/modules/auth';

const appStore = useAppStore();
const auth = useAuthStore();
const isAdmin = computed(() => auth.userInfo.roles.includes('ADMIN'));
const isMobile = computed(() => appStore.isMobile);
const filters = reactive({ keyword: '', state: '' });
const stateLabels: Record<string, string> = { ONLINE: '在线', PENDING: '待接入', OFFLINE: '监控失联', RECOVERING: '恢复观察', PAUSED: '监控暂停', RESUMING: '等待上报' };
const states = [{ label: '全部状态', value: '' }, ...Object.entries(stateLabels).map(([value, label]) => ({ value, label }))];
const page = ref(1);
const pageSize = 20;
const rows = ref<WorkshopHost[]>([]);
const total = ref(0);
const listTime = ref<number | null>(null);
const listError = ref('');
const querying = ref(true);
const selected = ref<WorkshopHost | null>(null);
const showDrawer = ref(false);
const detailError = ref('');

const collectors = ref<Collector[]>([]);
const pauses = ref<MonitoringPause[]>([]);
const pauseLabels = computed(() => Object.fromEntries([
  ...(selected.value ? [[selected.value.hostId, selected.value.code]] : []),
  ...collectors.value.map(c => [c.collectorId, c.code])
]));
const dataLabels: Record<Collector['dataState'], string> = {
  PENDING: '待采样', FRESH: '更新中', STALE: '数据停更', UNOBSERVABLE: '待确认', PAUSED: '监控暂停'
};
const registrationParent = ref<WorkshopHost | null>(null);
const subjectLabel = computed(() => registrationParent.value ? '采集程序' : '工控机');
const rotationTarget = ref<{ type: 'HOST' | 'COLLECTOR'; id: string; label: string } | null>(null);
const dialog = ref(false);
const dialogTitle = computed(() => rotationTarget.value
  ? (credential.value ? '上报凭据已轮换' : '轮换上报凭据')
  : (credential.value ? subjectLabel.value + '已登记' : '登记' + subjectLabel.value));
const draft = reactive<HostInput>({ code: '', name: '', lineName: '' });
const formErrors = ref<Record<string, string>>({});
const formError = ref('');
const saving = ref(false);
const credential = ref('');
const credentialOwner = ref('');
const registeredHost = ref<WorkshopHost | null>(null);
const copied = ref(false);
const confirmDismiss = ref(false);
const copyMessage = ref('');
const tokenInput = ref<HTMLInputElement | null>(null);
let listRequest: AbortController | undefined;
let detailRequest: AbortController | undefined;
let updateTimer: ReturnType<typeof setInterval>;
let filterTimer: ReturnType<typeof setTimeout> | undefined;
const hhmmss = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', timeStyle: 'medium' });
const dateTime = new Intl.DateTimeFormat('zh-CN', { timeZone: 'Asia/Shanghai', dateStyle: 'short', timeStyle: 'medium' });

function statusText(state: string) {
  if (state === 'UNCONFIRMED') return '待确认';
  return stateLabels[state] || state;
}

function formatHeartbeat(host: Pick<WorkshopHost, 'lastHeartbeatAt'>) {
  return host.lastHeartbeatAt ? dateTime.format(new Date(host.lastHeartbeatAt)) : '尚未收到有效心跳';
}

const columns: DataTableColumns<WorkshopHost> = [
  {
    title: '工控机',
    key: 'code',
    minWidth: 175,
    render: host => h('div', [
      h(NButton, { text: true, type: 'primary', onClick: () => viewHost(host) }, { default: () => host.code }),
      h('div', { class: 'text-12px opacity-70' }, host.name)
    ])
  },
  { title: '程序数', key: 'collectorCount', width: 72 },
  { title: '活动告警', key: 'activeAlertCount', width: 90 },
  { title: '所属产线', key: 'lineName', minWidth: 130 },
  {
    title: '监控状态',
    key: 'state',
    width: 112,
    render: host => h(NTag, { type: host.state === 'ONLINE' ? 'success' : 'warning', bordered: false },
      { default: () => statusText(host.state) })
  },
  { title: '最近有效心跳（北京时间）', key: 'lastHeartbeatAt', minWidth: 220, render: formatHeartbeat }
];

async function loadHosts() {
  if (listRequest || filterTimer || !auth.isLogin) return;
  const controller = new AbortController();
  listRequest = controller;
  const { data, error } = await fetchHosts({
    page: page.value, size: pageSize, keyword: filters.keyword.trim() || undefined, state: filters.state || undefined
  }, controller.signal);
  if (listRequest !== controller) return;

  listRequest = undefined;
  querying.value = false;
  if (error) {
    listError.value = listTime.value ? '刷新失败，当前显示上次成功获取的数据。' : '设备列表读取失败，请重试。';
    return;
  }
  listError.value = '';
  rows.value = data.items;
  total.value = data.total;
  listTime.value = Date.now();
}

function changeQuery() {
  listRequest?.abort();
  listRequest = undefined;
  clearTimeout(filterTimer);
  querying.value = true;
  listError.value = '';
  listTime.value = null;
  filterTimer = setTimeout(() => {
    filterTimer = undefined;
    void loadHosts();
  }, 200);
}

function clearFilters() {
  filters.keyword = filters.state = '';
  page.value = 1;
}

watch(() => [filters.keyword, filters.state], () => { page.value = 1; changeQuery(); });
watch(page, changeQuery);

async function loadDetail() {
  if (!showDrawer.value || !selected.value || detailRequest || !auth.isLogin) return;
  const controller = new AbortController();
  detailRequest = controller;
  const { data, error } = await fetchHost(selected.value.hostId, controller.signal);
  if (detailRequest !== controller) return;

  detailRequest = undefined;
  detailError.value = error ? '设备详情刷新失败，请重试。' : '';
  if (data) {
    selected.value = data.host;
    collectors.value = data.collectors;
    pauses.value = data.pauses;
  }
}

function viewHost(host: WorkshopHost) {
  detailRequest?.abort();
  detailRequest = undefined;
  detailError.value = '';
  collectors.value = [];
  pauses.value = [];
  selected.value = host;
  showDrawer.value = true;
  void loadDetail();
}

watch(showDrawer, visible => {
  if (visible) return;
  detailRequest?.abort();
  detailRequest = undefined;
});

function openRegistration(parent: WorkshopHost | null = null) {
  rotationTarget.value = null;
  registrationParent.value = parent;
  Object.assign(draft, { code: '', name: '', lineName: '' });
  formErrors.value = {};
  formError.value = '';
  dialog.value = true;
}

async function save() {
  if (saving.value) return;
  const input = { code: draft.code.trim(), name: draft.name.trim(), lineName: draft.lineName.trim() };
  if (!/^[A-Za-z0-9_-]{1,32}$/.test(input.code) || !input.name || (!registrationParent.value && !input.lineName)) {
    formError.value = '请填写必填项。编码须为 1 到 32 位英文字母、数字、连字符或下划线。';
    return;
  }
  formError.value = '';
  formErrors.value = {};
  saving.value = true;
  const parent = registrationParent.value;
  const { data, error } = parent ? await registerCollector(parent.hostId, { code: input.code, name: input.name }) : await registerHost(input);
  saving.value = false;
  if (error) {
    const payload = error.response?.data;
    if (payload?.code === 'CODE_EXISTS') formErrors.value = { code: payload.message || '工控机编码已登记。' };
    else if (payload?.fields) formErrors.value = payload.fields;
    else formError.value = payload?.message || '登记失败，请稍后重试。';
    return;
  }
  registeredHost.value = parent ?? { ...input, collectorCount: 0, activeAlertCount: 0, hostId: data.hostId, code: data.code, state: 'PENDING', lastHeartbeatAt: null, recoveryHeartbeatCount: 0, activeAlertIds: [], effectivePauses: [] };
  void loadHosts();
  await showCredential(data.ingestToken, `${data.code} · ${input.name}`);
}

function openRotation(host: WorkshopHost, collector?: Collector) {
  rotationTarget.value = collector
    ? { type: 'COLLECTOR', id: collector.collectorId, label: `${collector.code} · ${collector.name}` }
    : { type: 'HOST', id: host.hostId, label: `${host.code} · ${host.name}` };
  formError.value = '';
  dialog.value = true;
}

async function rotate() {
  const target = rotationTarget.value;
  if (!target || saving.value) return;
  formError.value = '';
  saving.value = true;
  const { data, error } = await rotateIngestCredential(target.type, target.id);
  saving.value = false;
  if (error) {
    formError.value = error.response?.data?.message || '未收到新凭据。请核对程序上报状态，必要时重新轮换。';
    return;
  }
  void loadDetail();
  await showCredential(data.ingestToken, target.label);
}

async function showCredential(token: string, owner: string) {
  credentialOwner.value = owner;
  credential.value = token;
  copied.value = false;
  copyMessage.value = '';
  confirmDismiss.value = false;
  await nextTick();
  tokenInput.value?.focus();
}

async function copyCredential() {
  try {
    await navigator.clipboard.writeText(credential.value);
    copied.value = true;
    copyMessage.value = '上报凭据已复制。';
  } catch {
    tokenInput.value?.select();
    copyMessage.value = '请手动复制上报凭据。';
  }
}

function finishRegistration() {
  if (!copied.value && !confirmDismiss.value) {
    confirmDismiss.value = true;
    return;
  }
  const host = registeredHost.value;
  credential.value = '';
  registeredHost.value = null;
  rotationTarget.value = null;
  dialog.value = false;
  if (host) viewHost(host);
}

onMounted(() => {
  void loadHosts();
  updateTimer = setInterval(() => { void loadHosts(); void loadDetail(); }, 2000);
});
onUnmounted(() => {
  clearInterval(updateTimer);
  clearTimeout(filterTimer);
  listRequest?.abort();
  detailRequest?.abort();
});
</script>

<template>
  <div class="host-page">
    <NCard :bordered="false" size="small" class="card-wrapper">
      <template #header><span class="host-title">工控机总览</span></template>
      <template #header-extra>
        <NButton v-if="isAdmin" type="primary" @click="openRegistration()">
          <template #icon><icon-ic-round-plus class="text-18px" /></template>
          登记工控机
        </NButton>
      </template>
      <div class="host-toolbar">
        <NInput v-model:value="filters.keyword" clearable placeholder="搜索编码、名称或产线"
          :input-props="{ 'aria-label': '搜索工控机' }">
          <template #prefix><icon-ic-round-search /></template>
        </NInput>
        <NSelect v-model:value="filters.state" :options="states" aria-label="监控状态" />
        <span v-if="listTime" class="refresh-note">最近刷新 {{ hhmmss.format(listTime) }}</span>
      </div>
      <NAlert v-if="listError" type="error" class="mb-12px">
        {{ listError }} <NButton text type="primary" @click="loadHosts">重试</NButton>
      </NAlert>

      <div v-if="querying" class="table-empty" role="status"><NSpin size="small" /> 正在查询工控机…</div>
      <NEmpty v-else-if="!rows.length && !listError"
        :description="filters.keyword || filters.state ? '没有符合条件的工控机' : '暂无工控机'" class="table-empty">
        <template #extra>
          <NButton v-if="filters.keyword || filters.state" size="small" @click="clearFilters">清除筛选</NButton>
          <NButton v-else-if="isAdmin" size="small" @click="openRegistration()">登记第一台工控机</NButton>
          <span v-else>请联系管理员登记设备。</span>
        </template>
      </NEmpty>
      <NList v-else-if="rows.length && isMobile" bordered>
        <NListItem v-for="host in rows" :key="host.hostId">
          <div class="mobile-host-title">
            <NButton text type="primary" @click="viewHost(host)">{{ host.code }}</NButton>
            <NTag :type="host.state === 'ONLINE' ? 'success' : 'warning'" :bordered="false">{{ statusText(host.state) }}</NTag>
          </div>
          <div>{{ host.name }} · {{ host.lineName }}</div>
          <div class="refresh-note">最近心跳（北京时间） {{ formatHeartbeat(host) }}</div>
        </NListItem>
      </NList>
      <NDataTable v-else-if="rows.length" :columns="columns" :data="rows" :pagination="false" :row-key="row => row.hostId" />
      <div v-if="listTime" class="host-pagination">
        <span>共 {{ total }} 台</span>
        <NPagination v-if="total > pageSize" v-model:page="page" :page-size="pageSize" :item-count="total" :page-slot="5" />
      </div>
    </NCard>

    <NDrawer v-model:show="showDrawer" :width="isMobile ? '100%' : 430" placement="right">
      <NDrawerContent v-if="selected" title="工控机详情" closable>
        <h2 class="text-22px font-600">{{ selected.name }}</h2>
        <div class="mb-20px mt-4px text-14px opacity-70">{{ selected.code }}</div>
        <NAlert v-if="detailError" type="warning" class="mb-16px">
          {{ detailError }} <NButton text type="primary" @click="loadDetail">重试</NButton>
        </NAlert>
        <NDescriptions label-placement="top" :column="1" bordered title="主机心跳">
          <NDescriptionsItem label="监控状态">
            <NTag :type="selected.state === 'ONLINE' ? 'success' : 'warning'" :bordered="false">{{ statusText(selected.state) }}</NTag>
          </NDescriptionsItem>
          <NDescriptionsItem label="最近有效心跳（北京时间）">{{ formatHeartbeat(selected) }}</NDescriptionsItem>
          <NDescriptionsItem v-if="selected.state === 'RECOVERING'" label="恢复进度">{{ selected.recoveryHeartbeatCount }} / 3 次有效心跳</NDescriptionsItem>
          <NDescriptionsItem label="所属产线">{{ selected.lineName }}</NDescriptionsItem>
        </NDescriptions>
        <PauseControl :key="selected.hostId" subject-type="HOST" :subject-id="selected.hostId" :label="selected.code"
          :records="pauses" :effective-ids="selected.effectivePauses" @changed="loadDetail" />
        <div v-if="isAdmin" class="mt-8px flex justify-end">
          <NButton size="small" @click="openRotation(selected)">轮换主机凭据</NButton>
        </div>
        <section class="mt-20px">
          <div class="flex items-center justify-between mb-8px">
            <h3 class="font-600">采集程序</h3>
            <NButton v-if="isAdmin" size="small" @click="openRegistration(selected)">登记采集程序</NButton>
          </div>
          <p v-if="!collectors.length">暂无登记的采集程序</p>
          <NList v-else bordered>
            <NListItem v-for="c in collectors" :key="c.collectorId">
              <div class="flex items-center justify-between">
                <strong>{{ c.name }} · {{ c.code }}</strong>
                <NTag :type="c.state === 'ONLINE' ? 'success' : 'warning'">{{ statusText(c.state) }}</NTag>
              </div>
              <div class="refresh-note">最近有效心跳（北京时间） {{ formatHeartbeat(c) }}</div>
              <div class="mt-6px flex items-center gap-8px">
                <span>业务数据</span>
                <NTag size="small" :type="c.dataState === 'STALE' ? 'error' : 'default'">{{ dataLabels[c.dataState] }}</NTag>
              </div>
              <div class="refresh-note">最近实时采样（北京时间） {{ c.lastLiveSampledAt ? dateTime.format(new Date(c.lastLiveSampledAt)) : '尚无实时样本' }}</div>
              <div v-if="c.lastLiveReceivedAt" class="refresh-note">平台接收 {{ dateTime.format(new Date(c.lastLiveReceivedAt)) }}</div>
              <div v-if="c.state === 'RECOVERING'">恢复进度 {{ c.recoveryHeartbeatCount }} / 3</div>
              <PauseControl subject-type="COLLECTOR" :subject-id="c.collectorId" :label="c.code"
                :records="pauses" :effective-ids="c.effectivePauses" @changed="loadDetail" />
              <NButton v-if="isAdmin" class="mt-8px" size="small" :aria-label="'轮换 ' + c.code + ' 的凭据'"
                @click="openRotation(selected, c)">轮换程序凭据</NButton>
            </NListItem>
          </NList>
        </section>
        <NCollapse v-if="pauses.length" class="mt-20px">
          <NCollapseItem title="监控暂停记录" name="pauses">
            <PauseRecords :records="pauses" :labels="pauseLabels" />
          </NCollapseItem>
        </NCollapse>
        <HostAlerts :key="selected.hostId" :host="selected" :collectors="collectors" :pauses="pauses" />
      </NDrawerContent>
    </NDrawer>

    <NModal v-model:show="dialog" preset="card" :title="dialogTitle"
      :style="{ width: 'min(480px, calc(100vw - 32px))' }" :mask-closable="false" :close-on-esc="!credential && !saving"
      :closable="!credential && !saving">
      <NSpace v-if="rotationTarget && !credential" vertical :size="14">
        <div><strong>{{ rotationTarget.label }}</strong></div>
        <div class="break-all text-12px">对象 ID {{ rotationTarget.id }}</div>
        <NAlert type="warning">确认后，旧凭据和当前会话立即失效。请保存新凭据，并用它重启对应的上报进程。</NAlert>
        <NAlert v-if="formError" type="error" role="alert">{{ formError }}</NAlert>
        <NSpace justify="end">
          <NButton :disabled="saving" @click="dialog = false">取消</NButton>
          <NButton type="warning" :loading="saving" @click="rotate">确认轮换</NButton>
        </NSpace>
      </NSpace>
      <NForm v-else-if="!credential" :disabled="saving" :model="draft" @submit.prevent="save">
        <NFormItem  :label="subjectLabel + '编码'" label-for="host-code" :validation-status="formErrors.code ? 'error' : undefined" :feedback="formErrors.code">
          <NInput v-model:value="draft.code" :maxlength="32" placeholder="如 IPC-01" :input-props="{ id: 'host-code', required: true }" />
        </NFormItem>
        <NFormItem  :label="subjectLabel + '名称'" label-for="host-name" :validation-status="formErrors.name ? 'error' : undefined" :feedback="formErrors.name">
          <NInput v-model:value="draft.name" :maxlength="80" :input-props="{ id: 'host-name', required: true }" />
        </NFormItem>
        <NFormItem v-if="!registrationParent" label="所属产线" label-for="host-line" :validation-status="formErrors.lineName ? 'error' : undefined" :feedback="formErrors.lineName">
          <NInput v-model:value="draft.lineName" :maxlength="80" :input-props="{ id: 'host-line', required: true }" />
        </NFormItem>
        <NAlert v-if="formError" type="error" role="alert" class="mb-12px">{{ formError }}</NAlert>
        <NSpace justify="end">
          <NButton attr-type="button" :disabled="saving" @click="dialog = false">取消</NButton>
          <NButton type="primary" attr-type="submit" :loading="saving">确认登记</NButton>
        </NSpace>
      </NForm>

      <NSpace v-else vertical :size="14">
        <span>{{ credentialOwner }}</span>
        <div class="credential-field">
          <label for="workshop-token">上报凭据（仅本次显示）</label>
          <input id="workshop-token" ref="tokenInput" :value="credential" readonly @focus="tokenInput?.select()">
        </div>
        <span>保存凭据后，在目标机启动对应的上报进程，再回到详情确认新心跳。</span>
        <span v-if="copyMessage" role="status">{{ copyMessage }}</span>
        <NAlert v-if="confirmDismiss && !copied" type="warning">关闭后无法再次查看，请确认已保存凭据。</NAlert>
        <NSpace justify="end">
          <NButton @click="finishRegistration">{{ confirmDismiss && !copied ? '已保存，查看设备' : '查看设备' }}</NButton>
          <NButton type="primary" @click="copyCredential">{{ copied ? '再次复制' : '复制凭据' }}</NButton>
        </NSpace>
      </NSpace>
    </NModal>
  </div>
</template>

<style scoped>
.host-title { font-size: 21px; font-weight: 600; }
.host-toolbar { display: grid; grid-template-columns: minmax(180px, 300px) 130px 1fr; gap: 12px; align-items: center; margin-bottom: 16px; }
.refresh-note { font-size: 13px; opacity: .75; }
.host-toolbar .refresh-note { justify-self: end; font-variant-numeric: tabular-nums; }
.host-pagination, .mobile-host-title { display: flex; justify-content: space-between; align-items: center; gap: 12px; }
.host-pagination { margin-top: 14px; flex-wrap: wrap; }
.table-empty { padding: 40px 0; text-align: center; }
.credential-field { display: grid; gap: 6px; }
.credential-field input { width: 100%; border: 1px solid #8e97a7; border-radius: 6px; padding: 8px 10px; background: transparent; color: inherit; font-family: monospace; }
@media (max-width: 650px) {
  .host-toolbar { grid-template-columns: minmax(0, 1fr) 100px; }
  .host-toolbar .refresh-note { justify-self: start; grid-column: 1 / -1; }
}
</style>
